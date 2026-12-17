package dev.urgencia.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.util.unit.DataSize

class SessionLimitsTest {
    @Test
    fun everyLimitMustBePositive() {
        assertEquals(1, SessionLimits(1, 1, 1, DataSize.ofBytes(1)).runsPerSession)
        for (invalid in 0..3) {
            val values = List(4) { if (it == invalid) 0 else 1 }
            assertThrows(IllegalArgumentException::class.java) {
                SessionLimits(values[0], values[1], values[2], DataSize.ofBytes(values[3].toLong()))
            }
        }
    }
}
