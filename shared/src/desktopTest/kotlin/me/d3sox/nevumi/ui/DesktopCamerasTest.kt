package me.d3sox.nevumi.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/** FFmpeg only lists devices in its log, so these are logs of the bundled version. */
class DesktopCamerasTest {
    @Test fun windowsCamerasUseThePathThatTellsEqualModelsApart() {
        val log = """
            [in#0 @ 000001d2] "Integrated Camera" (video)
            [in#0 @ 000001d2]   Alternative name "@device_pnp_\\?\usb#vid_04f2#1"
            [in#0 @ 000001d2] "OBS Virtual Camera" (none)
            [in#0 @ 000001d2]   Alternative name "@device_sw_{860BB310}"
            [in#0 @ 000001d2] "Capture card" (audio, video)
            [in#0 @ 000001d2]   Alternative name "@device_pnp_\\?\usb#vid_0fd9#2"
            [in#0 @ 000001d2] "Microphone (Realtek)" (audio)
            [in#0 @ 000001d2]   Alternative name "@device_cm_{33D9A762}"
            Error opening input files: Immediate exit requested
        """.trimIndent().lines()
        assertEquals(listOf(DesktopCamera("@device_pnp_\\\\?\\usb#vid_04f2#1", "Integrated Camera"),
            DesktopCamera("@device_pnp_\\\\?\\usb#vid_0fd9#2", "Capture card")), windowsCameras(log))
    }

    @Test fun macCamerasLeaveOutScreensAndMicrophones() {
        val log = """
            [AVFoundation indev @ 0x7f8] AVFoundation video devices:
            [AVFoundation indev @ 0x7f8] [0] FaceTime HD Camera
            [AVFoundation indev @ 0x7f8] [1] Capture screen 0
            [AVFoundation indev @ 0x7f8] AVFoundation audio devices:
            [AVFoundation indev @ 0x7f8] [0] MacBook Pro Microphone
            [in#0 @ 0x7f8] Error opening input: Input/output error
        """.trimIndent().lines()
        assertEquals(listOf(DesktopCamera("0", "FaceTime HD Camera")), macCameras(log))
    }
}
