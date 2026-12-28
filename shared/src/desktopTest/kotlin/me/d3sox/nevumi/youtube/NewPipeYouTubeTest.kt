package me.d3sox.nevumi.youtube

import kotlinx.coroutines.sync.Mutex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NewPipeYouTubeTest {
    @Test fun onlyYouTubeAddressesNameAPage() {
        NewPipeYouTube().use { youTube ->
            val channel = "UC0123456789012345678901"
            listOf("https://www.youtube.com/channel/$channel", "https://music.youtube.com/channel/$channel?si=a", "youtube.com/channel/$channel",
                "https://www.youtube.com/channel/$channel/videos")
                .forEach { assertEquals(channel, youTube.browseId(it), it) }
            assertEquals("VLPLabcdefghij", youTube.browseId("https://www.youtube.com/playlist?list=PLabcdefghij"))
            listOf("https://music.youtube.com/browse/MPREb_abc%5Fdef", "https://notyoutube.com/channel/$channel", "https://example.org/youtube.com/channel/$channel",
                "https://example.org/?u=https://youtube.com/channel/$channel").forEach { assertNull(youTube.browseId(it), it) }
        }
    }

    @Test fun rememberingAVideoForgetsExpiredAddressesAndIdleLookups() {
        NewPipeYouTube().use { youTube ->
            val audio = YouTubeAudio("https://media.test/a", "audio/mp4", 1, 128)
            youTube.lookups["expired"] = Mutex()
            youTube.lookups["failed"] = Mutex()
            youTube.lookups["running"] = Mutex(locked = true)
            youTube.remember("expired", NewPipeYouTube.Found(audio, expiresAt = 1_000), now = 0)
            youTube.remember("current", NewPipeYouTube.Found(audio, expiresAt = 10_000), now = 2_000)

            assertEquals(setOf("current"), youTube.found.keys)
            assertEquals(setOf("running"), youTube.lookups.keys)
        }
    }
}
