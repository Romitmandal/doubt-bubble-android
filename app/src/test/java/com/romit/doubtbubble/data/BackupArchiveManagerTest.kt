package com.romit.doubtbubble.data

import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.model.VaultChapter
import com.romit.doubtbubble.model.VaultSubject
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupArchiveManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeAppStorage(
        rootDir: File,
        val packageName: String
    ) {
        val filesDir = File(rootDir, "data/user/0/$packageName/files").apply { mkdirs() }
        val capturesDir = File(filesDir, DoubtRepository.CAPTURES_DIR_NAME).apply { mkdirs() }
        val attachmentsDir = File(filesDir, BackupArchiveManager.ATTACHMENTS_DIR_NAME).apply { mkdirs() }
        val doubtsFile = File(filesDir, "doubts.json")
        val vaultFile = File(filesDir, "vault_folders.json")

        var doubts: MutableList<DoubtItem> = mutableListOf()
        var subjects: MutableList<VaultSubject> = mutableListOf()
        var chapters: MutableList<VaultChapter> = mutableListOf()
        var shortCodeCounter: Int = 1
        var doubtsReadOnly: Boolean = false
        var vaultReadOnly: Boolean = false

        fun writeImage(relativeName: String, content: ByteArray): File {
            val file = File(capturesDir, relativeName)
            file.parentFile?.mkdirs()
            file.writeBytes(content)
            return file
        }

        fun writeAttachment(relativeName: String, content: ByteArray): File {
            val file = File(attachmentsDir, relativeName)
            file.parentFile?.mkdirs()
            file.writeBytes(content)
            return file
        }

        fun writeLiveJson() {
            doubtsFile.writeText(DoubtJsonCodec.toJsonArray(doubts).toString())
            vaultFile.writeText(VaultRepository.buildJsonObject(subjects, chapters).toString())
        }

        fun exportZipBytes(): Pair<ByteArray, BackupArchiveManager.BackupExportResult> {
            val baos = ByteArrayOutputStream()
            val result = BackupArchiveManager.exportArchiveToStream(
                source = BackupArchiveManager.ExportSource(
                    doubts = doubts.toList(),
                    subjects = subjects.toList(),
                    chapters = chapters.toList(),
                    vaultJson = VaultRepository.buildJsonObject(subjects, chapters),
                    sourcePackage = packageName,
                    capturesDir = capturesDir,
                    attachmentsDir = attachmentsDir
                ),
                outputStream = baos
            )
            return baos.toByteArray() to result
        }

        fun importBytes(
            bytes: ByteArray,
            beforeSecondSwapHook: (() -> Unit)? = null
        ): BackupArchiveManager.ImportCommitPlan {
            val plan = BackupArchiveManager.importFromStream(
                inputStream = ByteArrayInputStream(bytes),
                context = BackupArchiveManager.ImportContext(
                    baseDir = filesDir,
                    capturesDir = capturesDir,
                    attachmentsDir = attachmentsDir,
                    vaultFile = vaultFile,
                    doubtsFile = doubtsFile,
                    existingDoubts = doubts.toList(),
                    existingSubjects = subjects.toList(),
                    existingChapters = chapters.toList(),
                    initialShortCodeCounter = shortCodeCounter,
                    isDoubtsReadOnly = doubtsReadOnly,
                    isVaultReadOnly = vaultReadOnly,
                    beforeSecondSwapHook = beforeSecondSwapHook
                )
            )
            doubts = plan.nextDoubts.toMutableList()
            subjects = plan.nextSubjects.toMutableList()
            chapters = plan.nextChapters.toMutableList()
            shortCodeCounter = plan.nextShortCodeCounter
            return plan
        }
    }

    private fun fakeJpeg(marker: Int): ByteArray =
        byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
            0x00, 0x01, marker.toByte(), (marker * 3).toByte(), 0xFF.toByte(), 0xD9.toByte()
        )

    private fun fakePng(marker: Int): ByteArray =
        byteArrayOf(
            0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
            0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, marker.toByte()
        )

    private fun fakePdf(label: String): ByteArray =
        "%PDF-1.4\n% $label\n%%EOF\n".toByteArray(StandardCharsets.UTF_8)

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun readZipEntries(zipBytes: ByteArray): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    out[entry.name] = zis.readBytes()
                }
                zis.closeEntry()
            }
        }
        return out
    }

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
            zos.finish()
        }
        return baos.toByteArray()
    }

    private fun baseDoubt(
        id: String,
        title: String = "Doubt $id",
        content: String = "Body $id",
        imagePath: String? = null,
        attachmentPaths: List<String> = emptyList(),
        vaultSubjectId: String? = null,
        vaultChapterId: String? = null,
        isVaulted: Boolean = false,
        solutionText: String = "",
        shortCode: String = ""
    ) = DoubtItem(
        id = id,
        title = title,
        content = content,
        dateIso = "2026-12-26",
        createdAtMillis = 1_766_700_000_000L,
        imagePath = imagePath,
        category = DoubtItem.CATEGORY_DOUBT,
        vaultSubjectId = vaultSubjectId,
        vaultChapterId = vaultChapterId,
        isVaulted = isVaulted,
        isDirectVaultNote = isVaulted,
        shortCode = shortCode,
        solutionText = solutionText,
        attachmentPaths = attachmentPaths
    )

    @Test
    fun stableToDevMigration_restoresMultipleImagesAndAttachmentsWithRelativeRemapping() {
        val stable = FakeAppStorage(tempFolder.newFolder("stable"), "com.romit.doubtbubble")
        val dev = FakeAppStorage(tempFolder.newFolder("dev"), "com.romit.doubtbubble.dev")

        val img1Bytes = fakeJpeg(1)
        val img2Bytes = fakePng(2)
        val txtBytes = "Formula sheet: sin²θ + cos²θ = 1".toByteArray(StandardCharsets.UTF_8)
        val pdfBytes = fakePdf("Trig Notes")

        val stableImg1 = stable.writeImage("q1.jpg", img1Bytes)
        val stableImg2 = stable.writeImage("q2.png", img2Bytes)
        val stableTxt = stable.writeAttachment("notes.txt", txtBytes)
        val stablePdf = stable.writeAttachment("derivations.pdf", pdfBytes)

        val subject = VaultSubject("sub_m", "Maths", "#76A9FA", 0, 100L)
        val chapter = VaultChapter("ch_trig", "sub_m", "Trigonometry", 0, 200L)
        stable.subjects.add(subject)
        stable.chapters.add(chapter)

        val d1 = baseDoubt(
            id = "d1",
            title = "Q1",
            content = "[red]__cos θ__[/red]",
            imagePath = stableImg1.absolutePath,
            attachmentPaths = listOf(stableTxt.absolutePath),
            shortCode = "DB-01",
            solutionText = "**Use identity**"
        )
        val d2 = baseDoubt(
            id = "d2",
            title = "Vault Q2",
            imagePath = stableImg2.absolutePath,
            attachmentPaths = listOf(stablePdf.absolutePath),
            vaultSubjectId = subject.id,
            vaultChapterId = chapter.id,
            isVaulted = true,
            shortCode = "DB-02"
        )
        stable.doubts.addAll(listOf(d1, d2))

        val (zipBytes, exportRes) = stable.exportZipBytes()
        assertFalse(exportRes.hasMediaIssues)
        assertEquals(2, exportRes.exportedDoubts)
        assertEquals(2, exportRes.packagedImagesCount)
        assertEquals(2, exportRes.packagedAttachmentsCount)

        // Verify archive backup.json contains NO absolute Stable storage path.
        val archiveEntries = readZipEntries(zipBytes)
        val manifestText = String(archiveEntries.getValue(BackupArchiveManager.MANIFEST_ENTRY_NAME), StandardCharsets.UTF_8)
        assertFalse(manifestText.contains("/data/user/0/com.romit.doubtbubble/"))
        assertTrue(manifestText.contains("media/"))
        assertTrue(manifestText.contains("com.romit.doubtbubble"))

        // Import into Dev storage.
        val plan = dev.importBytes(zipBytes)
        val res = plan.result
        assertTrue(res.isFullySuccessful)
        assertFalse(res.isLegacyJsonBackup)
        assertEquals(2, res.importedDoubts)
        assertEquals(1, res.importedSubjects)
        assertEquals(1, res.importedChapters)
        assertEquals(2, res.restoredImagesCount)
        assertEquals(2, res.restoredAttachmentsCount)
        assertEquals(0, res.missingMediaCount)

        val devD1 = dev.doubts.first { it.id == "d1" }
        val devD2 = dev.doubts.first { it.id == "d2" }
        assertNotNull(devD1.imagePath)
        assertNotNull(devD2.imagePath)
        assertTrue(devD1.imagePath!!.startsWith(dev.capturesDir.absolutePath))
        assertTrue(devD2.imagePath!!.startsWith(dev.capturesDir.absolutePath))
        assertFalse(devD1.imagePath!!.contains("com.romit.doubtbubble/"))
        assertEquals(sha256(img1Bytes), sha256(File(devD1.imagePath!!).readBytes()))
        assertEquals(sha256(img2Bytes), sha256(File(devD2.imagePath!!).readBytes()))
        assertEquals("[red]__cos θ__[/red]", devD1.content)
        assertEquals("**Use identity**", devD1.solutionText)

        assertEquals(1, devD1.attachmentPaths.size)
        assertEquals(1, devD2.attachmentPaths.size)
        assertTrue(devD1.attachmentPaths[0].startsWith(dev.attachmentsDir.absolutePath))
        assertTrue(devD2.attachmentPaths[0].startsWith(dev.attachmentsDir.absolutePath))
        assertEquals(sha256(txtBytes), sha256(File(devD1.attachmentPaths[0]).readBytes()))
        assertEquals(sha256(pdfBytes), sha256(File(devD2.attachmentPaths[0]).readBytes()))

        // Persisted doubts.json in Dev points solely to Dev's own paths.
        val devJsonOnDisk = dev.doubtsFile.readText()
        assertFalse(devJsonOnDisk.contains("com.romit.doubtbubble/files"))
        assertTrue(devJsonOnDisk.contains("com.romit.doubtbubble.dev/files"))
        // Original Stable files remain untouched.
        assertTrue(stableImg1.exists())
        assertTrue(stableImg2.exists())
        assertTrue(stableTxt.exists())
        assertTrue(stablePdf.exists())
    }

    @Test
    fun duplicateFilenames_andExistingDestinationFilesAreNeverOverwritten() {
        val stable = FakeAppStorage(tempFolder.newFolder("dup_src"), "com.romit.doubtbubble")
        val dev = FakeAppStorage(tempFolder.newFolder("dup_dst"), "com.romit.doubtbubble.dev")

        val existingBytes = fakeJpeg(99)
        val existingFile = dev.writeImage("photo.jpg", existingBytes)
        val existingItem = baseDoubt(id = "existing", imagePath = existingFile.absolutePath, shortCode = "DB-01")
        dev.doubts.add(existingItem)
        dev.writeLiveJson()

        val bytesA = fakeJpeg(11)
        val bytesB = fakeJpeg(22)
        val srcA = stable.writeImage("dirA/photo.jpg", bytesA)
        val srcB = stable.writeImage("dirB/photo.jpg", bytesB)
        stable.doubts.add(baseDoubt(id = "a", imagePath = srcA.absolutePath, shortCode = "DB-01"))
        stable.doubts.add(baseDoubt(id = "b", imagePath = srcB.absolutePath, shortCode = "DB-02"))

        val (zipBytes, exportRes) = stable.exportZipBytes()
        assertEquals(2, exportRes.packagedImagesCount)

        val plan = dev.importBytes(zipBytes)
        assertTrue(plan.result.isFullySuccessful)
        assertEquals(2, plan.result.importedDoubts)
        assertEquals(2, plan.result.restoredImagesCount)

        // Existing destination file and record remain byte-for-byte intact.
        assertEquals(sha256(existingBytes), sha256(existingFile.readBytes()))
        assertEquals(existingFile.absolutePath, dev.doubts.first { it.id == "existing" }.imagePath)

        val pathA = dev.doubts.first { it.id == "a" }.imagePath!!
        val pathB = dev.doubts.first { it.id == "b" }.imagePath!!
        assertTrue(pathA != existingFile.absolutePath)
        assertTrue(pathB != existingFile.absolutePath)
        assertTrue(pathA != pathB)
        assertEquals(sha256(bytesA), sha256(File(pathA).readBytes()))
        assertEquals(sha256(bytesB), sha256(File(pathB).readBytes()))
    }

    @Test
    fun sharedImageAcrossCopiedItems_isPackagedOnceAndReconnected() {
        val stable = FakeAppStorage(tempFolder.newFolder("shared_src"), "com.romit.doubtbubble")
        val dev = FakeAppStorage(tempFolder.newFolder("shared_dst"), "com.romit.doubtbubble.dev")

        val sharedBytes = fakeJpeg(7)
        val sharedFile = stable.writeImage("shared.jpg", sharedBytes)
        stable.doubts.add(baseDoubt(id = "orig", imagePath = sharedFile.absolutePath, shortCode = "DB-01"))
        stable.doubts.add(baseDoubt(id = "copy", imagePath = sharedFile.absolutePath, shortCode = "DB-02"))

        val (zipBytes, exportRes) = stable.exportZipBytes()
        assertEquals(1, exportRes.packagedImagesCount)

        val plan = dev.importBytes(zipBytes)
        assertEquals(2, plan.result.importedDoubts)
        assertEquals(1, plan.result.restoredImagesCount)
        val origPath = dev.doubts.first { it.id == "orig" }.imagePath
        val copyPath = dev.doubts.first { it.id == "copy" }.imagePath
        assertNotNull(origPath)
        assertEquals(origPath, copyPath)
        assertEquals(sha256(sharedBytes), sha256(File(origPath!!).readBytes()))
    }

    @Test
    fun duplicateRecords_andRepeatedExportImport_areIdempotent() {
        val stable = FakeAppStorage(tempFolder.newFolder("idem_src"), "com.romit.doubtbubble")
        val dev = FakeAppStorage(tempFolder.newFolder("idem_dst"), "com.romit.doubtbubble.dev")

        val imgBytes = fakeJpeg(5)
        val img = stable.writeImage("q5.jpg", imgBytes)
        stable.doubts.add(baseDoubt(id = "q5", imagePath = img.absolutePath, shortCode = "DB-01"))

        val (zip1, _) = stable.exportZipBytes()
        val first = dev.importBytes(zip1)
        assertEquals(1, first.result.importedDoubts)
        assertEquals(1, first.result.restoredImagesCount)
        assertEquals(0, first.result.skippedDuplicates)

        // Re-import the exact same archive into Dev.
        val second = dev.importBytes(zip1)
        assertEquals(0, second.result.importedDoubts)
        assertEquals(0, second.result.restoredImagesCount)
        assertEquals(1, second.result.skippedDuplicates)
        assertTrue(second.result.isFullySuccessful)

        // Export from Dev and import back into Dev again.
        val (zip2, _) = dev.exportZipBytes()
        val third = dev.importBytes(zip2)
        assertEquals(0, third.result.importedDoubts)
        assertEquals(1, third.result.skippedDuplicates)
        assertEquals(1, dev.capturesDir.listFiles().orEmpty().size)
    }

    @Test
    fun missingCorruptAndUnsupportedMedia_areAccuratelyReportedAndNeverDangle() {
        val dev = FakeAppStorage(tempFolder.newFolder("bad_media_dst"), "com.romit.doubtbubble.dev")
        val goodImg = fakeJpeg(10)
        val corruptImg = "not-a-real-jpeg".toByteArray(StandardCharsets.UTF_8)
        val corruptPdf = "fake-pdf-body".toByteArray(StandardCharsets.UTF_8)
        val corruptJson = "{broken".toByteArray(StandardCharsets.UTF_8)
        val goodSha = sha256(goodImg)
        val wrongSha = "0".repeat(64)

        val manifest = JSONObject().apply {
            put("backupVersion", 3)
            put("format", BackupArchiveManager.BACKUP_FORMAT_ID)
            put(
                "doubts",
                JSONArray().apply {
                    put(DoubtJsonCodec.toJsonObject(baseDoubt("ok", imagePath = "media/good.jpg")))
                    put(DoubtJsonCodec.toJsonObject(baseDoubt("missing", imagePath = "media/nope.jpg")))
                    put(DoubtJsonCodec.toJsonObject(baseDoubt("corrupt_img", imagePath = "media/bad.jpg")))
                    put(DoubtJsonCodec.toJsonObject(baseDoubt("bad_hash", imagePath = "media/hash.jpg")))
                    put(DoubtJsonCodec.toJsonObject(baseDoubt("bad_att", attachmentPaths = listOf("media/bad.pdf", "media/bad.json"))))
                    put(DoubtJsonCodec.toJsonObject(baseDoubt("unsupported", attachmentPaths = listOf("media/script.sh"))))
                }
            )
            put(
                "media",
                JSONArray().apply {
                    put(JSONObject().put("mediaId", "m1").put("entryPath", "media/good.jpg").put("originalFileName", "good.jpg").put("kind", "image").put("sha256", goodSha))
                    put(JSONObject().put("mediaId", "m2").put("entryPath", "media/bad.jpg").put("originalFileName", "bad.jpg").put("kind", "image"))
                    put(JSONObject().put("mediaId", "m3").put("entryPath", "media/hash.jpg").put("originalFileName", "hash.jpg").put("kind", "image").put("sha256", wrongSha))
                    put(JSONObject().put("mediaId", "m4").put("entryPath", "media/bad.pdf").put("originalFileName", "bad.pdf").put("kind", "attachment"))
                    put(JSONObject().put("mediaId", "m5").put("entryPath", "media/bad.json").put("originalFileName", "bad.json").put("kind", "attachment"))
                }
            )
        }

        val zipBytes = buildZip(
            listOf(
                BackupArchiveManager.MANIFEST_ENTRY_NAME to manifest.toString().toByteArray(StandardCharsets.UTF_8),
                "media/good.jpg" to goodImg,
                "media/bad.jpg" to corruptImg,
                "media/hash.jpg" to goodImg,
                "media/bad.pdf" to corruptPdf,
                "media/bad.json" to corruptJson,
                "media/script.sh" to "#!/bin/sh\necho hi".toByteArray(StandardCharsets.UTF_8)
            )
        )

        val res = dev.importBytes(zipBytes).result
        assertFalse(res.isFullySuccessful)
        assertTrue(res.hasMediaIssues)
        assertEquals(6, res.importedDoubts)
        assertEquals(1, res.restoredImagesCount)
        assertEquals(0, res.restoredAttachmentsCount)
        assertEquals(1, res.missingMediaCount)
        assertEquals(1, res.missingImagesCount)
        assertEquals(4, res.corruptMediaCount)
        assertEquals(1, res.unsupportedEntriesCount)

        // Only the valid image is attached; failed/missing/corrupt/unsupported records do not dangle.
        assertNotNull(dev.doubts.first { it.id == "ok" }.imagePath)
        assertNull(dev.doubts.first { it.id == "missing" }.imagePath)
        assertNull(dev.doubts.first { it.id == "corrupt_img" }.imagePath)
        assertNull(dev.doubts.first { it.id == "bad_hash" }.imagePath)
        assertTrue(dev.doubts.first { it.id == "bad_att" }.attachmentPaths.isEmpty())
        assertTrue(dev.doubts.first { it.id == "unsupported" }.attachmentPaths.isEmpty())
        assertFalse(File(dev.attachmentsDir, "script.sh").exists())
    }

    @Test
    fun interruptedImport_rollsBackJsonAndNewlyCreatedMediaWithoutDeletingExistingData() {
        val stable = FakeAppStorage(tempFolder.newFolder("rb_src"), "com.romit.doubtbubble")
        val dev = FakeAppStorage(tempFolder.newFolder("rb_dst"), "com.romit.doubtbubble.dev")

        val origImg = dev.writeImage("orig.jpg", fakeJpeg(1))
        dev.doubts.add(baseDoubt("orig_id", imagePath = origImg.absolutePath, shortCode = "DB-01"))
        dev.subjects.add(VaultSubject("orig_sub", "Physics", "#63D69A", 0, 1L))
        dev.writeLiveJson()
        val origDoubtsJson = dev.doubtsFile.readText()
        val origVaultJson = dev.vaultFile.readText()

        val incomingImg = stable.writeImage("incoming.jpg", fakeJpeg(2))
        val incomingTxt = stable.writeAttachment("incoming.txt", "hello".toByteArray(StandardCharsets.UTF_8))
        stable.subjects.add(VaultSubject("new_sub", "Chemistry", "#F59E42", 0, 2L))
        stable.doubts.add(
            baseDoubt(
                id = "incoming_id",
                imagePath = incomingImg.absolutePath,
                attachmentPaths = listOf(incomingTxt.absolutePath),
                vaultSubjectId = "new_sub",
                isVaulted = true
            )
        )
        val (zipBytes, _) = stable.exportZipBytes()

        var threw = false
        try {
            dev.importBytes(zipBytes) {
                throw IOException("Simulated crash mid-commit")
            }
        } catch (_: IOException) {
            threw = true
        }

        assertTrue(threw)
        assertEquals(origDoubtsJson, dev.doubtsFile.readText())
        assertEquals(origVaultJson, dev.vaultFile.readText())
        assertTrue(origImg.exists())
        assertFalse(File(dev.capturesDir, "incoming.jpg").exists())
        assertFalse(File(dev.attachmentsDir, "incoming.txt").exists())
        assertTrue(dev.filesDir.listFiles { f -> f.name.startsWith(".backup_staging_") }.orEmpty().isEmpty())
    }

    @Test
    fun pathTraversalEntry_isRejectedSafely() {
        val dev = FakeAppStorage(tempFolder.newFolder("zipslip_dst"), "com.romit.doubtbubble.dev")
        val evilZip = buildZip(
            listOf(
                BackupArchiveManager.MANIFEST_ENTRY_NAME to """{"backupVersion":3,"doubts":[]}""".toByteArray(StandardCharsets.UTF_8),
                "../evil.jpg" to fakeJpeg(3)
            )
        )

        var threwSecurity = false
        try {
            dev.importBytes(evilZip)
        } catch (_: SecurityException) {
            threwSecurity = true
        }

        assertTrue(threwSecurity)
        assertFalse(File(dev.filesDir, "evil.jpg").exists())
        assertFalse(File(dev.filesDir.parentFile, "evil.jpg").exists())
        assertTrue(dev.filesDir.listFiles { f -> f.name.startsWith(".backup_staging_") }.orEmpty().isEmpty())
    }

    @Test
    fun legacyJsonBackups_v1AndV2_importMetadataAndAccuratelyReportMissingCrossPackageImages() {
        val dev = FakeAppStorage(tempFolder.newFolder("legacy_dst"), "com.romit.doubtbubble.dev")
        val legacyV2Json = """
            {
              "backupVersion": 2,
              "exportedAtMillis": 1766700000000,
              "doubts": [
                {
                  "id": "leg_img",
                  "title": "Q1",
                  "content": "Check derivative",
                  "dateIso": "2026-12-20",
                  "createdAtMillis": 1000,
                  "category": "DOUBT",
                  "imagePath": "/data/user/0/com.romit.doubtbubble/files/doubt_captures/q1.jpg"
                }
              ],
              "vault": {"subjects": [], "chapters": []}
            }
        """.trimIndent()

        val v2Res = dev.importBytes(legacyV2Json.toByteArray(StandardCharsets.UTF_8)).result
        assertTrue(v2Res.isLegacyJsonBackup)
        assertFalse(v2Res.isFullySuccessful)
        assertEquals(1, v2Res.importedDoubts)
        assertEquals(1, v2Res.missingImagesCount)
        assertEquals(1, v2Res.missingMediaCount)
        assertNull(dev.doubts.first { it.id == "leg_img" }.imagePath)

        val legacyV1Array = """
            [{"id":"leg_v1","title":"Old Note","content":"Plain text note","dateIso":"2026-12-19","createdAtMillis":500}]
        """.trimIndent()
        val v1Res = dev.importBytes(legacyV1Array.toByteArray(StandardCharsets.UTF_8)).result
        assertTrue(v1Res.isLegacyJsonBackup)
        assertTrue(v1Res.isFullySuccessful)
        assertEquals(1, v1Res.importedDoubts)
        assertEquals(0, v1Res.missingMediaCount)
    }

    @Test
    fun readOnlyMode_blocksImportWithoutTouchingDisk() {
        val stable = FakeAppStorage(tempFolder.newFolder("ro_src"), "com.romit.doubtbubble")
        val dev = FakeAppStorage(tempFolder.newFolder("ro_dst"), "com.romit.doubtbubble.dev")
        dev.doubtsReadOnly = true
        dev.doubtsFile.writeText("{corrupt")

        val img = stable.writeImage("q1.jpg", fakeJpeg(4))
        stable.doubts.add(baseDoubt("q1", imagePath = img.absolutePath))
        val (zipBytes, _) = stable.exportZipBytes()

        var threw = false
        try {
            dev.importBytes(zipBytes)
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue(threw)
        assertEquals("{corrupt", dev.doubtsFile.readText())
        assertTrue(dev.capturesDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun exportArchive_reportsMissingSourceMediaWithoutEmittingBrokenPath() {
        val stable = FakeAppStorage(tempFolder.newFolder("exp_miss"), "com.romit.doubtbubble")
        val nonexistent = File(stable.capturesDir, "gone.jpg")
        stable.doubts.add(baseDoubt("miss", imagePath = nonexistent.absolutePath))

        val (zipBytes, exportRes) = stable.exportZipBytes()
        assertTrue(exportRes.hasMediaIssues)
        assertEquals(1, exportRes.missingMediaCount)
        assertEquals(0, exportRes.packagedImagesCount)

        // Ensure ZIP is readable and contains backup.json with no dangling path.
        val entries = readZipEntries(zipBytes)
        val manifest = JSONObject(String(entries.getValue(BackupArchiveManager.MANIFEST_ENTRY_NAME), StandardCharsets.UTF_8))
        val itemObj = manifest.getJSONArray("doubts").getJSONObject(0)
        assertFalse(itemObj.has("imagePath"))
        assertEquals("gone.jpg", itemObj.getString("missingImageFileName"))

        // Importing that ZIP accurately flags the missing image instead of silently succeeding.
        val dev = FakeAppStorage(tempFolder.newFolder("exp_miss_dst"), "com.romit.doubtbubble.dev")
        val importRes = dev.importBytes(zipBytes).result
        assertFalse(importRes.isFullySuccessful)
        assertEquals(1, importRes.missingImagesCount)
        assertEquals(1, importRes.missingMediaCount)
        assertNull(dev.doubts.first().imagePath)
    }

    @Test
    fun zipFileEntries_neverContainBackslashesOrTraversal() {
        val stable = FakeAppStorage(tempFolder.newFolder("zip_clean_src"), "com.romit.doubtbubble")
        val img = stable.writeImage("check.jpg", fakeJpeg(8))
        stable.doubts.add(baseDoubt("c1", imagePath = img.absolutePath))
        val (zipBytes, _) = stable.exportZipBytes()
        val tmpZip = File(tempFolder.root, "out.zip").apply { writeBytes(zipBytes) }
        ZipFile(tmpZip).use { zf ->
            val names = zf.entries().toList().map { it.name }
            assertTrue(names.contains(BackupArchiveManager.MANIFEST_ENTRY_NAME))
            for (n in names) {
                assertFalse(n.contains(".."))
                assertFalse(n.startsWith("/"))
                assertFalse(n.contains("\\"))
            }
        }
    }
}
