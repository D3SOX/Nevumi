package me.d3sox.nevumi.playback

@kotlin.concurrent.Volatile private var lastFailure: String? = null

/**
 * Prints the cause of a failure that the player shows only as a general text, which Android writes to its log. A cause that repeats,
 * as in the player's update loop, is printed once.
 */
internal fun logPlaybackFailure(error: Throwable) {
    val text = playbackFailureText(error)
    if (text == lastFailure) return
    lastFailure = text
    println("Playback failed: $text")
}

/** The type and message of [error] and its cause, without addresses, as a stream's address can contain the server login. */
internal fun playbackFailureText(error: Throwable): String = generateSequence(error) { it.cause }.take(3)
    .joinToString(", caused by ") { "${it::class.simpleName}: ${it.message?.replace(Regex("""\w+://\S+"""), "[address]")}" }
