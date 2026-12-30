package com.phoenix.droidvault.models

/**
 * MMS identity for an idempotent restore: `date|msg_box`.
 *
 * The same pair is computed on both sides of the comparison — the archived
 * message being restored and the row already in `content://mms` — so the two
 * cannot drift. SMS has its own normalised signature
 * ([com.phoenix.droidvault.utils.SmsViaRoot.signature]); MMS has no body to
 * compare cheaply (the text is in `part` rows, not the header), so the
 * timestamp plus the mailbox is the key, and it is shared the same way: one
 * function for the dedupe set and the read-back that verifies what landed.
 */
object MmsSignature {
    fun of(date: Any?, msgBox: Any?): String = "${date ?: 0}|${msgBox ?: 0}"
}
