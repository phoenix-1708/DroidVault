package com.phoenix.droidvault.models

import java.io.ByteArrayOutputStream

/** One contact parsed from a `Contacts.vcf` archive card. */
data class ContactCard(
    val name: String?,
    val phones: List<String>,
    val photoBase64: String?
)

/**
 * Pure vCard (2.1) parsing and contact identity for the Contacts restore path.
 *
 * Kept out of `DeviceManager` so the two defects it fixes are unit-testable:
 *
 * - Android's multi-vCard export wraps quoted-printable lines with a trailing
 *   `=` and a continuation line that starts with NO leading whitespace. The old
 *   parser only joined lines starting with a space/tab, so the trailing `=`
 *   reached `decodeQuotedPrintable` and crashed the whole import on this
 *   device's own archive.
 * - A contact restore must be idempotent like Messages and Calls. The old
 *   importer re-inserted every card, so restoring the same archive twice
 *   doubled the address book.
 */
object ContactVCard {

    /**
     * Join the physical lines of a vCard into logical lines.
     *
     * Two fold styles are produced by Android: standard ` ` / tab continuation
     * (used for PHOTO base64 chains) and quoted-printable soft breaks, where a
     * line ends with `=` and the next continues immediately.
     */
    fun unfold(lines: List<String>): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < lines.size) {
            var cur = lines[i]
            i++
            val quotedPrintable = cur.contains("QUOTED-PRINTABLE", ignoreCase = true)
            while (i < lines.size) {
                if (quotedPrintable && cur.endsWith("=")) {
                    cur = cur.dropLast(1) + lines[i]
                    i++
                } else if (lines[i].startsWith(" ") || lines[i].startsWith("\t")) {
                    cur += lines[i].substring(1)
                    i++
                } else {
                    break
                }
            }
            out.add(cur)
        }
        return out
    }

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    fun decodeQuotedPrintable(input: String): String {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '=' && i + 2 < input.length) {
                val hi = hex(input[i + 1])
                val lo = hex(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            out.write(c.code and 0xFF)
            i++
        }
        return out.toString("UTF-8")
    }

    /** Parse the logical cards from a `Contacts.vcf` file's lines. */
    fun parse(lines: List<String>): List<ContactCard> {
        val cards = ArrayList<ContactCard>()
        var name: String? = null
        var phones = ArrayList<String>()
        var photo: String? = null
        for (line in unfold(lines)) {
            when {
                line.startsWith("BEGIN:VCARD", true) -> {
                    name = null
                    phones = ArrayList()
                    photo = null
                }

                line.startsWith("FN:", true) || line.startsWith("FN;", true) -> {
                    val v = line.substringAfter(":").trim()
                    name = if (line.contains("ENCODING=QUOTED-PRINTABLE", true)) {
                        decodeQuotedPrintable(v)
                    } else {
                        v
                    }
                }

                (line.startsWith("N:", true) || line.startsWith("N;", true)) && name == null -> {
                    val v = line.substringAfter(":").trim()
                    val d = if (line.contains("ENCODING=QUOTED-PRINTABLE", true)) {
                        decodeQuotedPrintable(v)
                    } else {
                        v
                    }
                    name = d.split(";").filter { it.isNotBlank() }.joinToString(" ")
                }

                line.startsWith("TEL", true) -> {
                    val n = line.substringAfter(":").trim()
                    if (n.isNotEmpty()) phones.add(n)
                }

                line.startsWith("PHOTO", true) -> {
                    photo = line.substringAfter(":").trim()
                }

                line.startsWith("END:VCARD", true) -> {
                    if (!name.isNullOrEmpty() || phones.isNotEmpty()) {
                        cards.add(ContactCard(name, phones.toList(), photo))
                    }
                }
            }
        }
        return cards
    }

    /** Digits-only phone key so formatting differences cannot defeat the dedupe. */
    fun normalizePhone(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val digits = buildString {
            for (c in raw) if (c.isDigit()) append(c)
        }
        return digits.ifEmpty { raw.trim().lowercase() }
    }

    /**
     * Identity of a card: its display name plus its sorted phone set. This is
     * what the importer writes (name + phones), so an existing contact written
     * by a previous restore matches the card it came from.
     */
    fun signature(name: String?, phones: List<String>): String {
        val n = name?.trim()?.lowercase().orEmpty()
        val p = phones.map { normalizePhone(it) }
            .filter { it.isNotEmpty() }
            .sorted()
        return n + "|" + p.joinToString(",")
    }

    fun signature(card: ContactCard): String = signature(card.name, card.phones)

    /**
     * Split [cards] into the ones not already in [existing] and the number
     * skipped. Duplicates inside the same archive are NOT collapsed against
     * each other: two genuinely distinct name-only cards in a fresh backup
     * must still both restore.
     */
    fun withoutExisting(
        cards: List<ContactCard>,
        existing: Set<String>
    ): Pair<List<ContactCard>, Int> {
        val fresh = ArrayList<ContactCard>(cards.size)
        var duplicates = 0
        for (card in cards) {
            if (signature(card) in existing) duplicates++ else fresh.add(card)
        }
        return fresh to duplicates
    }
}
