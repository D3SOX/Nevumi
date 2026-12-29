package me.d3sox.nevumi.ui

import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import kotlin.test.*

/** A 640 x 480 camera picture that shows the QR code of [code]. */
internal fun pairingQrImage(code: String): BufferedImage {
    val matrix = pairingQrMatrix(code)
    val image = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
    val scale = 400 / matrix.size
    val left = (640 - matrix.size * scale) / 2
    val top = (480 - matrix.size * scale) / 2
    for (y in 0 until 480) for (x in 0 until 640) {
        val mx = (x - left) / scale; val my = (y - top) / scale
        val black = x >= left && y >= top && mx in 0 until matrix.size && my in 0 until matrix.size && matrix.modules[my * matrix.size + mx]
        image.setRGB(x, y, if (black) 0 else 0xFFFFFF)
    }
    return image
}

class PairingQrTest {
    private val invitation = "nevumi://pair/" + java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(450).also { java.util.Random(42).nextBytes(it) })

    @Test fun invitationsDecodeFromWebcamFramesAndCameraPlanesWithPaddingAndRotation() {
        val image = pairingQrImage(invitation)
        assertEquals(invitation, image.pairingInvitation())
        val padded = ByteBuffer.allocate(480 * (640 * 2 + 32) + 17).apply { position(17) }
        for (y in 0 until 480) for (x in 0 until 640) padded.put(17 + y * (640 * 2 + 32) + x * 2, (image.getRGB(x, y) and 255).toByte())
        val pixels = cameraLuminance(padded, 640, 480, 640 * 2 + 32, 2)
        assertEquals(invitation, decodePairingQr(pixels, 640, 480))
        val rotated = ByteArray(pixels.size)
        for (y in 0 until 480) for (x in 0 until 640) rotated[x * 480 + 479 - y] = pixels[y * 640 + x]
        assertEquals(invitation, decodePairingQr(rotated, 480, 640))
        assertNull(decodePairingQr(ByteArray(640 * 480) { 255.toByte() }, 640, 480))
        assertFailsWith<IllegalArgumentException> { pairingQrMatrix("https://example.com/") }
    }

    @Test fun denseQrPatternsCanStillBeDecoded() {
        assertEquals("nevumi://pair/" + "YQ".repeat(300), pairingQrImage("nevumi://pair/" + "YQ".repeat(300)).pairingInvitation())
    }
}
