package me.d3sox.nevumi.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SearchLinkTest {
    @Test fun findsTheSourceAndAddressOfAPastedLink() {
        fun youTube(url: String) = SearchLink(SearchSource.YOUTUBE, url)
        fun soundCloud(url: String) = SearchLink(SearchSource.SOUNDCLOUD, url)
        assertEquals(youTube("https://www.youtube.com/watch?v=dQw4w9WgXcQ"), searchLink(" https://www.youtube.com/watch?v=dQw4w9WgXcQ "))
        assertEquals(youTube("https://youtu.be/dQw4w9WgXcQ?si=a"), searchLink("youtu.be/dQw4w9WgXcQ?si=a"))
        assertEquals(youTube("https://music.youtube.com/playlist?list=PLx"), searchLink("http://Music.YouTube.com/playlist?list=PLx"))
        assertEquals(soundCloud("https://m.soundcloud.com/artist/song"), searchLink("m.soundcloud.com/artist/song"))
        assertEquals(soundCloud("https://on.soundcloud.com/AbC123"), searchLink("Listen to Song by Artist on #SoundCloud https://on.soundcloud.com/AbC123."))
        assertEquals(youTube("https://youtu.be/dQw4w9WgXcQ"), searchLink("https://example.org/?u=https://soundcloud.com/a/b [Song](https://youtu.be/dQw4w9WgXcQ)"))
        assertEquals(youTube("https://youtu.be/dQw4w9WgXcQ"), searchLink("[AC/DC](https://youtu.be/dQw4w9WgXcQ)"))
        listOf("[%s]", "{%s}", "(%s).", "«%s»", "‘%s’", "“%s”", "%s．", "%s。").forEach { around ->
            assertEquals(youTube("https://www.youtube.com/playlist?list=PLabcdefgh_-"), searchLink(around.replace("%s", "https://www.youtube.com/playlist?list=PLabcdefgh_-")), around)
        }
    }

    @Test fun leavesOtherTextToTheLibrary() {
        listOf("", "youtube", "soundcloud.com", "https://youtube.com/", "https://notyoutube.com/watch?v=a", "https://soundcloud.com.example.org/a/b",
            "https://example.org/soundcloud.com/a/b", "https://user@youtube.com/watch?v=a",
            "https://example.org/?u=https://youtube.com/channel/UC0123456789012345678901", "example.org/?u=youtu.be/dQw4w9WgXcQ",
            "example.org?u=https://youtube.com/channel/UC0123456789012345678901").forEach { assertNull(searchLink(it), it) }
    }
}
