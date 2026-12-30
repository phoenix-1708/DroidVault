package com.phoenix.droidvault

import com.phoenix.droidvault.models.ContactCard
import com.phoenix.droidvault.models.ContactVCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contacts restore is tested through the pure vCard layer: unfolding,
 * quoted-printable decoding, field parsing and the idempotency signature.
 */
class ContactVCardTest {

    @Test
    fun `standard folded lines are joined and values parsed`() {
        val cards = ContactVCard.parse(
            listOf(
                "BEGIN:VCARD",
                "VERSION:2.1",
                "N:SSC;Hari;;;",
                "FN:Hari SSC",
                "TEL;CELL;PREF:959-795-5794",
                "TEL;HOME:045-224-83105",
                "PHOTO;ENCODING=BASE64;JPEG:/9j/4AAQ",
                " AAQEAAAHIAAAAAAQw",
                "END:VCARD"
            )
        )
        assertEquals(1, cards.size)
        assertEquals("Hari SSC", cards[0].name)
        assertEquals(listOf("959-795-5794", "045-224-83105"), cards[0].phones)
        assertEquals("/9j/4AAQAAQEAAAHIAAAAAAQw", cards[0].photoBase64)
    }

    @Test
    fun `quoted printable soft wraps without leading space are unfolded`() {
        // Shape measured from this device's Contacts.vcf: Android ends the
        // physical line with '=' and the continuation starts with '=' and no
        // leading whitespace. The old parser left the trailing '=' in place and
        // decodeQuotedPrintable threw on it, aborting the whole restore.
        val cards = ContactVCard.parse(
            listOf(
                "BEGIN:VCARD",
                "FN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:=48=65=6C=6C=6F=",
                "=20=57=6F=72=6C=64",
                "TEL;CELL;PREF:123",
                "END:VCARD"
            )
        )
        assertEquals(1, cards.size)
        assertEquals("Hello World", cards[0].name)
        assertEquals(listOf("123"), cards[0].phones)
    }

    @Test
    fun `quoted printable decodes utf8 bytes`() {
        // "ẞ" (E1 BA 9E) followed by a space and "ä" (C3 A4).
        val decoded = ContactVCard.decodeQuotedPrintable("=E1=BA=9E=20=C3=A4")
        assertEquals("\u1E9E \u00E4", decoded)
    }

    @Test
    fun `decode quoted printable does not throw on malformed escape`() {
        assertEquals("A=B", ContactVCard.decodeQuotedPrintable("A=B"))
        assertEquals("tail=", ContactVCard.decodeQuotedPrintable("tail="))
    }

    @Test
    fun `name falls back to N when FN is absent`() {
        val cards = ContactVCard.parse(
            listOf(
                "BEGIN:VCARD",
                "N:Deepak(House);Jeya;;;",
                "TEL;CELL:555",
                "END:VCARD"
            )
        )
        assertEquals(1, cards.size)
        assertEquals("Deepak(House) Jeya", cards[0].name)
    }

    @Test
    fun `card with neither name nor phone is ignored`() {
        val cards = ContactVCard.parse(
            listOf(
                "BEGIN:VCARD",
                "EMAIL:x@y.invalid",
                "END:VCARD"
            )
        )
        assertTrue(cards.isEmpty())
    }

    @Test
    fun `phone formatting and order do not change the signature`() {
        val a = ContactVCard.signature("Hari", listOf("959-795-5794", "(045) 224 83105"))
        val b = ContactVCard.signature(" hari ", listOf("04522483105", "9597955794"))
        assertEquals(a, b)
    }

    @Test
    fun `different phone or name is a different contact`() {
        val base = ContactVCard.signature("Hari", listOf("9597955794"))
        assertFalse(base == ContactVCard.signature("Hari", listOf("9999999999")))
        assertFalse(base == ContactVCard.signature("Hari S", listOf("9597955794")))
    }

    @Test
    fun `existing cards are skipped and fresh cards kept`() {
        val cards = listOf(
            ContactCard("Hari", listOf("959-795-5794"), null),
            ContactCard("New Person", listOf("111"), null)
        )
        val existing = setOf(ContactVCard.signature("hari", listOf("9597955794")))
        val (fresh, duplicates) = ContactVCard.withoutExisting(cards, existing)
        assertEquals(1, duplicates)
        assertEquals(1, fresh.size)
        assertEquals("New Person", fresh[0].name)
    }

    @Test
    fun `restoring the same archive twice adds nothing the second time`() {
        val cards = ContactVCard.parse(
            listOf(
                "BEGIN:VCARD",
                "FN:Alpha",
                "TEL:111",
                "END:VCARD",
                "BEGIN:VCARD",
                "FN:Beta",
                "TEL:222",
                "END:VCARD"
            )
        )
        val first = ContactVCard.withoutExisting(cards, emptySet())
        assertEquals(2, first.first.size)
        assertEquals(0, first.second)
        // The provider now holds what the first pass wrote.
        val store = first.first.map { ContactVCard.signature(it) }.toSet()
        val second = ContactVCard.withoutExisting(cards, store)
        assertTrue(second.first.isEmpty())
        assertEquals(2, second.second)
    }

    @Test
    fun `distinct same-name cards in one archive are both restored when absent`() {
        // Two separate contacts that share a name and have no phone look
        // identical; a fresh restore must still add both (as before).
        val cards = ContactVCard.parse(
            listOf(
                "BEGIN:VCARD",
                "FN:John",
                "END:VCARD",
                "BEGIN:VCARD",
                "FN:John",
                "END:VCARD"
            )
        )
        val (fresh, duplicates) = ContactVCard.withoutExisting(cards, emptySet())
        assertEquals(2, fresh.size)
        assertEquals(0, duplicates)
    }
}
