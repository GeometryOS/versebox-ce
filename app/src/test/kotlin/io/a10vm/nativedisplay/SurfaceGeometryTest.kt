// SPDX-License-Identifier: GPL-3.0-only
package io.a10vm.nativedisplay

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class SurfaceGeometryTest {
    @Test fun keepsGuestAspectWhenViewIsShorter() {
        assertArrayEquals(intArrayOf(972, 2160), SurfaceGeometry.fit(1080, 2400, 1080, 2160))
    }

    @Test fun fullScreenGuestFillsTheView() {
        assertArrayEquals(intArrayOf(1080, 2400), SurfaceGeometry.fit(1080, 2400, 1080, 2400))
    }

    @Test fun unattachedSessionKeepsTheAvailableArea() {
        assertArrayEquals(intArrayOf(1080, 2400), SurfaceGeometry.fit(0, 0, 1080, 2400))
    }

    @Test fun widerGuestIsLimitedByWidth() {
        assertArrayEquals(intArrayOf(1920, 1080), SurfaceGeometry.fit(1920, 1080, 1920, 1200))
    }
}
