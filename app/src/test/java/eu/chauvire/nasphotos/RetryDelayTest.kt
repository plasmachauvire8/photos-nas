package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.backup.retryDelaySeconds
import org.junit.Assert.assertEquals
import org.junit.Test

class RetryDelayTest {
    @Test fun doublePuisPlafonneA5Minutes() {
        assertEquals(listOf(30L, 60L, 120L, 240L, 300L, 300L), (1..6).map(::retryDelaySeconds))
        assertEquals(300L, retryDelaySeconds(1000))
    }
}
