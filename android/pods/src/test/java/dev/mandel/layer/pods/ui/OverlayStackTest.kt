package dev.mandel.layer.pods.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayStackTest {
    @Test fun closingDefaultsLeavesTheShowThenTheFeed() {
        val vm = UiModel()
        vm.openOverlay(Overlay.ShowSettings("a"))
        vm.pushOverlay(Overlay.GlobalDefaults("a"))
        vm.closeOverlay(Overlay.GlobalDefaults("a"))
        assertEquals(listOf<Overlay>(Overlay.ShowSettings("a")), vm.overlayStack.toList())
        vm.closeOverlay(Overlay.ShowSettings("a"))
        assertNull(vm.overlay)
    }

    @Test fun closingAPageFromAppSettingsLeavesAppSettings() {
        for (page in listOf(Overlay.GlobalDefaults(), Overlay.ExportLibrary)) {
            val vm = UiModel()
            vm.openOverlay(Overlay.AppSettings())
            vm.pushOverlay(page)
            vm.closeOverlay(page)
            assertEquals(listOf<Overlay>(Overlay.AppSettings()), vm.overlayStack.toList())
        }
    }

    @Test fun closingTheSamePageTwiceLeavesItsParent() {
        val vm = UiModel()
        vm.openOverlay(Overlay.AppSettings())
        vm.pushOverlay(Overlay.ExportLibrary)
        repeat(2) { vm.closeOverlay(Overlay.ExportLibrary) } // ← and a swipe both finishing
        assertEquals(Overlay.AppSettings(), vm.overlay)
    }

    @Test fun aLateCloseLeavesWhatReplacedItAlone() {
        val vm = UiModel()
        vm.openOverlay(Overlay.AppSettings())
        vm.pushOverlay(Overlay.ExportLibrary)
        vm.overlay = Overlay.Downloads
        vm.closeOverlay(Overlay.ExportLibrary)
        vm.closeOverlay(Overlay.AppSettings())
        assertEquals(listOf<Overlay>(Overlay.Downloads), vm.overlayStack.toList())
    }

    @Test fun closingAParentTakesItsChildToo() {
        val vm = UiModel()
        vm.openOverlay(Overlay.AppSettings())
        vm.pushOverlay(Overlay.ExportLibrary)
        vm.closeOverlay(Overlay.AppSettings())
        assertTrue(vm.overlayStack.isEmpty())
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
