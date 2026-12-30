package com.phoenix.droidvault.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The MMS identity used by both the dedupe set and the read-back.
 *
 * One function on both sides is the point: two spellings of the same key drift
 * silently, and a drifted read-back reports a message that IS there as missing
 * (or the reverse).
 */
class MmsSignatureTest {

    @Test
    fun `date and msg_box form the signature`() {
        assertEquals("1700000000000|1", MmsSignature.of(1700000000000L, 1))
        assertEquals("1700000000000|2", MmsSignature.of(1700000000000L, 2))
    }

    @Test
    fun `box differs means a different message`() {
        assertNotEquals(MmsSignature.of(5L, 1), MmsSignature.of(5L, 2))
    }

    @Test
    fun `missing fields normalise rather than throw`() {
        assertEquals("0|0", MmsSignature.of(null, null))
        assertEquals("5|0", MmsSignature.of(5L, null))
    }
}
