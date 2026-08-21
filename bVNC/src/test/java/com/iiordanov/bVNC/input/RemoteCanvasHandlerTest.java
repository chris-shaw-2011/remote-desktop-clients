package com.iiordanov.bVNC.input;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import android.os.Bundle;

import androidx.fragment.app.FragmentActivity;

import com.iiordanov.bVNC.protocol.RemoteConnection;
import com.undatech.opaque.Connection;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class RemoteCanvasHandlerTest {
    @Test
    public void fatalConnectionErrorFinishesActivityAfterStateIsSaved() {
        try (ActivityController<FragmentActivity> controller =
                     Robolectric.buildActivity(FragmentActivity.class).setup()) {
            FragmentActivity activity = controller.get();
            RemoteCanvasHandler handler = new RemoteCanvasHandler(
                    activity, null, mock(RemoteConnection.class), mock(Connection.class), null);
            controller.pause().stop().saveInstanceState(new Bundle());
            assertTrue(activity.getSupportFragmentManager().isStateSaved());

            handler.displayFatalMessageAndFinish("Connection lost");

            assertTrue(activity.isFinishing());
        }
    }
}
