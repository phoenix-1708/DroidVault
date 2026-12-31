package com.phoenix.droidvault.utils

import com.phoenix.droidvault.models.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one folder-naming resolver: portable, collision-free and deterministic.
 *
 * Two apps can share a label, two labels can sanitise to the same folder, and
 * Windows/exFAT fold case — so a folder name is an allocation problem, not a
 * string transform. These tests pin the allocation and the migration plan.
 */
class VaultFoldersTest {

    private fun app(label: String, folder: String = "") =
        AppInfo(packageName = "com.example.app", label = label, vaultFolder = folder)

    @Test
    fun folderForUsesTheResolvedFolderAndFallsBackToSafeLabel() {
        assertEquals(
            "Brave (com.brave.browser)",
            VaultFolders.folderFor(app("Brave", "Brave (com.brave.browser)"))
        )
        assertEquals("Apple Music", VaultFolders.folderFor(app("Apple Music")))
        assertEquals("Tachiyomi - X", VaultFolders.folderFor(app("Tachiyomi: X")))
    }

    @Test
    fun protocolSafeRejectsPathAndProtocolBreakageButKeepsLegacyColon() {
        assertTrue(VaultFolders.isProtocolSafe("Brave"))
        assertTrue(VaultFolders.isProtocolSafe("Brave (com.brave.browser)"))
        // Legacy root-created folder: not Windows-portable, still restorable.
        assertTrue(VaultFolders.isProtocolSafe("Tachiyomi: Mangakakalot"))
        for (bad in listOf("", ".", "..", "a/b", "a\\b", "a|b", "a\nb", "a\rb", "a\tb", "a\u0000b")) {
            assertFalse("accepted ${bad.replace("\n", "\\n")}", VaultFolders.isProtocolSafe(bad))
        }
        assertFalse(VaultFolders.isProtocolSafe("x".repeat(256)))
        assertTrue(VaultFolders.isProtocolSafe("x".repeat(255)))
    }

    @Test
    fun allocatorReusesTheFolderThePackageAlreadyOwns() {
        val allocator = VaultFolders.Allocator(
            listOf(
                VaultFolders.FolderOwner("Old Name", "com.example.app"),
                VaultFolders.FolderOwner("Unrelated", "com.example.other")
            )
        )
        assertEquals("Old Name", allocator.allocate("New Label", "com.example.app"))
    }

    @Test
    fun allocatorPrefersTheOwnedFolderMatchingTheCurrentLabel() {
        val allocator = VaultFolders.Allocator(
            listOf(
                VaultFolders.FolderOwner("Alpha", "com.example.app"),
                VaultFolders.FolderOwner("Beta", "com.example.app")
            )
        )
        assertEquals("Beta", allocator.allocate("Beta", "com.example.app"))
    }

    @Test
    fun allocatorDisambiguatesSameLabelWithPackageSuffix() {
        val allocator = VaultFolders.Allocator(
            listOf(VaultFolders.FolderOwner("Settings", "com.android.settings"))
        )
        assertEquals("Settings", allocator.allocate("Settings", "com.android.settings"))
        assertEquals(
            "Settings (com.vendor.settings)",
            allocator.allocate("Settings", "com.vendor.settings")
        )
    }

    @Test
    fun allocatorTreatsCaseVariantsAsTheSameFolder() {
        val allocator = VaultFolders.Allocator(
            listOf(VaultFolders.FolderOwner("Brave", "com.brave.one"))
        )
        // Telegram/telegram are two folders on Android, one on Windows.
        assertEquals("Brave", allocator.allocate("Brave", "com.brave.one"))
        assertEquals("brave (com.brave.two)", allocator.allocate("brave", "com.brave.two"))
    }

    @Test
    fun allocatorIncrementsPastAnOccupiedDisambiguatedName() {
        val allocator = VaultFolders.Allocator(
            listOf(
                VaultFolders.FolderOwner("Foo", "com.example.one"),
                VaultFolders.FolderOwner("Foo (com.example.two)", "com.example.three")
            )
        )
        assertEquals("Foo (com.example.two 2)", allocator.allocate("Foo", "com.example.two"))
    }

    @Test
    fun allocatorResultDoesNotDependOnExistingListOrder() {
        val existing = listOf(
            VaultFolders.FolderOwner("Brave", "com.brave.one"),
            VaultFolders.FolderOwner("Settings", "com.android.settings")
        )
        val forward = VaultFolders.Allocator(existing)
        val reverse = VaultFolders.Allocator(existing.reversed())
        assertEquals(
            forward.allocate("Brave", "com.brave.two"),
            reverse.allocate("Brave", "com.brave.two")
        )
        assertEquals(
            forward.allocate("Settings", "com.vendor.settings"),
            reverse.allocate("Settings", "com.vendor.settings")
        )
    }

