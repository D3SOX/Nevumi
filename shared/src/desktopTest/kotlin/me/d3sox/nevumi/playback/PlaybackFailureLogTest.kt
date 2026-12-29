package me.d3sox.nevumi.playback

import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackFailureLogTest {
    @Test
    fun aLoggedFailureNamesItsCauseWithoutTheStreamAddress() {
        val cause = IllegalStateException("Timed out [url=https://music.example/rest/stream.view?u=me&t=secret, timeout=5]")
        assertEquals("RuntimeException: Cannot open [address], caused by IllegalStateException: Timed out [url=[address] timeout=5]",
            playbackFailureText(RuntimeException("Cannot open https://me:secret@music.example/song", cause)))
    }
}
