package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** The waiting targets, the limit of a rise and the text that explains it (SCN-002, SCN-016, SCN-017). */
@Tag("queue")
class QueueRulesTest {
    private val triage = Instant.parse("2026-12-16T13:00:00Z")

    // SCN-016: the targets of the five categories, in seconds.
    @Test
    fun scn016_theTargetsAreZeroSixHundredThirtySixHundredSeventyTwoHundredAndFourteenFourHundredSeconds() {
        assertEquals(listOf(0L, 600L, 3600L, 7200L, 14_400L), (1..5).map(QueueRules::target))
    }

    // SCN-016: a visit is over its target one second after it, never at it.
    @Test
    fun scn016_theOverdueInstantIsTheFirstSecondAfterTheTarget() {
        for (category in 1..5) {
            val target = QueueRules.target(category)
            assertEquals(triage.plusSeconds(target + 1), QueueRules.overdueAt(triage, category))
            assertEquals(0L, QueueRules.excess(category, target))
            assertEquals(1L, QueueRules.excess(category, target + 1))
        }
    }

    // SCN-017: only C3, C4 and C5 rise, and only after twice their target.
    @Test
    fun scn017_onlyTheCategoriesThreeToFiveRiseAfterTwiceTheirTarget() {
        assertEquals(listOf(false, false, true, true, true), (1..5).map(QueueRules::rises))
        assertEquals(listOf(7200L, 14_400L, 28_800L), (3..5).map(QueueRules::limit))
        for (category in 3..5) {
            assertEquals(triage.plusSeconds(QueueRules.limit(category) + 1), QueueRules.riseAt(triage, category))
        }
        assertEquals(2, QueueRules.effective(3, risen = true))
        assertEquals(4, QueueRules.effective(4, risen = false))
        assertEquals(4, QueueRules.effective(5, risen = true))
    }

    @Test
    fun theWaitIsWholeSecondsAndNeverNegative() {
        assertEquals(0L, QueueRules.waited(triage, triage.minusSeconds(30)))
        assertEquals(90L, QueueRules.waited(triage, triage.plusMillis(90_900)))
        assertEquals(2700L, QueueRules.waited(triage, triage.plusSeconds(2700)))
    }

    // SCN-002: only the minutes of the text are rounded up.
    @Test
    fun scn002_theReasonRoundsOnlyItsMinutesUp() {
        assertEquals("escalada de C4 a C3: espera 245 min > 2 x 120 min", QueueRules.reason(4, 14_700))
        assertEquals("escalada de C4 a C3: espera 241 min > 2 x 120 min", QueueRules.reason(4, 14_401))
        assertEquals("escalada de C3 a C2: espera 125 min > 2 x 60 min", QueueRules.reason(3, 7_500))
        assertEquals("escalada de C5 a C4: espera 481 min > 2 x 240 min", QueueRules.reason(5, 28_801))
        assertTrue(QueueRules.reason(3, 7_201).startsWith("escalada de C3 a C2: espera 121 min"))
        assertFalse(QueueRules.reason(3, 7_200).contains("espera 121"))
    }
}
