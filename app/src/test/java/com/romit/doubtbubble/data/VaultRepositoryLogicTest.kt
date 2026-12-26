package com.romit.doubtbubble.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VaultRepositoryLogicTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseVaultJson_wrongTypeSubjectsThrows() {
        val malformedObject = """{"subjects":{"s1":{"id":"s1","name":"Maths"}},"chapters":[]}"""
        val malformedString = """{"subjects":"corrupt","chapters":[]}"""

        var threwObject = false
        try {
            VaultRepository.parseVaultJson(malformedObject)
        } catch (_: IllegalArgumentException) {
            threwObject = true
        }

        var threwString = false
        try {
            VaultRepository.parseVaultJson(malformedString)
        } catch (_: IllegalArgumentException) {
            threwString = true
        }

        assertTrue(threwObject)
        assertTrue(threwString)
    }

    @Test
    fun parseVaultJson_wrongTypeChaptersThrows() {
        val malformedNumber = """{"subjects":[],"chapters":42}"""
        val malformedObject = """{"subjects":[],"chapters":{"c1":{"id":"c1"}}}"""

        var threwNumber = false
        try {
            VaultRepository.parseVaultJson(malformedNumber)
        } catch (_: IllegalArgumentException) {
            threwNumber = true
        }

        var threwObject = false
        try {
            VaultRepository.parseVaultJson(malformedObject)
        } catch (_: IllegalArgumentException) {
            threwObject = true
        }

        assertTrue(threwNumber)
        assertTrue(threwObject)
    }

    @Test
    fun parseVaultJson_validAndMissingOrNullContainersParseCleanly() {
        val emptyParsed = VaultRepository.parseVaultJson("""{"subjects":null}""")
        assertEquals(0, emptyParsed.subjects.size)
        assertEquals(0, emptyParsed.chapters.size)
        assertEquals(0, emptyParsed.skippedEntries)

        val validParsed = VaultRepository.parseVaultJson(
            """{"subjects":[{"id":"s1","name":"Physics"}],"chapters":[{"id":"c1","subjectId":"s1","name":"Optics"}]}"""
        )
        assertEquals(1, validParsed.subjects.size)
        assertEquals("Physics", validParsed.subjects.first().name)
        assertEquals(1, validParsed.chapters.size)
        assertEquals("Optics", validParsed.chapters.first().name)
        assertEquals(0, validParsed.skippedEntries)
    }

    @Test
    fun resolveSkippedEntriesOutcome_malformedWithBackupStaysWritableAndWarns() {
        val dir = tempFolder.newFolder("vault_bak_ok")
        val backup = File(dir, "vault_folders.json.corrupt-20261226.bak").also { it.writeText("{}") }

        val outcome = VaultRepository.resolveSkippedEntriesOutcome(
            skippedEntries = 2,
            backupFile = backup
        )

        assertFalse(outcome.readOnly)
        assertNull(outcome.loadError)
        assertNotNull(outcome.loadWarning)
        assertTrue(outcome.loadWarning!!.contains("2 malformed Vault entries"))
        assertTrue(outcome.loadWarning!!.contains(backup.name))
    }

    @Test
    fun resolveSkippedEntriesOutcome_malformedWithFailedBackupSetsReadOnly() {
        val outcome = VaultRepository.resolveSkippedEntriesOutcome(
            skippedEntries = 1,
            backupFile = null
        )

        assertTrue(outcome.readOnly)
        assertNotNull(outcome.loadError)
        assertNotNull(outcome.loadWarning)
        assertTrue(outcome.loadWarning!!.contains("1 malformed Vault entry"))
        assertTrue(outcome.loadWarning!!.contains("read-only"))
    }

    @Test
    fun persistPayloadIfWritable_afterBackupFailureCannotOverwriteOriginalFile() {
        val dir = tempFolder.newFolder("vault_bak_fail_ro")
        val storageFile = File(dir, "vault_folders.json")
        val rawOriginal = """{"subjects":[{"id":"s1","name":"Maths"},"broken"],"chapters":[]}"""
        storageFile.writeText(rawOriginal)

        val parsed = VaultRepository.parseVaultJson(rawOriginal)
        assertEquals(1, parsed.skippedEntries)

        val outcome = VaultRepository.resolveSkippedEntriesOutcome(
            skippedEntries = parsed.skippedEntries,
            backupFile = null
        )
        assertTrue(outcome.readOnly)

        val (saved, writeError) = VaultRepository.persistPayloadIfWritable(
            storageFile = storageFile,
            readOnly = outcome.readOnly,
            lastLoadError = outcome.loadError,
            payload = """{"subjects":[{"id":"s1","name":"Mutated"}],"chapters":[]}"""
        )

        assertFalse(saved)
        assertNotNull(writeError)
        assertEquals(outcome.loadError, writeError)
        assertEquals(rawOriginal, storageFile.readText())
    }
}
