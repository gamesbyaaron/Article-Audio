package app.articleaudio

import org.junit.Assert.assertEquals
import org.junit.Test

class RetryAfterTest {
    @Test fun secondsAreUsed() = assertEquals(30, RetryAfter.seconds("30"))
    @Test fun missingMeansAMinute() = assertEquals(60, RetryAfter.seconds(null))
    @Test fun aDateMeansAMinute() = assertEquals(60, RetryAfter.seconds("Wed, 21 Oct 2026 07:28:00 GMT"))
    @Test fun tooShortIsRaised() = assertEquals(5, RetryAfter.seconds("0"))
    @Test fun tooLongIsCapped() = assertEquals(600, RetryAfter.seconds("86400"))

    @Test fun describedInWords() {
        assertEquals("a few seconds", RetryAfter.describe(10))
        assertEquals("about a minute", RetryAfter.describe(60))
        assertEquals("about 3 minutes", RetryAfter.describe(180))
    }
}