    @Test
    fun allocatorKeepsEveryNameWithinTheByteCapAndPortable() {
        val longCjk = "字".repeat(200)
        val longPkg = "com.example." + "verylongsegment".repeat(10)
        val allocator = VaultFolders.Allocator(
            listOf(VaultFolders.FolderOwner("字".repeat(85), "com.existing"))
        )
        val first = allocator.allocate(longCjk, longPkg)
        val second = allocator.allocate(longCjk, "com.example.another")
        for (name in listOf(first, second)) {
            assertTrue(name.toByteArray(Charsets.UTF_8).size <= VaultFolders.MAX_FOLDER_BYTES)
            assertTrue(VaultFolders.isProtocolSafe(name))
            assertEquals(name, ShellQuote.safeLabel(name))
            assertFalse(name.startsWith('.'))
            assertFalse(name.endsWith('.'))
            assertFalse(name.endsWith(' '))
        }
        assertNotEquals(first.lowercase(), second.lowercase())
    }

    @Test
    fun allocatorDoesNotLeaveReservedDosNamesOnTheCollisionPath() {
        val allocator = VaultFolders.Allocator(emptyList())
        assertEquals("_CON", allocator.allocate("CON", "com.example.one"))
        assertEquals("_CON (com.example.two)", allocator.allocate("CON", "com.example.two"))
    }

    @Test
    fun planMovesLeavesUniquePortableFoldersAlone() {
        val moves = VaultFolders.planMoves(
            listOf(
                VaultFolders.FolderOwner("Brave", "com.brave.browser"),
                VaultFolders.FolderOwner("Apple Music", "com.apple.android.music"),
                VaultFolders.FolderOwner("AB DM", "com.ab.dm")
            )
        )
        assertTrue(moves.isEmpty())
    }

    @Test
    fun planMovesRenamesNonPortableFoldersToThePortableName() {
        val moves = VaultFolders.planMoves(
            listOf(
                VaultFolders.FolderOwner("Tachiyomi: Mangakakalot", "eu.kanade.tachiyomi.mi"),
                VaultFolders.FolderOwner("Brave", "com.brave.browser")
            )
        )
        assertEquals(
            mapOf("Tachiyomi: Mangakakalot" to "Tachiyomi - Mangakakalot"),
            moves
        )
    }

    @Test
    fun planMovesDisambiguatesWhenThePortableNameIsAlreadyTaken() {
        val moves = VaultFolders.planMoves(
            listOf(
                VaultFolders.FolderOwner("Foo: Bar", "com.example.one"),
                VaultFolders.FolderOwner("Foo - Bar", "com.example.two")
            )
        )
        assertEquals(mapOf("Foo: Bar" to "Foo - Bar (com.example.one)"), moves)
    }

    @Test
    fun planMovesResolvesCaseCollisionsSoWindowsCanHoldBoth() {
        val moves = VaultFolders.planMoves(
            listOf(
                VaultFolders.FolderOwner("Brave", "com.brave.one"),
                VaultFolders.FolderOwner("brave", "com.brave.two")
            )
        )
        assertEquals(mapOf("brave" to "brave (com.brave.two)"), moves)
    }

    @Test
    fun planMovesUsesStableOwnerlessFallbackAndReachesAFixedPoint() {
        val first = VaultFolders.planMoves(
            listOf(
                VaultFolders.FolderOwner("Foo: Bar", ""),
                VaultFolders.FolderOwner("Foo - Bar", "com.example.other"),
                VaultFolders.FolderOwner("Telegram", "org.telegram.messenger"),
                VaultFolders.FolderOwner("telegram", "org.telegram.other")
            )
        )
        val repeat = VaultFolders.planMoves(
            listOf(
                VaultFolders.FolderOwner("telegram", "org.telegram.other"),
                VaultFolders.FolderOwner("Foo - Bar", "com.example.other"),
                VaultFolders.FolderOwner("Telegram", "org.telegram.messenger"),
                VaultFolders.FolderOwner("Foo: Bar", "")
            )
        )
        assertEquals(first, repeat)
        val target = first.getValue("Foo: Bar")
        assertTrue(target.startsWith("Foo - Bar (legacy-"))
        assertTrue(target.toByteArray(Charsets.UTF_8).size <= VaultFolders.MAX_FOLDER_BYTES)

        val after = VaultFolders.planMoves(
            listOf(
                VaultFolders.FolderOwner(target, ""),
                VaultFolders.FolderOwner("Foo - Bar", "com.example.other"),
                VaultFolders.FolderOwner("Telegram", "org.telegram.messenger"),
                VaultFolders.FolderOwner("telegram (org.telegram.other)", "org.telegram.other")
            )
        )
        assertTrue(after.isEmpty())
    }

    @Test
    fun planMovesProducesNamesThatAreAllPortableAndCaseUnique() {
        val entries = listOf(
            VaultFolders.FolderOwner("COM1", "com.example.com1"),
            VaultFolders.FolderOwner("com1", "com.example.com1b"),
            VaultFolders.FolderOwner("Foo? Bar", "com.example.foo"),
            VaultFolders.FolderOwner("Foo - Bar", "com.example.foobar"),
            VaultFolders.FolderOwner("Ends. ", "com.example.dot")
        )
        val moves = VaultFolders.planMoves(entries)
        val result = entries.map { moves[it.name] ?: it.name }
        assertEquals(result.size, result.map { it.lowercase() }.distinct().size)
        for (name in result) {
            assertEquals(name, ShellQuote.safeLabel(name))
            assertTrue(VaultFolders.isProtocolSafe(name))
            assertTrue(name.toByteArray(Charsets.UTF_8).size <= VaultFolders.MAX_FOLDER_BYTES)
        }
    }
}
