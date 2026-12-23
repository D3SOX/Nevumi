package me.d3sox.nevumi.library

/**
 * Puts genres back together that a music server split inside their parentheses. Navidrome splits genre tags at every slash, comma
 * and semicolon, so "Techno (Peak Time / Driving)" arrives as "Techno (Peak Time" and "Driving)". It does not tell which of them it
 * was, so the parts are joined with a slash, as music stores write such genres. A parenthesis that never closes joins nothing.
 */
internal fun joinSplitGenres(genres: List<String>): List<String> {
    fun opened(genre: String) = genre.count { it == '(' } - genre.count { it == ')' }
    if (genres.none { opened(it) > 0 }) return genres
    val joined = mutableListOf<String>()
    var start = 0
    while (start < genres.size) {
        var open = 0
        val end = (start until genres.size).firstOrNull { open += opened(genres[it]); open <= 0 } ?: start
        joined += genres.subList(start, end + 1).joinToString(" / ")
        start = end + 1
    }
    return joined
}
