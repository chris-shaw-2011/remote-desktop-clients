package com.undatech.opaque;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import com.freerdp.freerdpcore.application.GlobalApp;
import com.freerdp.freerdpcore.application.SessionState;
import com.freerdp.freerdpcore.domain.BookmarkBase;
import com.freerdp.freerdpcore.services.LibFreeRDP;
import com.undatech.opaque.input.RdpKeyboardMapper;
import com.undatech.opaque.input.RemoteKeyboard;
import com.undatech.opaque.input.RemotePointer;
import com.undatech.opaque.util.GeneralUtils;

import org.apache.commons.validator.routines.InetAddressValidator;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

public class RdpCommunicator extends RfbConnectable implements RdpKeyboardMapper.KeyProcessingListener,
        LibFreeRDP.UIEventListener, LibFreeRDP.EventListener {
    static final String TAG = "RdpCommunicator";
    private static final RdpSessionRegistry SESSION_REGISTRY = new RdpSessionRegistry();
    private static final Map<String, RdpCommunicator> MULTI_MONITOR_SESSIONS = new HashMap<>();

    // private final static int VK_CONTROL = 0x11;
    private final static int VK_LCONTROL = 0xA2;
    private final static int VK_RCONTROL = 0xA3;
    private final static int VK_LMENU = 0xA4;
    private final static int VK_RMENU = 0xA5;
    private final static int VK_LSHIFT = 0xA0;
    private final static int VK_RSHIFT = 0xA1;
    private final static int VK_LWIN = 0x5B;
    private final static int VK_RWIN = 0x5C;
    private final static int VK_EXT_KEY = 0x00000100;
    private final RdpCommunicator myself;
    private final Map<Integer, MonitorTarget> monitorTargets = new HashMap<>();
    private final String monitorGroupId;
    private final int monitorCount;
    private boolean connectionStarted;
    private RdpMonitorLayout.Monitor[] monitorLayout;
    private RdpMonitorLayout.Monitor[] pendingMonitorLayout;
    private int[] lastRequestedMonitorSizes;
    private int framebufferWidth;
    private int framebufferHeight;
    private volatile SessionState session;
    private final BookmarkBase bookmark;
    private final Context context;
    private volatile boolean isInNormalProtocol = false;
    // This variable indicates whether or not the user has accepted an untrusted
    // security certificate. Used to control progress while the dialog asking the user
    // to confirm the authenticity of a certificate is displayed.
    private boolean certificateAccepted = false;
    private boolean certificateDecisionReceived = false;
    private boolean reattemptWithoutCredentials = true;
    private boolean authenticationAttempted = false;
    private boolean gatewayAuthenticationAttempted = false;
    private boolean disconnectRequested = false;
    private final String username, password, domain;

    private final Connection connection;

    private final ExecutorService inputExecutor = Executors.newSingleThreadExecutor(
            r -> {
                Thread thread = new Thread(r);
                thread.setName("SendRdpInputThread");
                thread.setPriority(Thread.MAX_PRIORITY);
                return thread;
            }
    );
    private final Set<Integer> pressedVirtualKeys = new LinkedHashSet<>();
    private final Set<Integer> pressedUnicodeKeys = new LinkedHashSet<>();

    public RdpCommunicator(Connection connection,
                           Context context, Handler handler, Viewable viewable,
                           String rdpFileName, String username, String domain, String password,
                           boolean debugLogging, boolean isRemoteToLocalClipboardIntegrationEnabled
    ) {
        this(connection, context, handler, viewable, rdpFileName, username, domain, password,
                debugLogging, isRemoteToLocalClipboardIntegrationEnabled, null, 0, 1);
    }

    private RdpCommunicator(Connection connection,
                           Context context, Handler handler, Viewable viewable,
                           String rdpFileName, String username, String domain, String password,
                           boolean debugLogging, boolean isRemoteToLocalClipboardIntegrationEnabled,
                           String monitorGroupId, int monitorIndex, int monitorCount
    ) {
        super(debugLogging, handler, isRemoteToLocalClipboardIntegrationEnabled);
        this.connection = connection;
        SESSION_REGISTRY.install();
        // Create a manual bookmark and populate it from settings.
        this.bookmark = new BookmarkBase();
        this.context = context.getApplicationContext();
        this.monitorGroupId = monitorGroupId;
        this.monitorCount = monitorCount;
        attachMonitor(monitorIndex, handler, viewable);
        this.myself = this;
        this.username = username;
        this.domain = domain;
        this.password = password;
        modifierMap.put(RemoteKeyboard.CTRL_MASK, VK_LCONTROL);
        modifierMap.put(RemoteKeyboard.RCTRL_MASK, (VK_RCONTROL | VK_EXT_KEY));
        modifierMap.put(RemoteKeyboard.ALT_MASK, VK_LMENU);
        modifierMap.put(RemoteKeyboard.RALT_MASK, (VK_RMENU | VK_EXT_KEY));
        modifierMap.put(RemoteKeyboard.SUPER_MASK, (VK_LWIN | VK_EXT_KEY));
        modifierMap.put(RemoteKeyboard.RSUPER_MASK, (VK_RWIN | VK_EXT_KEY));
        modifierMap.put(RemoteKeyboard.SHIFT_MASK, VK_LSHIFT);
        modifierMap.put(RemoteKeyboard.RSHIFT_MASK, VK_RSHIFT);
        initSession(rdpFileName, username, domain, password);
    }

    public static synchronized RdpCommunicator acquireMultiMonitorSession(
            String groupId, int monitorIndex, int monitorCount, Connection connection,
            Context context, Handler handler, Viewable viewable, String rdpFileName,
            String username, String domain, String password, boolean debugLogging,
            boolean isRemoteToLocalClipboardIntegrationEnabled) {
        RdpCommunicator communicator = MULTI_MONITOR_SESSIONS.get(groupId);
        if (communicator == null) {
            communicator = new RdpCommunicator(connection, context, handler, viewable, rdpFileName,
                    username, domain, password, debugLogging,
                    isRemoteToLocalClipboardIntegrationEnabled, groupId, monitorIndex, monitorCount);
            MULTI_MONITOR_SESSIONS.put(groupId, communicator);
        } else {
            communicator.attachMonitor(monitorIndex, handler, viewable);
        }
        return communicator;
    }

    public synchronized boolean beginConnection() {
        if (connectionStarted) {
            return false;
        }
        connectionStarted = true;
        return true;
    }

    public synchronized void attachMonitor(int index, Handler targetHandler, Viewable targetViewable) {
        monitorTargets.put(index, new MonitorTarget(targetHandler, targetViewable));
    }

    public synchronized void setMonitorViewReady(int index, Viewable targetViewable) {
        MonitorTarget target = monitorTargets.get(index);
        if (target == null || target.viewable != targetViewable) {
            return;
        }
        target.ready = true;
        if (framebufferWidth > 0 && framebufferHeight > 0) {
            target.handler.sendEmptyMessage(RemoteClientLibConstants.GRAPHICS_SETTINGS_RECEIVED);
            RdpMonitorLayout.Monitor monitor = getMonitor(index);
            targetViewable.reallocateDrawable(monitor.width(), monitor.height());
            Bitmap bitmap = targetViewable.getBitmap();
            if (isInNormalProtocol && session != null && bitmap != null) {
                LibFreeRDP.updateGraphicsRegion(session.getInstance(), bitmap,
                        monitor.x(), monitor.y(), 0, 0, monitor.width(), monitor.height());
                targetViewable.reDraw(0, 0, monitor.width(), monitor.height());
                target.receivedFirstFrame = true;
                target.handler.sendEmptyMessage(RemoteClientLibConstants.GRAPHICS_FIRST_FRAME_RECEIVED);
            }
        }
        if (monitorCount > 1) {
            requestMonitorLayout();
        }
    }

    public void detachMonitor(int index, Viewable viewable) {
        boolean close;
        synchronized (this) {
            MonitorTarget target = monitorTargets.get(index);
            if (target != null && target.viewable == viewable) {
                monitorTargets.remove(index);
            }
            close = monitorTargets.isEmpty();
        }
        if (close) {
            synchronized (RdpCommunicator.class) {
                MULTI_MONITOR_SESSIONS.remove(monitorGroupId, this);
            }
            close();
        }
    }

    synchronized RdpMonitorLayout.Monitor getMonitor(int index) {
        if (monitorLayout != null) {
            return monitorLayout[index];
        }
        int width = Math.max(1, framebufferWidth / monitorCount);
        return new RdpMonitorLayout.Monitor(index * width, 0, width, Math.max(1, framebufferHeight));
    }

    synchronized void writeMonitorPointerEvent(int index, int x, int y, int metaState,
                                               int pointerMask, boolean relative) {
        RdpMonitorLayout.Monitor monitor = getMonitor(index);
        int localX = Math.max(0, Math.min(x, monitor.width() - 1));
        int localY = Math.max(0, Math.min(y, monitor.height() - 1));
        writePointerEvent(monitor.x() + localX, monitor.y() + localY, metaState, pointerMask, relative);
    }

    private synchronized List<MonitorTarget> getMonitorTargets() {
        return new ArrayList<>(monitorTargets.values());
    }

    private synchronized Handler getActiveHandler() {
        for (MonitorTarget target : monitorTargets.values()) {
            if (target.viewable.isForegrounded()) {
                return target.handler;
            }
        }
        return monitorTargets.isEmpty() ? handler : monitorTargets.values().iterator().next().handler;
    }

    private void sendEmptyMessageToAll(int what) {
        for (MonitorTarget target : getMonitorTargets()) {
            if (what != RemoteClientLibConstants.GRAPHICS_SETTINGS_RECEIVED || target.ready) {
                target.handler.sendEmptyMessage(what);
            }
        }
    }

    public synchronized List<Integer> getMissingMonitorIndices() {
        List<Integer> missing = new ArrayList<>();
        for (int index = 0; index < monitorCount; index++) {
            if (!monitorTargets.containsKey(index)) {
                missing.add(index);
            }
        }
        return missing;
    }

    public void disconnectAllMonitors() {
        for (MonitorTarget target : getMonitorTargets()) {
            target.handler.sendEmptyMessage(RemoteClientLibConstants.DISCONNECT_NO_MESSAGE);
        }
    }

    private static class MonitorTarget {
        final Handler handler;
        final Viewable viewable;
        boolean ready;
        boolean receivedFirstFrame;

        MonitorTarget(Handler handler, Viewable viewable) {
            this.handler = handler;
            this.viewable = viewable;
        }
    }

    @Override
    public void setIsInNormalProtocol(boolean state) {
        Log.d(TAG, "setIsInNormalProtocol: " + state);
        isInNormalProtocol = state;
    }

    @Override
    public int framebufferWidth() {
        return framebufferWidth > 0 ? framebufferWidth
                : session.getBookmark().getActiveScreenSettings().getWidth() * monitorCount;
    }

    @Override
    public int framebufferHeight() {
        return framebufferHeight > 0 ? framebufferHeight
                : session.getBookmark().getActiveScreenSettings().getHeight();
    }

    @Override
    public String desktopName() {
        return session.getBookmark().getHostname();
    }

    @Override
    public void requestUpdate(boolean incremental) {
        // NOT USED for RDP.
    }

    @Override
    public void writeClientCutText(String text) {
        LibFreeRDP.sendClipboardData(session.getInstance(), text);
    }

    @Override
    public boolean isInNormalProtocol() {
        return isInNormalProtocol;
    }

    @Override
    public String getEncoding() {
        return "RDP";
    }

    @Override
    public synchronized void writePointerEvent(int x, int y, int metaState, int pointerMask, boolean rel) {
        this.metaState = metaState;
        boolean down = (pointerMask & RemotePointer.POINTER_DOWN_MASK) != 0;
        if (down) {
            sendModifierKeys(true);
        }
        sendRemoteMouseEventOnNewThread(x, y, pointerMask);
        if (!down) {
            sendModifierKeys(false);
        }

    }

    private void sendRemoteMouseEventOnNewThread(int x, int y, int pointerMask) {
        runMethodOnInputThread(() -> sendRemoteMouseEvent(x, y, pointerMask));
    }

    private synchronized void sendRemoteMouseEvent(int x, int y, int pointerMask) {
        sleepBetweenInputEvents(3);
        LibFreeRDP.sendCursorEvent(session.getInstance(), x, y, pointerMask);
    }


    @Override
    public synchronized void writeKeyEvent(int key, int metaState, boolean down) {
        // Not used for actually sending keyboard events, but rather to record the current metastate.
        // The key event is sent to the KeyboardMapper from RemoteRdpKeyboard, and
        // when processed through the keyboard mapper, it ends up in one of the KeyProcessingListener
        // methods defined here.
        GeneralUtils.debugLog(this.debugLogging, TAG, "writeKeyEvent: setting metaState to: " + metaState);
        this.metaState = metaState;
    }

    @Override
    public void writeSetPixelFormat(int bitsPerPixel, int depth,
                                    boolean bigEndian, boolean trueColour, int redMax, int greenMax,
                                    int blueMax, int redShift, int greenShift, int blueShift,
                                    boolean fGreyScale) {
        // NOT USED for RDP.
    }

    @Override
    public void writeFramebufferUpdateRequest(int x, int y, int w, int h,
                                              boolean b) {
        // NOT USED for RDP.
    }

    @Override
    public synchronized void close() {
        if (disconnectRequested) {
            return;
        }
        setIsInNormalProtocol(false);
        disconnectRequested = true;
        notifyAll();
        long instance = session.getInstance();
        inputExecutor.shutdown();
        DisconnectThread d = new DisconnectThread(instance, inputExecutor);
        d.start();
    }

    public synchronized void releaseAllKeys() {
        metaState = 0;
        releaseKeys(pressedUnicodeKeys, true);
        releaseKeys(pressedVirtualKeys, false);
        remoteKeyboardState.clear();
    }

    private void releaseKeys(Set<Integer> pressedKeys, boolean unicode) {
        List<Integer> keys;
        synchronized (pressedKeys) {
            keys = new ArrayList<>(pressedKeys);
            pressedKeys.clear();
        }
        Collections.reverse(keys);
        for (int key : keys) {
            if (unicode)
                runMethodOnInputThread(() -> sendUnicodeKey(key, false, false));
            else
                runMethodOnInputThread(() -> sendKeyEvent(key, false, false));
        }
    }

    @Override
    public synchronized boolean isCertificateAccepted() {
        return certificateAccepted;
    }

    @Override
    public synchronized void setCertificateAccepted(boolean certificateAccepted) {
        this.certificateAccepted = certificateAccepted;
        certificateDecisionReceived = true;
        notifyAll();
    }

    private void sendModifierKeys(boolean down) {
        for (int modifierMask : modifierMap.keySet()) {
            if (remoteKeyboardState.shouldSendModifier(metaState, modifierMask, down)) {
                Integer modifier = modifierMap.get(modifierMask);
                if (modifier != null) {
                    GeneralUtils.debugLog(this.debugLogging, TAG, "sendModifierKeys, modifierMask:" +
                            modifierMask + ", sending: " + modifier + ", down: " + down);
                    sendKeyEventOnNewThread(modifier, down);
                    remoteKeyboardState.updateRemoteMetaState(modifierMask, down);
                }
            }
        }
    }

    private void synchronizeModifierKeys(boolean beforeInput) {
        for (int modifierMask : modifierMap.keySet()) {
            Boolean targetState = remoteKeyboardState.getModifierStateChange(
                    metaState, modifierMask, beforeInput);
            if (targetState != null) {
                Integer modifier = modifierMap.get(modifierMask);
                if (modifier != null) {
                    sendKeyEventOnNewThread(modifier, targetState);
                    remoteKeyboardState.updateRemoteMetaState(modifierMask, targetState);
                }
            }
        }
    }

    private int getModifierMask(int virtualKeyCode) {
        switch (virtualKeyCode) {
            case VK_LCONTROL:
                return RemoteKeyboard.CTRL_MASK;
            case VK_RCONTROL | VK_EXT_KEY:
                return RemoteKeyboard.RCTRL_MASK;
            case VK_LMENU:
                return RemoteKeyboard.ALT_MASK;
            case VK_RMENU | VK_EXT_KEY:
                return RemoteKeyboard.RALT_MASK;
            case VK_LSHIFT:
                return RemoteKeyboard.SHIFT_MASK;
            case VK_RSHIFT:
                return RemoteKeyboard.RSHIFT_MASK;
            case VK_LWIN | VK_EXT_KEY:
                return RemoteKeyboard.SUPER_MASK;
            case VK_RWIN | VK_EXT_KEY:
                return RemoteKeyboard.RSUPER_MASK;
            default:
                return 0;
        }
    }

    // ****************************************************************************
    // KeyboardMapper.KeyProcessingListener implementation
    @Override
    public void processVirtualKey(int virtualKeyCode, boolean down) {
        processVirtualKey(virtualKeyCode, down, false);
    }

    @Override
    public void processVirtualKey(int virtualKeyCode, boolean down, boolean repeat) {
        GeneralUtils.debugLog(this.debugLogging, TAG, "processVirtualKey: " +
                "Processing VK key: " + virtualKeyCode + ". Is it down: " + down +
                ". Is it repeat: " + repeat);

        int modifierMask = getModifierMask(virtualKeyCode);
        if (modifierMask != 0) {
            sendKeyEventOnNewThread(virtualKeyCode, down, repeat);
            remoteKeyboardState.updateRemoteMetaState(modifierMask, down);
            return;
        }

        if (down)
            synchronizeModifierKeys(true);
        sendKeyEventOnNewThread(virtualKeyCode, down, repeat);
        if (!down)
            synchronizeModifierKeys(false);
    }

    private void sendKeyEventOnNewThread(int virtualKeyCode, boolean down) {
        sendKeyEventOnNewThread(virtualKeyCode, down, false);
    }

    private void sendKeyEventOnNewThread(int virtualKeyCode, boolean down, boolean repeat) {
        recordPressedKey(pressedVirtualKeys, virtualKeyCode, down);
        runMethodOnInputThread(() -> sendKeyEvent(virtualKeyCode, down, repeat));
    }

    private synchronized void sendKeyEvent(int virtualKeyCode, boolean down, boolean repeat) {
        sleepBetweenInputEvents(5);
        LibFreeRDP.sendKeyEvent(session.getInstance(), virtualKeyCode, down, repeat);
    }

    @Override
    public void processUnicodeKey(int unicodeKey, boolean down, boolean suppressMetaState) {
        processUnicodeKey(unicodeKey, down, suppressMetaState, false);
    }

    @Override
    public void processUnicodeKey(int unicodeKey, boolean down, boolean suppressMetaState,
                                  boolean repeat) {
        GeneralUtils.debugLog(this.debugLogging, TAG, "processUnicodeKey: " +
                "Processing unicode key: " + unicodeKey + ", down: " + down +
                ", repeat: " + repeat + ", metaState: " + metaState +
                ", suppressMetaState: " + suppressMetaState);
        if (down && !suppressMetaState)
            synchronizeModifierKeys(true);
        sendUnicodeKeyOnNewThread(unicodeKey, down, repeat);
        if (!down && !suppressMetaState)
            synchronizeModifierKeys(false);
    }

    private void sendUnicodeKeyOnNewThread(int unicodeKey, boolean down, boolean repeat) {
        recordPressedKey(pressedUnicodeKeys, unicodeKey, down);
        runMethodOnInputThread(() -> sendUnicodeKey(unicodeKey, down, repeat));
    }

    private void recordPressedKey(Set<Integer> pressedKeys, int key, boolean down) {
        synchronized (pressedKeys) {
            if (down)
                pressedKeys.add(key);
            else
                pressedKeys.remove(key);
        }
    }

    private void runMethodOnInputThread(Runnable runnable) {
        if (inputExecutor.isShutdown()) {
            return;
        }
        try {
            inputExecutor.submit(runnable);
        } catch (RejectedExecutionException e) {
            // Disconnect can shut down the executor while an input event is being queued.
            if (!inputExecutor.isShutdown()) {
                throw e;
            }
        }
    }

    private synchronized void sendUnicodeKey(int unicodeKey, boolean down, boolean repeat) {
        sleepBetweenInputEvents(5);
        LibFreeRDP.sendUnicodeKeyEvent(session.getInstance(), unicodeKey, down, repeat);
    }

    private static void sleepBetweenInputEvents(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void switchKeyboard(int keyboardType) {
        // This is functionality specific to aFreeRDP.
    }

    @Override
    public void modifiersChanged() {
        // This is functionality specific to aFreeRDP.
    }

    @Override
    public synchronized void requestResolution(int x, int y) {
        SessionState currentSession = session;
        if (currentSession != null && !disconnectRequested && isInNormalProtocol &&
                connection.isRequestingNewDisplayResolution()) {
            LibFreeRDP.sendResizeEvent(currentSession.getInstance(), x, y);
        }
    }

    synchronized void requestMonitorLayout() {
        SessionState currentSession = session;
        if (monitorCount <= 1 || currentSession == null || disconnectRequested ||
                !isInNormalProtocol || !connection.isRequestingNewDisplayResolution()) {
            return;
        }

        int[] sizes = new int[monitorCount * 2];
        boolean changed = false;
        for (int i = 0; i < monitorCount; i++) {
            MonitorTarget target = monitorTargets.get(i);
            RdpMonitorLayout.Monitor monitor = getMonitor(i);
            Viewable view = target != null && target.ready ? target.viewable : null;
            int width = view == null ? 0 : view.getWidth() & ~1;
            int height = view == null ? 0 : view.getHeight() & ~1;
            sizes[2 * i] = width > 0 ? width : monitor.width();
            sizes[2 * i + 1] = height > 0 ? height : monitor.height();
            changed |= sizes[2 * i] != monitor.width() || sizes[2 * i + 1] != monitor.height();
        }
        boolean newRequest = lastRequestedMonitorSizes == null
                ? changed : !Arrays.equals(sizes, lastRequestedMonitorSizes);
        if (newRequest && LibFreeRDP.sendMonitorLayout(currentSession.getInstance(), sizes)) {
            lastRequestedMonitorSizes = sizes;
        }
    }

    @Override
    public synchronized void OnDisplayControlReady() {
        lastRequestedMonitorSizes = null;
        postMonitorLayoutRequest();
    }

    private void postMonitorLayoutRequest() {
        if (monitorCount > 1) {
            getActiveHandler().post(this::requestMonitorLayout);
        }
    }

    private void initSession(String rdpFileName, String username, String domain, String password) {
        SessionState previousSession = session;
        bookmark.setRdpFileName(rdpFileName);
        bookmark.setUsername(username);
        bookmark.setDomain(domain);
        bookmark.setPassword(password);
        SessionState newSession = GlobalApp.createSession(bookmark, context);
        newSession.setUIEventListener(this);
        session = newSession;
        long previousInstance = 0;
        if (previousSession != null) {
            previousSession.setUIEventListener(null);
            previousInstance = previousSession.getInstance();
        }
        SESSION_REGISTRY.replace(previousInstance, newSession.getInstance(), this);
    }

    private boolean isCurrentSession(long instance) {
        SessionState currentSession = session;
        return currentSession != null && currentSession.getInstance() == instance;
    }

    public void setConnectionParameters(
            String address, int rdpPort,
            boolean gatewayEnabled, String gatewayHostname, int gatewayPort,
            String gatewayUsername, String gatewayDomain, String gatewayPassword,
            String nickname, int remoteWidth,
            int remoteHeight, boolean wallpaper, boolean fontSmoothing,
            boolean desktopComposition, boolean fullWindowDrag,
            boolean menuAnimations, boolean theming, boolean redirectSdCard,
            boolean consoleMode, int redirectSound, boolean enableRecording,
            boolean enableRemoteFx, boolean enableGfx, boolean enableGfxH264,
            int colors, int desktopScalePercentage, boolean debugLog
    ) {
        // Set a writable data directory
        //LibFreeRDP.setDataDirectory(session.getInstance(), getContext().getFilesDir().toString());
        // Get the address and port (based on whether an SSH tunnel is being established or not).
        bookmark.setLabel(nickname);
        bookmark.setHostname(addBracketsToIpv6Address(address));
        bookmark.setPort(rdpPort);

        bookmark.setEnableGatewaySettings(gatewayEnabled);
        BookmarkBase.GatewaySettings gatewaySettings = bookmark.getGatewaySettings();
        gatewaySettings.setUsername(gatewayUsername);
        gatewaySettings.setDomain(gatewayDomain);
        gatewaySettings.setPassword(gatewayPassword);
        gatewaySettings.setHostname(gatewayHostname);
        gatewaySettings.setPort(gatewayPort);

        BookmarkBase.DebugSettings debugSettings = bookmark.getDebugSettings();
        if (debugLog) {
            debugSettings.setDebugLevel("DEBUG");
        } else {
            debugSettings.setDebugLevel("INFO");
        }
        //debugSettings.setAsyncUpdate(false);
        //debugSettings.setAsyncInput(false);
        //debugSettings.setAsyncChannel(false);

        // Set screen settings to native res if instructed to, or if height or width are too small.
        BookmarkBase.ScreenSettings screenSettings = bookmark.getActiveScreenSettings();
        screenSettings.setResolution(connection.isRequestingNewDisplayResolution()
                ? BookmarkBase.ScreenSettings.AUTOMATIC
                : BookmarkBase.ScreenSettings.CUSTOM);
        screenSettings.setDesktopScalePercentage(desktopScalePercentage);
        screenSettings.setMonitorCount(monitorCount);
        updateScreenSettings(remoteWidth, remoteHeight, colors);
        monitorLayout = null;
        pendingMonitorLayout = null;
        lastRequestedMonitorSizes = null;
        framebufferWidth = remoteWidth * monitorCount;
        framebufferHeight = remoteHeight;

        // Set performance flags.
        BookmarkBase.PerformanceFlags performanceFlags = bookmark.getPerformanceFlags();
        performanceFlags.setRemoteFX(enableRemoteFx);
        performanceFlags.setWallpaper(wallpaper);
        performanceFlags.setFontSmoothing(fontSmoothing);
        performanceFlags.setDesktopComposition(desktopComposition);
        performanceFlags.setFullWindowDrag(fullWindowDrag);
        performanceFlags.setMenuAnimations(menuAnimations);
        performanceFlags.setTheming(theming);
        performanceFlags.setGfx(enableGfx);
        performanceFlags.setH264(enableGfxH264);
        performanceFlags.setGlyphCache(connection.getEnableGlyphCache());

        BookmarkBase.AdvancedSettings advancedSettings = bookmark.getAdvancedSettings();
        advancedSettings.setRedirectSDCard(redirectSdCard);
        advancedSettings.setConsoleMode(consoleMode);
        advancedSettings.setRedirectSound(redirectSound);
        advancedSettings.setRedirectMicrophone(enableRecording);
        advancedSettings.setSecurity(connection.getRdpSecurity());
    }

    /**
     * Adds brackets around a valid IPv6 address that does not already start with [.
     *
     * @param address the address to potentially ad brackets to
     * @return the address with brackets added if necessary
     */
    private String addBracketsToIpv6Address(String address) {
        InetAddressValidator validator = InetAddressValidator.getInstance();
        if (validator.isValidInet6Address(address) && !address.startsWith("[")) {
            address = "[" + address + "]";
        }
        return address;
    }

    public void connect() {
        session.connect(context);
    }

    @Override
    public void OnPreConnect(long instance) {
        if (!isCurrentSession(instance)) {
            return;
        }
        Log.v(TAG, "OnPreConnect");
    }

    //////////////////////////////////////////////////////////////////////////////////
    //  Implementation of LibFreeRDP.EventListener.  Through the functions implemented
    //  below, FreeRDP communicates connection state information.
    //////////////////////////////////////////////////////////////////////////////////

    @Override
    public void OnConnectionSuccess(long instance) {
        if (!isCurrentSession(instance)) {
            return;
        }
        Log.v(TAG, "OnConnectionSuccess");
        reattemptWithoutCredentials = false;
        authenticationAttempted = false;
        myself.setIsInNormalProtocol(true);
        postMonitorLayoutRequest();
    }

    @Override
    public void OnConnectionFailure(long instance) {
        if (!isCurrentSession(instance)) {
            return;
        }
        Log.v(TAG, "OnConnectionFailure");
        myself.setIsInNormalProtocol(false);
    }

    @Override
    public void OnDisconnecting(long instance) {
        if (!isCurrentSession(instance)) {
            return;
        }
        Log.v(TAG, "OnDisconnecting, reattemptWithoutCredentials: " + reattemptWithoutCredentials +
                ", authenticationAttempted: " + authenticationAttempted +
                ", disconnectRequested: " + disconnectRequested +
                ", isInNormalProtocol: " + myself.isInNormalProtocol());
        if (reattemptWithoutCredentials && !myself.isInNormalProtocol()) {
            reattemptWithoutCredentials = false;
            // It could be bad credentials that caused the disconnection, so trying to connect
            // once again with no credentials before reporting the type of failure.
            initSession(null, "", "", "");
            connect();
        } else if (authenticationAttempted && !myself.isInNormalProtocol()) {
            Log.v(TAG, "Sending message: GET_RDP_CREDENTIALS");
            getActiveHandler().sendEmptyMessage(RemoteClientLibConstants.GET_RDP_CREDENTIALS);
        } else if (gatewayAuthenticationAttempted && !myself.isInNormalProtocol()) {
            Log.v(TAG, "Sending message: GET_RDP_GATEWAY_CREDENTIALS");
            getActiveHandler().sendEmptyMessage(RemoteClientLibConstants.GET_RDP_GATEWAY_CREDENTIALS);
        } else if (!disconnectRequested && !myself.isInNormalProtocol()) {
            Log.v(TAG, "Sending message: RDP_UNABLE_TO_CONNECT");
            sendEmptyMessageToAll(RemoteClientLibConstants.RDP_UNABLE_TO_CONNECT);
        } else if (!disconnectRequested) {
            myself.setIsInNormalProtocol(false);
            Log.v(TAG, "Sending message: RDP_CONNECT_FAILURE");
            sendEmptyMessageToAll(RemoteClientLibConstants.RDP_CONNECT_FAILURE);
        }
    }

    @Override
    public void OnDisconnected(long instance) {
        if (!isCurrentSession(instance)) {
            return;
        }
        Log.v(TAG, "OnDisconnected");
        if (disconnectRequested) {
            return;
        }
        if (!myself.isInNormalProtocol()) {
            Log.v(TAG, "Sending message: RDP_UNABLE_TO_CONNECT");
            sendEmptyMessageToAll(RemoteClientLibConstants.RDP_UNABLE_TO_CONNECT);
        } else {
            Log.v(TAG, "Sending message: RDP_CONNECT_FAILURE");
            sendEmptyMessageToAll(RemoteClientLibConstants.RDP_CONNECT_FAILURE);
        }
    }

    @Override
    public synchronized void OnSettingsChanged(int width, int height, int bpp) {
        Log.d(TAG, "OnSettingsChanged called, wxh: " + width + "x" + height);
        sendEmptyMessageToAll(RemoteClientLibConstants.GRAPHICS_SETTINGS_RECEIVED);
        applyDesktopSize(width, height, bpp);
    }

    private void updateScreenSettings(int width, int height, int bpp) {
        BookmarkBase.ScreenSettings settings = session.getBookmark().getActiveScreenSettings();
        settings.setWidth(width);
        settings.setHeight(height);
        settings.setColors(bpp);
        settings.setDesktopScalePercentage(settings.getDesktopScalePercentage());
    }

    //////////////////////////////////////////////////////////////////////////////////
    //  Implementation of LibFreeRDP.UIEventListener. Through the functions implemented
    //  below, libspice and FreeRDP communicate remote desktop size and updates.
    //////////////////////////////////////////////////////////////////////////////////

    @Override
    public boolean OnAuthenticate(StringBuilder username, StringBuilder domain, StringBuilder password) {
        Log.d(TAG, "OnAuthenticate called.");
        authenticationAttempted = true;
        setCredentialsStringBuildersToValues(
                username, domain, password, this.username, this.domain, this.password
        );
        return true;
    }

    private void setCredentialsStringBuildersToValues(
            StringBuilder username, StringBuilder domain, StringBuilder password,
            String fromUsername, String fromDomain, String fromPassword) {
        username.setLength(0);
        domain.setLength(0);
        password.setLength(0);
        username.append(fromUsername);
        domain.append(fromDomain);
        password.append(fromPassword);
    }

    private int promptCertificate(String commonName, String subject,
                                    String issuer, String fingerprint, boolean mismatch) {
        Log.d(TAG, "OnVerifiyCertificate called.");

        synchronized (this) {
            if (disconnectRequested) {
                return 0;
            }
            certificateAccepted = false;
            certificateDecisionReceived = false;
        }
        // Send a message containing the certificate to our handler.
        Message m = new Message();
        Handler activeHandler = getActiveHandler();
        m.setTarget(activeHandler);
        m.what = RemoteClientLibConstants.DIALOG_RDP_CERT;
        Bundle strings = new Bundle();
        strings.putString("subject", subject);
        strings.putString("issuer", issuer);
        strings.putString("fingerprint", fingerprint);
        m.obj = strings;
        if (!activeHandler.sendMessage(m)) {
            return 0;
        }

        // Block while user decides whether to accept certificate or not.
        synchronized (this) {
            while (!certificateDecisionReceived && !disconnectRequested) {
                try {
                    this.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return 0;
                }
            }
            return certificateAccepted && !disconnectRequested ? 1 : 0;
        }
    }

    @Override
    public boolean OnGatewayAuthenticate(StringBuilder username,
                                         StringBuilder domain, StringBuilder password) {
        Log.d(TAG, "OnGatewayAuthenticate called.");
        gatewayAuthenticationAttempted = true;
        setCredentialsStringBuildersToValues(
                username, domain, password, this.username, this.domain, this.password
        );
        return true;
    }

    @Override
    public int OnVerifiyCertificateEx(String host, long port, String commonName, String subject,
                                     String issuer, String fingerprint, long flags) {
        boolean pem = (flags & LibFreeRDP.VERIFY_CERT_FLAG_FP_IS_PEM) != 0;
        String displayFingerprint = RdpCertificateTrust.displayFingerprint(fingerprint, pem);
        if (displayFingerprint == null) return 0;
        // The old host-only known_hosts format cannot prove the port; leave it for user review.
        File knownHosts = new File(context.getFilesDir(), ".config/freerdp/known_hosts2");
        if ((flags & LibFreeRDP.VERIFY_CERT_FLAG_CHANGED) == 0 &&
                RdpCertificateTrust.matchesKnownHosts(knownHosts, host, port, fingerprint, pem)) {
            synchronized (this) {
                return disconnectRequested ? 0 : 1;
            }
        }
        return promptCertificate(commonName, subject, issuer, displayFingerprint,
                (flags & LibFreeRDP.VERIFY_CERT_FLAG_MISMATCH) != 0);
    }

    @Override
    public int OnVerifyChangedCertificateEx(String host, long port, String commonName, String subject,
                                           String issuer, String fingerprint, String oldSubject,
                                           String oldIssuer, String oldFingerprint, long flags) {
        String displayFingerprint = RdpCertificateTrust.displayFingerprint(fingerprint,
                (flags & LibFreeRDP.VERIFY_CERT_FLAG_FP_IS_PEM) != 0);
        if (displayFingerprint == null) return 0;
        return promptCertificate(commonName, subject, issuer, displayFingerprint, true);
    }

    @Override
    public void OnGraphicsUpdate(int x, int y, int width, int height) {
        //Log.v(TAG, "OnGraphicsUpdate called: " + x +", " + y + " + " + width + "x" + height );
        if (session == null) {
            return;
        }
        synchronized (this) {
            for (Map.Entry<Integer, MonitorTarget> entry : monitorTargets.entrySet()) {
                RdpMonitorLayout.Region region = getMonitor(entry.getKey()).intersect(x, y, width, height);
                if (region == null) {
                    continue;
                }
                MonitorTarget target = entry.getValue();
                if (!target.ready) {
                    continue;
                }
                if (!target.receivedFirstFrame) {
                    target.receivedFirstFrame = true;
                    target.handler.sendEmptyMessage(RemoteClientLibConstants.GRAPHICS_FIRST_FRAME_RECEIVED);
                }
                Bitmap bitmap = target.viewable.getBitmap();
                if (bitmap != null && region.destinationX + region.width <= bitmap.getWidth()
                        && region.destinationY + region.height <= bitmap.getHeight()) {
                    LibFreeRDP.updateGraphicsRegion(session.getInstance(), bitmap,
                            region.sourceX, region.sourceY, region.destinationX,
                            region.destinationY, region.width, region.height);
                    target.viewable.reDraw(region.destinationX, region.destinationY,
                            region.width, region.height);
                }
            }
        }
    }

    @Override
    public synchronized void OnMonitorLayout(int[] rectangles) {
        if (monitorCount <= 1) {
            return;
        }
        pendingMonitorLayout = RdpMonitorLayout.fromServer(rectangles, monitorCount);
        if (RdpMonitorLayout.matchesDesktop(pendingMonitorLayout, framebufferWidth, framebufferHeight)) {
            boolean changed = !Arrays.equals(monitorLayout, pendingMonitorLayout);
            applyMonitorLayout();
            if (changed) {
                reallocateMonitorDrawables();
            }
        }
    }

    @Override
    public synchronized void OnGraphicsResize(int width, int height, int bpp) {
        Log.d(TAG, "OnGraphicsResize called " + width + "x" + height + ", bpp:" + bpp);
        applyDesktopSize(width, height, bpp);
    }

    private void applyDesktopSize(int width, int height, int bpp) {
        framebufferWidth = width;
        framebufferHeight = height;
        if (RdpMonitorLayout.matchesDesktop(pendingMonitorLayout, width, height)) {
            applyMonitorLayout();
        } else if (!RdpMonitorLayout.matchesDesktop(monitorLayout, width, height)) {
            monitorLayout = null;
        }
        RdpMonitorLayout.Monitor primary = getMonitor(0);
        updateScreenSettings(primary.width(), primary.height(), bpp);
        reallocateMonitorDrawables();
    }

    private void applyMonitorLayout() {
        monitorLayout = pendingMonitorLayout;
        pendingMonitorLayout = null;
        Log.i(TAG, "Host monitor layout: " + Arrays.toString(monitorLayout));
    }

    private void reallocateMonitorDrawables() {
        for (Map.Entry<Integer, MonitorTarget> entry : monitorTargets.entrySet()) {
            MonitorTarget target = entry.getValue();
            if (target.ready) {
                RdpMonitorLayout.Monitor monitor = getMonitor(entry.getKey());
                target.viewable.reallocateDrawable(monitor.width(), monitor.height());
            }
        }
    }

    @Override
    public void OnRemoteClipboardChanged(String data) {
        Log.d(TAG, "OnRemoteClipboardChanged called.");
        handler = getActiveHandler();
        remoteClipboardChanged(data);
    }

    public static class DisconnectThread extends Thread {
        private final long instance;
        private final ExecutorService inputExecutor;

        public DisconnectThread(long i, ExecutorService inputExecutor) {
            this.instance = i;
            this.inputExecutor = inputExecutor;
        }

        public void run() {
            try {
                if (!inputExecutor.awaitTermination(1, TimeUnit.SECONDS)) {
                    inputExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                inputExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            LibFreeRDP.disconnect(instance);
        }
    }
}
