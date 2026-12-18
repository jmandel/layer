package dev.mandel.layer.pods.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayStackTest {
    @Test fun defaultsGoBackToTheShowThenTheFeed() {
        val vm = UiModel()
        vm.openOverlay(Overlay.ShowSettings("a"))
        vm.pushOverlay(Overlay.GlobalDefaults("a"))
        assertEquals(Overlay.GlobalDefaults("a"), vm.overlay)
        assertTrue(vm.popOverlay())
        assertEquals(Overlay.ShowSettings("a"), vm.overlay)
        assertTrue(vm.popOverlay())
        assertNull(vm.overlay)
        assertFalse(vm.popOverlay())
    }

    @Test fun pagesFromAppSettingsGoBackToAppSettings() {
        for (page in listOf(Overlay.GlobalDefaults(), Overlay.ExportLibrary)) {
            val vm = UiModel()
            vm.openOverlay(Overlay.AppSettings())
            vm.pushOverlay(page)
            assertEquals(page, vm.overlay)
            vm.popOverlay()
            assertEquals(Overlay.AppSettings(), vm.overlay)
            vm.popOverlay()
            assertNull(vm.overlay)
        }
    }

    @Test fun dismissClosesEveryPage() {
        val vm = UiModel()
        vm.openOverlay(Overlay.AppSettings())
        vm.pushOverlay(Overlay.ExportLibrary)
        vm.dismissOverlays()
        assertNull(vm.overlay)
        assertTrue(vm.overlayStack.isEmpty())
    }

    @Test fun settingTheOverlayReplacesTheStackAndDoubleTapsDontStack() {
        val vm = UiModel()
        vm.overlay = Overlay.AppSettings()
        vm.pushOverlay(Overlay.ExportLibrary)
        vm.pushOverlay(Overlay.ExportLibrary)
        assertEquals(listOf(Overlay.AppSettings(), Overlay.ExportLibrary), vm.overlayStack.toList())
        vm.overlay = Overlay.AddShow()
        assertEquals(listOf<Overlay>(Overlay.AddShow()), vm.overlayStack.toList())
        vm.overlay = null
        assertTrue(vm.overlayStack.isEmpty())
    }
}
