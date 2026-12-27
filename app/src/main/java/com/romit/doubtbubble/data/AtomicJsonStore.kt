package com.romit.doubtbubble.data

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Durable atomic JSON persistence helpers shared by [DoubtRepository] and [VaultRepository].
 * Never falls back to direct truncating writes against live files.
 */
object AtomicJsonStore {

    private const val BACKUP_TX_JOURNAL_NAME = "backup_tx.journal"
    private const val TX_NEW_SUFFIX = ".txnew"
    private const val TX_BAK_SUFFIX = ".txbak"

    /**
     * Atomically writes [payload] to [target] using a same-directory `.tmp` file,
     * `fd.sync()`, and atomic rename/move. Throws [IOException] if durable persistence fails.
     */
    @Throws(IOException::class)
    fun writeAtomically(target: File, payload: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create parent directory: ${parent.absolutePath}")
        }
        val tmpFile = File(parent, "${target.name}.tmp")
        val bytes = payload.toByteArray(StandardCharsets.UTF_8)
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmpFile.exists() || (bytes.isNotEmpty() && tmpFile.length() != bytes.size.toLong())) {
                throw IOException("Temporary file verification failed: ${tmpFile.absolutePath}")
            }
            replaceFileSafely(tmpFile, target)
        } catch (e: IOException) {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            throw IOException("Atomic write failed for ${target.name}: ${e.message}", e)
        }
    }

    /**
     * Saves a durable byte-for-byte backup of [source] before any mutation or backfill
     * can overwrite it (used when malformed array entries were skipped during load).
     */
    fun preserveCorruptBackup(source: File, tag: String = "corrupt"): File? {
        if (!source.exists() || !source.isFile || source.length() <= 0L) return null
        val parent = source.parentFile ?: return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val backupFile = File(parent, "${source.name}.$tag-$stamp.bak")
        return try {
            copyFileDurably(source, backupFile)
            backupFile
        } catch (_: Exception) {
            runCatching { if (backupFile.exists()) backupFile.delete() }
            null
        }
    }

    @Throws(IOException::class)
    internal fun copyFileDurably(source: File, dest: File) {
        val parent = dest.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create backup directory: ${parent.absolutePath}")
        }
        val tmpDest = File(parent, "${dest.name}.tmp")
        try {
            source.inputStream().use { input ->
                FileOutputStream(tmpDest).use { output ->
                    input.copyTo(output)
                    output.flush()
                    output.fd.sync()
                }
            }
            replaceFileSafely(tmpDest, dest)
        } catch (e: Exception) {
            runCatching { if (tmpDest.exists()) tmpDest.delete() }
            if (e is IOException) throw e
            throw IOException("Durable copy failed: ${e.message}", e)
        }
    }

    @Throws(IOException::class)
    internal fun replaceFileSafely(
        src: File,
        dst: File,
        renameAttempt: (File, File) -> Boolean = { from, to -> from.renameTo(to) }
    ) {
        if (renameAttempt(src, dst)) {
            return
        }
        val bakFile = if (dst.exists() && dst.length() > 0L) {
            File(dst.parentFile, "${dst.name}.swapbak").also { bak ->
                try {
                    dst.inputStream().use { input ->
                        FileOutputStream(bak).use { output ->
                            input.copyTo(output)
                            output.flush()
                            output.fd.sync()
                        }
                    }
                    if (!bak.exists() || bak.length() != dst.length()) {
                        throw IOException("Swap backup verification failed for ${bak.name}")
                    }
                } catch (e: Exception) {
                    runCatching { if (bak.exists()) bak.delete() }
                    throw IOException(
                        "Could not create recoverable backup ${bak.name} before replacing ${dst.name}: ${e.message}",
                        e
                    )
                }
            }
        } else {
            null
        }

        try {
            try {
                Files.move(
                    src.toPath(),
                    dst.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    src.toPath(),
                    dst.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            if (!dst.exists()) {
                throw IOException("Move succeeded but target missing: ${dst.absolutePath}")
            }
            bakFile?.let { runCatching { it.delete() } }
        } catch (e: Exception) {
            if (bakFile != null && bakFile.exists() && (!dst.exists() || dst.length() == 0L)) {
                runCatching {
                    Files.move(
                        bakFile.toPath(),
                        dst.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            }
            if (e is IOException) throw e
            throw IOException("Could not replace ${dst.name}: ${e.message}", e)
        }
    }

    /**
     * Journaled two-file commit protocol keeping `vault_folders.json` and `doubts.json`
     * mutually consistent even across `SIGKILL`, `ENOSPC`, or power loss mid-restore.
     */
    object BackupTransaction {

        data class RecoveryResult(
            val uncertain: Boolean = false,
            val warning: String? = null
        )

        private fun journalFile(baseDir: File): File = File(baseDir, BACKUP_TX_JOURNAL_NAME)

        private fun newFileFor(live: File): File = File(live.parentFile, "${live.name}$TX_NEW_SUFFIX")

        private fun bakFileFor(live: File): File = File(live.parentFile, "${live.name}$TX_BAK_SUFFIX")

        private fun findTransactionArtifacts(baseDir: File): List<File> {
            return baseDir.listFiles { f ->
                f.isFile && (f.name.endsWith(TX_NEW_SUFFIX) || f.name.endsWith(TX_BAK_SUFFIX))
            }?.sortedBy { it.name }.orEmpty()
        }

        private fun preserveJournalOnce(journal: File): File? {
            val parent = journal.parentFile ?: return null
            val existing = parent.listFiles { f ->
                f.isFile &&
                    f.name.startsWith("${journal.name}.journal-corrupt-") &&
                    f.name.endsWith(".bak")
            }?.maxByOrNull { it.name }
            if (existing != null && existing.length() > 0L) {
                return existing
            }
            return preserveCorruptBackup(journal, tag = "journal-corrupt")
        }

        /**
         * Recovers any incomplete two-file backup transaction found in [baseDir].
         * Must be called under [RepoLock.LOCK] before reading live repository JSON files.
         *
         * On uncertain recovery (e.g., missing `.txbak` during rollback or corrupt journal with
         * leftover `.txnew`/`.txbak` artifacts), all evidence is preserved on disk and
         * [RecoveryResult.uncertain] is returned as `true` so callers fail closed.
         */
        fun recoverIfNeeded(baseDir: File): RecoveryResult {
            val journal = journalFile(baseDir)
            if (!journal.exists()) {
                val orphanArtifacts = findTransactionArtifacts(baseDir)
                return if (orphanArtifacts.isNotEmpty()) {
                    val names = orphanArtifacts.joinToString(", ") { it.name }
                    RecoveryResult(
                        uncertain = true,
                        warning = "Backup recovery uncertain — leftover transaction artifacts found without journal ($names); opened read-only"
                    )
                } else {
                    RecoveryResult(uncertain = false, warning = null)
                }
            }

            val info = runCatching { JSONObject(journal.readText(StandardCharsets.UTF_8)) }.getOrNull()
            if (info == null) {
                val savedJournal = preserveJournalOnce(journal)
                val artifacts = findTransactionArtifacts(baseDir)
                val savedNote = savedJournal?.let { " (journal saved as ${it.name})" } ?: " (journal backup failed)"
                if (artifacts.isNotEmpty()) {
                    val names = artifacts.joinToString(", ") { it.name }
                    return RecoveryResult(
                        uncertain = true,
                        warning = "Backup journal corrupted with leftover transaction artifacts ($names)$savedNote; opened read-only to preserve data"
                    )
                }
                if (savedJournal == null) {
                    return RecoveryResult(
                        uncertain = true,
                        warning = "Backup journal corrupted and could not be backed up; opened read-only to preserve data"
                    )
                }
                runCatching { journal.delete() }
                return RecoveryResult(
                    uncertain = false,
                    warning = "Archived unreadable backup journal$savedNote"
                )
            }

            val vaultName = info.optString("vaultFile", "vault_folders.json")
            val doubtsName = info.optString("doubtsFile", "doubts.json")
            val vaultExisted = info.optBoolean("vaultExisted", true)
            val doubtsExisted = info.optBoolean("doubtsExisted", true)

            val vaultLive = File(baseDir, vaultName)
            val doubtsLive = File(baseDir, doubtsName)
            val vaultNew = newFileFor(vaultLive)
            val doubtsNew = newFileFor(doubtsLive)
            val vaultBak = bakFileFor(vaultLive)
            val doubtsBak = bakFileFor(doubtsLive)

            val bothSwapped = !vaultNew.exists() && !doubtsNew.exists()
            if (!bothSwapped) {
                // Crash occurred before both live files were replaced: roll back both.
                val vaultOk = restoreSingle(vaultLive, vaultBak, vaultExisted)
                val doubtsOk = restoreSingle(doubtsLive, doubtsBak, doubtsExisted)
                if (!vaultOk || !doubtsOk) {
                    val failed = buildList {
                        if (!vaultOk) add(vaultName)
                        if (!doubtsOk) add(doubtsName)
                    }.joinToString(", ")
                    return RecoveryResult(
                        uncertain = true,
                        warning = "Backup rollback incomplete for $failed; transaction journal and backups preserved — opened read-only"
                    )
                }
            }

            runCatching { if (vaultNew.exists()) vaultNew.delete() }
            runCatching { if (doubtsNew.exists()) doubtsNew.delete() }
            runCatching { if (journal.exists()) journal.delete() }
            runCatching { if (vaultBak.exists()) vaultBak.delete() }
            runCatching { if (doubtsBak.exists()) doubtsBak.delete() }
            return RecoveryResult(uncertain = false, warning = null)
        }

        /**
         * Atomically prepares, journals, swaps, and cleans up both JSON files.
         * Optional [beforeSecondSwapHook] allows deterministic failure-injection tests.
         */
        @Throws(IOException::class)
        fun commitTwoFiles(
            baseDir: File,
            vaultFile: File,
            vaultPayload: String,
            doubtsFile: File,
            doubtsPayload: String,
            beforeSecondSwapHook: (() -> Unit)? = null
        ) {
            if (!baseDir.exists() && !baseDir.mkdirs()) {
                throw IOException("Could not create storage directory: ${baseDir.absolutePath}")
            }
            // Recover any stale transaction before starting a fresh one.
            val preRecovery = recoverIfNeeded(baseDir)
            if (preRecovery.uncertain) {
                throw IOException(
                    preRecovery.warning ?: "Previous backup recovery is incomplete; refusing to overwrite files"
                )
            }

            val vaultNew = newFileFor(vaultFile)
            val doubtsNew = newFileFor(doubtsFile)
            val vaultBak = bakFileFor(vaultFile)
            val doubtsBak = bakFileFor(doubtsFile)
            val journal = journalFile(baseDir)

            val vaultExisted = vaultFile.exists()
            val doubtsExisted = doubtsFile.exists()

            // Prepare phase: live files remain untouched until both .txnew & .txbak are durable.
            try {
                if (vaultExisted) copyFileDurably(vaultFile, vaultBak)
                if (doubtsExisted) copyFileDurably(doubtsFile, doubtsBak)

                writeAtomically(vaultNew, vaultPayload)
                writeAtomically(doubtsNew, doubtsPayload)

                val journalJson = JSONObject().apply {
                    put("state", "PREPARED")
                    put("vaultFile", vaultFile.name)
                    put("doubtsFile", doubtsFile.name)
                    put("vaultExisted", vaultExisted)
                    put("doubtsExisted", doubtsExisted)
                }.toString()
                writeAtomically(journal, journalJson)
            } catch (e: Exception) {
                runCatching { if (vaultNew.exists()) vaultNew.delete() }
                runCatching { if (doubtsNew.exists()) doubtsNew.delete() }
                runCatching { if (journal.exists()) journal.delete() }
                runCatching { if (vaultBak.exists()) vaultBak.delete() }
                runCatching { if (doubtsBak.exists()) doubtsBak.delete() }
                if (e is IOException) throw e
                throw IOException("Backup prepare failed: ${e.message}", e)
            }

            // Commit phase: swap both prepared files into place; roll back any swapped file on failure.
            var swappedVault = false
            var swappedDoubts = false
            try {
                replaceFileSafely(vaultNew, vaultFile)
                swappedVault = true
                beforeSecondSwapHook?.invoke()
                replaceFileSafely(doubtsNew, doubtsFile)
                swappedDoubts = true
            } catch (e: Exception) {
                val vaultOk = if (swappedVault) {
                    restoreSingle(vaultFile, vaultBak, vaultExisted)
                } else {
                    true
                }
                val doubtsOk = if (swappedDoubts) {
                    restoreSingle(doubtsFile, doubtsBak, doubtsExisted)
                } else {
                    true
                }
                if (vaultOk && doubtsOk) {
                    runCatching { if (vaultNew.exists()) vaultNew.delete() }
                    runCatching { if (doubtsNew.exists()) doubtsNew.delete() }
                    runCatching { if (journal.exists()) journal.delete() }
                    runCatching { if (vaultBak.exists()) vaultBak.delete() }
                    runCatching { if (doubtsBak.exists()) doubtsBak.delete() }
                    if (e is IOException) throw e
                    throw IOException("Backup commit failed and was rolled back: ${e.message}", e)
                }
                throw IOException(
                    "Backup commit failed and rollback was incomplete; journal and backups preserved: ${e.message}",
                    e
                )
            }

            // Both live files are now durably replaced; remove journal first, then backups.
            runCatching { if (journal.exists()) journal.delete() }
            runCatching { if (vaultBak.exists()) vaultBak.delete() }
            runCatching { if (doubtsBak.exists()) doubtsBak.delete() }
        }

        private fun restoreSingle(live: File, bak: File, existed: Boolean): Boolean {
            return try {
                if (existed) {
                    if (!bak.exists() || !bak.isFile) {
                        return false
                    }
                    copyFileDurably(bak, live)
                    true
                } else {
                    if (live.exists()) {
                        live.delete()
                    } else {
                        true
                    }
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
