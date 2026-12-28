package me.d3sox.nevumi.ui

/** A YouTube or SoundCloud address in a search, with the source that finds it. */
internal data class SearchLink(val source: SearchSource, val url: String)

private val links = Regex("""(?<![\w./@-])(?:https?://)?((?:(?:www|m|music)\.)?youtube\.com|(?:www\.)?youtu\.be|(?:(?:www|m|on)\.)?soundcloud\.com)(/[^\s/]\S*)""",
    RegexOption.IGNORE_CASE)

/** The first YouTube or SoundCloud address in [text], which may surround it with words like the text these apps share. */
internal fun searchLink(text: String): SearchLink? {
    // An address inside another one, such as in the query of a redirect, belongs to that other site.
    // A bracket or quote starts a new address, as in the Markdown link [AC/DC](https://...).
    val (host, path) = links.findAll(text).firstOrNull { link -> text.substring(0, link.range.first).takeLastWhile { !it.isWhitespace() && it !in "([<\"" }.none { it in "/=" } }
        ?.destructured ?: return null
    val source = if (host.endsWith("soundcloud.com", ignoreCase = true)) SearchSource.SOUNDCLOUD else SearchSource.YOUTUBE
    // Punctuation after an address belongs to the text around it; the listed characters can end an address.
    return SearchLink(source, "https://${host.lowercase()}${path.trimEnd { !it.isLetterOrDigit() && it !in "/-_=" }}")
}
