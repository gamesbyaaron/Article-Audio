package app.articleaudio

/** How long to wait after Wikipedia says "too many requests". Pure Kotlin, unit tested. */
object RetryAfter {
    const val DEFAULT_SECONDS = 60

    /**
     * Seconds from a Retry-After header. It is normally a number of seconds; anything else
     * (missing, or a date) falls back to a minute. Kept between 5 seconds and 10 minutes.
     */
    fun seconds(header: String?): Int =
        (header?.trim()?.toIntOrNull() ?: DEFAULT_SECONDS).coerceIn(5, 600)

    /** "about a minute", "about 3 minutes", "a few seconds". */
    fun describe(seconds: Int): String = when {
        seconds < 20 -> "a few seconds"
        seconds < 90 -> "about a minute"
        else -> "about ${(seconds + 30) / 60} minutes"
    }
}
