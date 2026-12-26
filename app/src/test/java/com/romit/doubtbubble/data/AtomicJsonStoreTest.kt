package com.romit.doubtbubble.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AtomicJsonStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeAtomically_writesContentAndCleansTmp() {
        val dir = tempFolder.newFolder("atomic_ok")
        val target = File(dir, "doubts.json")
        val payload = """[{"id":"1","title":"Hello"}]"""

        AtomicJsonStore.writeAtomically(target, payload)

        assertTrue(target.exists())
        assertEquals(payload, target.readText())
        assertFalse(File(dir, "doubts.json.tmp").exists())
    }

    @Test
    fun writeAtomically_overwritesExistingFileCleanly() {
        val dir = tempFolder.newFolder("atomic_overwrite")
        val target = File(dir, "doubts.json")
        target.writeText("""[{"id":"old"}]""")

        AtomicJsonStore.writeAtomically(target, """[{"id":"new"}]""")

        assertEquals("""[{"id":"new"}]""", target.readText())
        assertFalse(File(dir, "doubts.json.tmp").exists())
    }

    @Test
    fun preserveCorruptBackup_savesExactRawCopy() {
        val dir = tempFolder.newFolder("corrupt_bak")
        val target = File(dir, "doubts.json")
        val raw = """[{"id":"ok"}, "broken", null]"""
        target.writeText(raw)

        val backup = AtomicJsonStore.preserveCorruptBackup(target)

        assertNotNull(backup)
        assertTrue(backup!!.exists())
        assertEquals(raw, backup.readText())
        assertTrue(backup.name.startsWith("doubts.json.corrupt-"))
        assertTrue(backup.name.endsWith(".bak"))
    }

    @Test
    fun backupTransaction_commitsBothFilesAndCleansArtifacts() {
        val dir = tempFolder.newFolder("tx_ok")
        val vaultFile = File(dir, "vault_folders.json")
        val doubtsFile = File(dir, "doubts.json")
        vaultFile.writeText("""{"subjects":[{"id":"s0"}],"chapters":[]}""")
        doubtsFile.writeText("""[{"id":"d0"}]""")

        val newVault = """{"subjects":[{"id":"s0"},{"id":"s1"}],"chapters":[]}"""
        val newDoubts = """[{"id":"d0"},{"id":"d1"}]"""

        AtomicJsonStore.BackupTransaction.commitTwoFiles(
            baseDir = dir,
            vaultFile = vaultFile,
            vaultPayload = newVault,
            doubtsFile = doubtsFile,
            doubtsPayload = newDoubts
        )

        assertEquals(newVault, vaultFile.readText())
        assertEquals(newDoubts, doubtsFile.readText())
        assertFalse(File(dir, "backup_tx.journal").exists())
        assertFalse(File(dir, "vault_folders.json.txnew").exists())
        assertFalse(File(dir, "doubts.json.txnew").exists())
        assertFalse(File(dir, "vault_folders.json.txbak").exists())
        assertFalse(File(dir, "doubts.json.txbak").exists())
    }

    @Test
    fun backupTransaction_rollsBackBothFilesIfSecondSwapFails() {
        val dir = tempFolder.newFolder("tx_rollback")
        val vaultFile = File(dir, "vault_folders.json")
        val doubtsFile = File(dir, "doubts.json")
        val origVault = """{"subjects":[{"id":"orig"}],"chapters":[]}"""
        val origDoubts = """[{"id":"orig"}]"""
        vaultFile.writeText(origVault)
        doubtsFile.writeText(origDoubts)

        var threw = false
        try {
            AtomicJsonStore.BackupTransaction.commitTwoFiles(
                baseDir = dir,
                vaultFile = vaultFile,
                vaultPayload = """{"subjects":[{"id":"new"}],"chapters":[]}""",
                doubtsFile = doubtsFile,
                doubtsPayload = """[{"id":"new"}]""",
                beforeSecondSwapHook = {
                    throw IOException("Simulated crash before doubts swap")
                }
            )
        } catch (_: IOException) {
            threw = true
        }

        assertTrue(threw)
        assertEquals(origVault, vaultFile.readText())
        assertEquals(origDoubts, doubtsFile.readText())
        assertFalse(File(dir, "backup_tx.journal").exists())
        assertFalse(File(dir, "vault_folders.json.txnew").exists())
        assertFalse(File(dir, "doubts.json.txnew").exists())
    }

    @Test
    fun recoverIfNeeded_rollsBackMidCommitCrash() {
        val dir = tempFolder.newFolder("tx_recover_rollback")
        val vaultFile = File(dir, "vault_folders.json")
        val doubtsFile = File(dir, "doubts.json")
        val origVault = """{"subjects":[{"id":"old"}],"chapters":[]}"""
        val origDoubts = """[{"id":"old"}]"""

        // Simulate vault swapped, doubts still pending in .txnew
        vaultFile.writeText("""{"subjects":[{"id":"partial"}],"chapters":[]}""")
        doubtsFile.writeText(origDoubts)
        File(dir, "vault_folders.json.txbak").writeText(origVault)
        File(dir, "doubts.json.txbak").writeText(origDoubts)
        File(dir, "doubts.json.txnew").writeText("""[{"id":"partial"}]""")
        File(dir, "backup_tx.journal").writeText(
            """{"state":"PREPARED","vaultFile":"vault_folders.json","doubtsFile":"doubts.json","vaultExisted":true,"doubtsExisted":true}"""
        )

        val recovery = AtomicJsonStore.BackupTransaction.recoverIfNeeded(dir)

        assertFalse(recovery.uncertain)
        assertEquals(origVault, vaultFile.readText())
        assertEquals(origDoubts, doubtsFile.readText())
        assertFalse(File(dir, "backup_tx.journal").exists())
        assertFalse(File(dir, "doubts.json.txnew").exists())
        assertFalse(File(dir, "vault_folders.json.txbak").exists())
        assertFalse(File(dir, "doubts.json.txbak").exists())
    }

    @Test
    fun recoverIfNeeded_preservesPostCommitStateWhenBothNewGone() {
        val dir = tempFolder.newFolder("tx_recover_committed")
        val vaultFile = File(dir, "vault_folders.json")
        val doubtsFile = File(dir, "doubts.json")
        val committedVault = """{"subjects":[{"id":"committed"}],"chapters":[]}"""
        val committedDoubts = """[{"id":"committed"}]"""

        vaultFile.writeText(committedVault)
        doubtsFile.writeText(committedDoubts)
        File(dir, "vault_folders.json.txbak").writeText("""{"subjects":[{"id":"old"}],"chapters":[]}""")
        File(dir, "doubts.json.txbak").writeText("""[{"id":"old"}]""")
        File(dir, "backup_tx.journal").writeText(
            """{"state":"PREPARED","vaultFile":"vault_folders.json","doubtsFile":"doubts.json","vaultExisted":true,"doubtsExisted":true}"""
        )

        val recovery = AtomicJsonStore.BackupTransaction.recoverIfNeeded(dir)

        assertFalse(recovery.uncertain)
        assertEquals(committedVault, vaultFile.readText())
        assertEquals(committedDoubts, doubtsFile.readText())
        assertFalse(File(dir, "backup_tx.journal").exists())
        assertFalse(File(dir, "vault_folders.json.txbak").exists())
        assertFalse(File(dir, "doubts.json.txbak").exists())
    }

    @Test
    fun recoverIfNeeded_deletesNewlyCreatedFilesOnMidCommitRollback() {
        val dir = tempFolder.newFolder("tx_recover_fresh")
        val vaultFile = File(dir, "vault_folders.json")
        val doubtsFile = File(dir, "doubts.json")

        vaultFile.writeText("""{"subjects":[{"id":"partial"}],"chapters":[]}""")
        File(dir, "doubts.json.txnew").writeText("""[{"id":"partial"}]""")
        File(dir, "backup_tx.journal").writeText(
            """{"state":"PREPARED","vaultFile":"vault_folders.json","doubtsFile":"doubts.json","vaultExisted":false,"doubtsExisted":false}"""
        )

        val recovery = AtomicJsonStore.BackupTransaction.recoverIfNeeded(dir)

        assertFalse(recovery.uncertain)
        assertFalse(vaultFile.exists())
        assertFalse(doubtsFile.exists())
        assertFalse(File(dir, "backup_tx.journal").exists())
    }

    @Test
    fun recoverIfNeeded_missingTxBakPreservesJournalAndRemainingBackups() {
        val dir = tempFolder.newFolder("tx_missing_bak")
        val vaultFile = File(dir, "vault_folders.json")
        val doubtsFile = File(dir, "doubts.json")
        val origVault = """{"subjects":[{"id":"orig"}],"chapters":[]}"""
        val partialVault = """{"subjects":[{"id":"partial"}],"chapters":[]}"""
        val origDoubts = """[{"id":"orig"}]"""
        val journalFile = File(dir, "backup_tx.journal")
        val vaultBak = File(dir, "vault_folders.json.txbak")
        val doubtsNew = File(dir, "doubts.json.txnew")

        // vault was swapped and has .txbak, but doubts.json.txbak is missing.
        vaultFile.writeText(partialVault)
        doubtsFile.writeText(origDoubts)
        vaultBak.writeText(origVault)
        doubtsNew.writeText("""[{"id":"partial"}]""")
        journalFile.writeText(
            """{"state":"PREPARED","vaultFile":"vault_folders.json","doubtsFile":"doubts.json","vaultExisted":true,"doubtsExisted":true}"""
        )

        val recovery = AtomicJsonStore.BackupTransaction.recoverIfNeeded(dir)

        assertTrue(recovery.uncertain)
        assertNotNull(recovery.warning)
        assertTrue(journalFile.exists())
        assertTrue(vaultBak.exists())
        assertTrue(doubtsNew.exists())
        // Vault was safely restored from its intact .txbak while keeping the backup file preserved.
        assertEquals(origVault, vaultFile.readText())
        assertEquals(origDoubts, doubtsFile.readText())
    }

    @Test
    fun recoverIfNeeded_corruptJournalWithLeftoverArtifactsPreservesEvidence() {
        val dir = tempFolder.newFolder("tx_corrupt_journal")
        val vaultFile = File(dir, "vault_folders.json")
        val doubtsFile = File(dir, "doubts.json")
        val origVault = """{"subjects":[{"id":"live"}],"chapters":[]}"""
        val origDoubts = """[{"id":"live"}]"""
        vaultFile.writeText(origVault)
        doubtsFile.writeText(origDoubts)

        val journalFile = File(dir, "backup_tx.journal")
        val rawCorruptJournal = "{not valid json"
        journalFile.writeText(rawCorruptJournal)
        val leftoverNew = File(dir, "doubts.json.txnew").also { it.writeText("""[{"id":"pending"}]""") }
        val leftoverBak = File(dir, "vault_folders.json.txbak").also { it.writeText("""{"subjects":[{"id":"old"}]}""") }

        val first = AtomicJsonStore.BackupTransaction.recoverIfNeeded(dir)
        val second = AtomicJsonStore.BackupTransaction.recoverIfNeeded(dir)

        assertTrue(first.uncertain)
        assertTrue(second.uncertain)
        assertNotNull(first.warning)
        assertEquals(origVault, vaultFile.readText())
        assertEquals(origDoubts, doubtsFile.readText())
        assertTrue(journalFile.exists())
        assertTrue(leftoverNew.exists())
        assertTrue(leftoverBak.exists())

        val journalBackups = dir.listFiles { f ->
            f.name.startsWith("backup_tx.journal.journal-corrupt-") && f.name.endsWith(".bak")
        }.orEmpty()
        assertEquals(1, journalBackups.size)
        assertEquals(rawCorruptJournal, journalBackups.first().readText())
    }

    @Test
    fun recoverIfNeeded_isIdempotentWhenCleanAndWhenUncertain() {
        val cleanDir = tempFolder.newFolder("tx_idempotent_clean")
        val vaultFile = File(cleanDir, "vault_folders.json")
        val origVault = """{"subjects":[{"id":"ok"}],"chapters":[]}"""
        vaultFile.writeText(origVault)

        val r1 = AtomicJsonStore.BackupTransaction.recoverIfNeeded(cleanDir)
        val r2 = AtomicJsonStore.BackupTransaction.recoverIfNeeded(cleanDir)
        assertFalse(r1.uncertain)
        assertFalse(r2.uncertain)
        assertEquals(origVault, vaultFile.readText())

        val uncertainDir = tempFolder.newFolder("tx_idempotent_uncertain")
        val orphanBak = File(uncertainDir, "doubts.json.txbak").also { it.writeText("""[{"id":"orphan"}]""") }
        val u1 = AtomicJsonStore.BackupTransaction.recoverIfNeeded(uncertainDir)
        val u2 = AtomicJsonStore.BackupTransaction.recoverIfNeeded(uncertainDir)
        assertTrue(u1.uncertain)
        assertTrue(u2.uncertain)
        assertTrue(orphanBak.exists())
    }

    @Test
    fun replaceFileSafely_swapbakCreationFailurePreservesOriginalFile() {
        val dir = tempFolder.newFolder("swapbak_fail")
        val dst = File(dir, "doubts.json")
        val src = File(dir, "doubts.json.tmp")
        val origContent = """[{"id":"original"}]"""
        val newContent = """[{"id":"new"}]"""
        dst.writeText(origContent)
        src.writeText(newContent)

        // Block creating doubts.json.swapbak by placing a non-empty directory at that path.
        val blockingSwapBak = File(dir, "doubts.json.swapbak")
        assertTrue(blockingSwapBak.mkdir())
        File(blockingSwapBak, "blocker").writeText("locked")

        var threw = false
        try {
            AtomicJsonStore.replaceFileSafely(
                src = src,
                dst = dst,
                renameAttempt = { _, _ -> false }
            )
        } catch (_: IOException) {
            threw = true
        }

        assertTrue(threw)
        assertEquals(origContent, dst.readText())
        assertTrue(src.exists())
        assertEquals(newContent, src.readText())
    }
}
