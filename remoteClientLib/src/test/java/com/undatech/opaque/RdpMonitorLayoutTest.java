package com.undatech.opaque;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RdpMonitorLayoutTest {
    @Test
    public void clampsMonitorCountAndDesktopWidth() {
        assertEquals(1, RdpMonitorLayout.clampCount(0));
        assertEquals(16, RdpMonitorLayout.clampCount(17));
        assertEquals(16383, RdpMonitorLayout.maxMonitorWidth(2));
    }

    @Test
    public void clipsUpdatesToEachUnequalMonitor() {
        RdpMonitorLayout.Monitor[] monitors = RdpMonitorLayout.fromServer(
                new int[] {1600, 0, 856, 900, 0, 0, 1600, 1000}, 2);
        RdpMonitorLayout.Region first = monitors[0].intersect(1500, 880, 300, 40);
        RdpMonitorLayout.Region second = monitors[1].intersect(1500, 880, 300, 40);

        assertEquals(1500, first.sourceX);
        assertEquals(1500, first.destinationX);
        assertEquals(100, first.width);
        assertEquals(40, first.height);
        assertEquals(1600, second.sourceX);
        assertEquals(0, second.destinationX);
        assertEquals(200, second.width);
        assertEquals(20, second.height);
        assertNull(monitors[1].intersect(1500, 900, 300, 40));
        assertTrue(RdpMonitorLayout.matchesDesktop(monitors, 2456, 1000));
        assertFalse(RdpMonitorLayout.matchesDesktop(monitors, 2456, 900));
    }

    @Test
    public void rejectsMissingOrOverlappingHostMonitors() {
        assertNull(RdpMonitorLayout.fromServer(new int[] {0, 0, 1600, 900}, 2));
        assertNull(RdpMonitorLayout.fromServer(new int[] {0, 0, 1600, 900, 900, 0, 856, 900}, 2));
    }
}
