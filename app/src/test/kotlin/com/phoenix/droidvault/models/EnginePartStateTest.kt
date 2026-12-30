package com.phoenix.droidvault.models

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The engine's `ACTION:PART|...|STATE:` numbers are a wire format, and two
 * readers now depend on them: what the run screen draws, and the run verdict
 * (a backup that loses a part still reports `GLOBAL_DONE`, so the verdict has
 * to notice state 4 by itself). Both ask [enginePartState] so the two cannot
 * disagree about which number means "failed".
 */
class EnginePartStateTest {

    @Test
    fun `every published state decodes to the part state the engine means`() {
        assertEquals(PartState.RUNNING, enginePartState(1))
        assertEquals(PartState.DONE, enginePartState(2))
        assertEquals(PartState.SKIPPED, enginePartState(3))
        assertEquals(PartState.FAILED, enginePartState(4))
    }

    @Test
    fun `an unknown state is not read as a failure`() {
        // A state a future engine adds is "no news yet", never a failed part: a
        // fabricated failure would block a restore for a reason nobody can
        // explain, and §4.44's fail-closed rule belongs to WRITES, not to the
        // labelling of progress.
        assertEquals(PartState.PENDING, enginePartState(0))
        assertEquals(PartState.PENDING, enginePartState(9))
    }
}
