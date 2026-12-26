package com.romit.doubtbubble.data

import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.model.VaultChapter
import com.romit.doubtbubble.model.VaultSubject
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin portable backup archive exporter/importer (zero Android framework dependencies).
 *
 * Format v3 (`.zip`):
 * - `backup.json`: versioned manifest with `doubts`, `vault`, `sourcePackage`, and `media[]`.
 *   Contains NO absolute package-private storage paths.
 * - `media/<safeName>`: actual binary payloads for images and supported text/document attachments.
 *
 * Also supports importing legacy JSON v1 arrays and JSON v2 objects, accurately reporting
 * inaccessible or missing media files instead of silently dropping them or leaving dangling paths.
 */
object BackupArchiveManager {

    const val BACKUP_FORMAT_ID = "doubtbubble-archive"
    const val ARCHIVE_VERSION = 3
    const val MANIFEST_ENTRY_NAME = "backup.json"
    const val LEGACY_MANIFEST_ENTRY_NAME = "doubts.json"
    const val MEDIA_ENTRY_PREFIX = "media/"
    const val ATTACHMENTS_DIR_NAME = "doubt_attachments"

    const val MAX_JSON_BYTES: Long = 10L * 1024L * 1024L
    const val MAX_SINGLE_MEDIA_BYTES: Long = 50L * 1024L * 1024L
    const val MAX_COMPRESSED_ARCHIVE_BYTES: Long = 256L * 1024L * 1024L
    const val MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 512L * 1024L * 1024L
    const val MAX_ARCHIVE_ENTRIES: Int = 10_000

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    private val ATTACHMENT_EXTENSIONS = setOf("txt", "md", "csv", "json", "pdf")

    private val SAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]")
    private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:")

    data class BackupExportResult(
        val exportedDoubts: Int,
        val exportedSubjects: Int,
        val exportedChapters: Int,
        val packagedImagesCount: Int,
        val packagedAttachmentsCount: Int,
        val missingMediaCount: Int = 0,
        val failedMediaCount: Int = 0,
        val unsupportedMediaCount: Int = 0,
        val warnings: List<String> = emptyList()
    ) {
        val hasMediaIssues: Boolean
            get() = missingMediaCount > 0 || failedMediaCount > 0 || unsupportedMediaCount > 0
    }

    data class BackupImportResult(
        val importedDoubts: Int,
        val importedSubjects: Int,
        val importedChapters: Int,
        val skippedDuplicates: Int,
        val restoredImagesCount: Int = 0,
        val restoredAttachmentsCount: Int = 0,
        val missingImagesCount: Int = 0,
        val missingMediaCount: Int = 0,
        val failedMediaCount: Int = 0,
        val corruptMediaCount: Int = 0,
        val unsupportedEntriesCount: Int = 0,
        val warnings: List<String> = emptyList(),
        val isLegacyJsonBackup: Boolean = false
    ) {
        val hasMediaIssues: Boolean
            get() = missingMediaCount > 0 ||
                failedMediaCount > 0 ||
                corruptMediaCount > 0 ||
                unsupportedEntriesCount > 0

        val isFullySuccessful: Boolean
            get() = !hasMediaIssues
    }

    internal data class ExportSource(
        val doubts: List<DoubtItem>,
        val subjects: List<VaultSubject>,
        val chapters: List<VaultChapter>,
        val vaultJson: JSONObject,
        val sourcePackage: String,
        val capturesDir: File,
        val attachmentsDir: File
    )

    internal data class ImportContext(
        val baseDir: File,
        val capturesDir: File,
        val attachmentsDir: File,
        val vaultFile: File,
        val doubtsFile: File,
        val existingDoubts: List<DoubtItem>,
        val existingSubjects: List<VaultSubject>,
        val existingChapters: List<VaultChapter>,
        val initialShortCodeCounter: Int,
        val isDoubtsReadOnly: Boolean,
        val isVaultReadOnly: Boolean,
        val doubtsReadOnlyReason: String? = null,
        val vaultReadOnlyReason: String? = null,
        val beforeSecondSwapHook: (() -> Unit)? = null
    )

    internal data class ImportCommitPlan(
        val result: BackupImportResult,
        val nextDoubts: List<DoubtItem>,
        val addedDoubts: List<DoubtItem>,
        val nextSubjects: List<VaultSubject>,
        val nextChapters: List<VaultChapter>,
        val vaultChanged: Boolean,
        val nextShortCodeCounter: Int
    )

    private enum class MediaKind(val wireName: String) {
        IMAGE("image"),
        ATTACHMENT("attachment")
    }

    private data class PackagedMedia(
        val mediaId: String,
        val entryPath: String,
        val sourceFile: File,
        val originalFileName: String,
        val kind: MediaKind,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256: String,
        val sourceRelativePath: String
    )

    private data class ManifestMediaEntry(
        val mediaId: String,
        val entryPath: String,
        val originalFileName: String,
        val kind: MediaKind?,
        val mimeType: String,
        val expectedSha256: String?
    )

    private data class StagedArchiveEntry(
        val normalizedEntryPath: String,
        val file: File,
        val kind: MediaKind,
        val sizeBytes: Long,
        val sha256: String
    )

    private data class MediaInspection(
        val sizeBytes: Long,
        val sha256: String,
        val valid: Boolean,
        val error: String? = null
    )

    fun isZipMagicBytes(header: ByteArray, length: Int): Boolean {
        if (length < 4) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        return b0 == 0x50 && b1 == 0x4B &&
            ((b2 == 0x03 && b3 == 0x04) ||
                (b2 == 0x05 && b3 == 0x06) ||
                (b2 == 0x07 && b3 == 0x08))
    }

    @Throws(IOException::class)
    internal fun exportArchiveToStream(
        source: ExportSource,
        outputStream: OutputStream
    ): BackupExportResult {
        val capturesPrefix = canonicalDirPrefix(source.capturesDir)
        val attachmentsPrefix = canonicalDirPrefix(source.attachmentsDir)

        val packagedByCanonical = linkedMapOf<String, PackagedMedia>()
        val packagedBySha = linkedMapOf<String, PackagedMedia>()
        val usedEntryPaths = mutableSetOf<String>()
        var nextMediaNum = 1

        var packagedImages = 0
        var packagedAttachments = 0
        var missingMedia = 0
        var failedMedia = 0
        var unsupportedMedia = 0
        val warnings = mutableListOf<String>()

        fun packageSourceFile(rawPath: String, ownerLabel: String): PackagedMedia? {
            val file = File(rawPath)
            if (!file.exists() || !file.isFile) {
                missingMedia++
                warnings.add("Missing media for \"$ownerLabel\": ${file.name}")
                return null
            }
            val canonical = runCatching { file.canonicalPath }.getOrNull()
            if (canonical == null) {
                failedMedia++
                warnings.add("Could not resolve media path for \"$ownerLabel\": ${file.name}")
                return null
            }
            if (!canonical.startsWith(capturesPrefix) && !canonical.startsWith(attachmentsPrefix)) {
                failedMedia++
                warnings.add("Skipped media outside app storage for \"$ownerLabel\": ${file.name}")
                return null
            }
            packagedByCanonical[canonical]?.let { return it }

            val ext = extensionOf(file.name)
            val kind = classifyExtension(ext)
            if (kind == null) {
                unsupportedMedia++
                warnings.add("Unsupported media format for \"$ownerLabel\": ${file.name}")
                return null
            }
            val inspection = try {
                inspectFile(file, kind, ext)
            } catch (e: Exception) {
                failedMedia++
                warnings.add("Could not read media for \"$ownerLabel\" (${file.name}): ${e.message ?: e.javaClass.simpleName}")
                return null
            }
            if (!inspection.valid) {
                failedMedia++
                warnings.add("Invalid media for \"$ownerLabel\" (${file.name}): ${inspection.error ?: "corrupt"}")
                return null
            }

            // Deduplicate identical byte payloads (e.g. repeated exports or shared files).
            val shaKey = "${kind.wireName}:${inspection.sha256}"
            packagedBySha[shaKey]?.let { existing ->
                packagedByCanonical[canonical] = existing
                return existing
            }

            val entryName = allocateUniqueArchiveEntryPath(
                originalFileName = file.name,
                ext = ext,
                sha256 = inspection.sha256,
                usedEntryPaths = usedEntryPaths
            )
            val relativeSource = when {
                canonical.startsWith(capturesPrefix) ->
                    "${DoubtRepository.CAPTURES_DIR_NAME}/${file.name}"
                canonical.startsWith(attachmentsPrefix) ->
                    "$ATTACHMENTS_DIR_NAME/${file.name}"
                else -> file.name
            }
            val packaged = PackagedMedia(
                mediaId = "m_${nextMediaNum.toString().padStart(4, '0')}",
                entryPath = entryName,
                sourceFile = file,
                originalFileName = file.name,
                kind = kind,
                mimeType = mimeTypeFor(ext),
                sizeBytes = inspection.sizeBytes,
                sha256 = inspection.sha256,
                sourceRelativePath = relativeSource
            )
            nextMediaNum++
            packagedByCanonical[canonical] = packaged
            packagedBySha[shaKey] = packaged
            if (kind == MediaKind.IMAGE) packagedImages++ else packagedAttachments++
            return packaged
        }

        val exportDoubtsArr = JSONArray()
        for (item in source.doubts) {
            val ownerLabel = item.shortCode.ifBlank { item.title }
            var mappedImagePath: String? = null
            var imageMedia: PackagedMedia? = null
            val rawImage = item.imagePath?.takeIf { it.isNotBlank() }
            if (rawImage != null) {
                val packaged = packageSourceFile(rawImage, ownerLabel)
                if (packaged != null) {
                    mappedImagePath = packaged.entryPath
                    imageMedia = packaged
                }
            }

            val mappedAttachments = mutableListOf<String>()
            val attachmentMediaIds = mutableListOf<String>()
            for (attPath in item.attachmentPaths) {
                val clean = attPath.trim()
                if (clean.isEmpty()) continue
                val packaged = packageSourceFile(clean, ownerLabel)
                if (packaged != null) {
                    if (packaged.entryPath !in mappedAttachments) {
                        mappedAttachments.add(packaged.entryPath)
                        attachmentMediaIds.add(packaged.mediaId)
                    }
                }
            }

            val obj = DoubtJsonCodec.toJsonObject(
                item = item,
                imagePathOverride = mappedImagePath,
                attachmentPathsOverride = mappedAttachments
            )
            if (imageMedia != null) {
                obj.put("mediaId", imageMedia.mediaId)
                obj.put("imageFileName", imageMedia.originalFileName)
            } else if (rawImage != null) {
                obj.put("missingImageFileName", File(rawImage).name)
            }
            if (attachmentMediaIds.isNotEmpty()) {
                obj.put("attachmentMediaIds", JSONArray(attachmentMediaIds))
            }
            exportDoubtsArr.put(obj)
        }

        val mediaArr = JSONArray()
        for (entry in packagedBySha.values) {
            mediaArr.put(
                JSONObject().apply {
                    put("mediaId", entry.mediaId)
                    put("entryPath", entry.entryPath)
                    put("originalFileName", entry.originalFileName)
                    put("kind", entry.kind.wireName)
                    put("mimeType", entry.mimeType)
                    put("sizeBytes", entry.sizeBytes)
                    put("sha256", entry.sha256)
                    put("sourceRelativePath", entry.sourceRelativePath)
                }
            )
        }

        val rootJson = JSONObject().apply {
            put("backupVersion", ARCHIVE_VERSION)
            put("format", BACKUP_FORMAT_ID)
            put("exportedAtMillis", System.currentTimeMillis())
            put("sourcePackage", source.sourcePackage)
            put("doubts", exportDoubtsArr)
            put("vault", source.vaultJson)
            put("media", mediaArr)
        }
        val manifestBytes = rootJson.toString(2).toByteArray(StandardCharsets.UTF_8)

        ZipOutputStream(outputStream.buffered()).use { zos ->
            zos.putNextEntry(ZipEntry(MANIFEST_ENTRY_NAME))
            zos.write(manifestBytes)
            zos.closeEntry()

            val buffer = ByteArray(16 * 1024)
            for (entry in packagedBySha.values) {
                zos.putNextEntry(ZipEntry(entry.entryPath))
                FileInputStream(entry.sourceFile).use { fis ->
                    while (true) {
                        val read = fis.read(buffer)
                        if (read < 0) break
                        zos.write(buffer, 0, read)
                    }
                }
                zos.closeEntry()
            }
            zos.finish()
            zos.flush()
        }

        return BackupExportResult(
            exportedDoubts = source.doubts.size,
            exportedSubjects = source.subjects.size,
            exportedChapters = source.chapters.size,
            packagedImagesCount = packagedImages,
            packagedAttachmentsCount = packagedAttachments,
            missingMediaCount = missingMedia,
            failedMediaCount = failedMedia,
            unsupportedMediaCount = unsupportedMedia,
            warnings = warnings
        )
    }

    @Throws(IOException::class, IllegalArgumentException::class, IllegalStateException::class, SecurityException::class)
    internal fun importFromStream(
        inputStream: InputStream,
        context: ImportContext,
        maxCompressedBytes: Long = MAX_COMPRESSED_ARCHIVE_BYTES
    ): ImportCommitPlan {
        val buffered = BufferedInputStream(inputStream, 16 * 1024)
        buffered.mark(8)
        val header = ByteArray(8)
        val headerLen = buffered.read(header)
        if (headerLen <= 0) {
            throw IllegalArgumentException("Backup file is empty")
        }
        buffered.reset()

        return if (isZipMagicBytes(header, headerLen)) {
            importZipStream(buffered, context, maxCompressedBytes)
        } else {
            val rawJson = readUtf8Bounded(buffered, MAX_JSON_BYTES, "Backup file is too large (max 10 MB)")
            importLegacyJson(rawJson, context)
        }
    }

    internal fun importLegacyJson(rawJson: String, context: ImportContext): ImportCommitPlan {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("Backup file is empty")

        val doubtsArr: JSONArray
        val vaultObj: JSONObject?
        if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            doubtsArr = root.optJSONArray("doubts")
                ?: throw IllegalArgumentException("Missing \"doubts\" array in backup JSON")
            vaultObj = if (root.has("vault") && !root.isNull("vault")) {
                root.optJSONObject("vault")
                    ?: throw IllegalArgumentException("Invalid \"vault\" section in backup JSON")
            } else {
                null
            }
        } else if (trimmed.startsWith("[")) {
            doubtsArr = JSONArray(trimmed)
            vaultObj = null
        } else {
            throw IllegalArgumentException("Unsupported JSON format")
        }

        validateVaultJson(vaultObj)
        ensureWritable(context)

        val capturesPrefix = canonicalDirPrefix(context.capturesDir)
        val attachmentsPrefix = canonicalDirPrefix(context.attachmentsDir)

        val existingIds = context.existingDoubts.map { it.id }.toMutableSet()
        val parsedNewItems = mutableListOf<DoubtItem>()
        var skippedDuplicates = 0
        var missingImages = 0
        var missingMedia = 0
        var unsupportedEntries = 0
        val warnings = mutableListOf<String>()

        for (i in 0 until doubtsArr.length()) {
            val obj = doubtsArr.optJSONObject(i)
                ?: throw IllegalArgumentException("Invalid doubt entry at index $i")
            val itemId = DoubtJsonCodec.optNonBlankString(obj, "id")
            if (itemId != null && !existingIds.add(itemId)) {
                skippedDuplicates++
                continue
            }

            val rawImage = DoubtJsonCodec.optNonBlankString(obj, "imagePath")
            val resolvedImage = if (rawImage != null) {
                val candidate = File(rawImage)
                val canonical = runCatching { candidate.canonicalPath }.getOrNull()
                if (canonical != null &&
                    candidate.exists() &&
                    candidate.isFile &&
                    (canonical.startsWith(capturesPrefix) || canonical.startsWith(attachmentsPrefix))
                ) {
                    rawImage
                } else {
                    missingMedia++
                    val kind = classifyExtension(extensionOf(rawImage))
                    if (kind == null) {
                        unsupportedEntries++
                    } else if (kind == MediaKind.IMAGE) {
                        missingImages++
                    }
                    null
                }
            } else {
                null
            }

            val rawAttachments = DoubtJsonCodec.readAttachmentPathList(obj)
            val resolvedAttachments = mutableListOf<String>()
            for (att in rawAttachments) {
                val candidate = File(att)
                val canonical = runCatching { candidate.canonicalPath }.getOrNull()
                if (canonical != null &&
                    candidate.exists() &&
                    candidate.isFile &&
                    (canonical.startsWith(capturesPrefix) || canonical.startsWith(attachmentsPrefix))
                ) {
                    resolvedAttachments.add(att)
                } else {
                    missingMedia++
                    if (classifyExtension(extensionOf(att)) == null) {
                        unsupportedEntries++
                    }
                }
            }

            parsedNewItems.add(
                DoubtJsonCodec.parseItem(
                    obj = obj,
                    imagePathOverride = resolvedImage,
                    useImageOverride = true,
                    attachmentPathsOverride = resolvedAttachments
                )
            )
        }

        if (missingMedia > 0) {
            warnings.add(
                "Legacy JSON-only backup references $missingMedia media file(s) not included in this file. " +
                    "Re-export a .zip backup archive from the source app to restore images and attachments."
            )
        }

        return commitImportPlan(
            context = context,
            vaultObj = vaultObj,
            newItems = parsedNewItems,
            skippedDuplicates = skippedDuplicates,
            restoredImages = 0,
            restoredAttachments = 0,
            missingImages = missingImages,
            missingMedia = missingMedia,
            failedMedia = 0,
            corruptMedia = 0,
            unsupportedEntries = unsupportedEntries,
            warnings = warnings,
            isLegacyJsonBackup = true,
            createdFiles = emptyList()
        )
    }

    private fun importZipStream(
        inputStream: InputStream,
        context: ImportContext,
        maxCompressedBytes: Long
    ): ImportCommitPlan {
        ensureWritable(context)
        if (!context.baseDir.exists() && !context.baseDir.mkdirs()) {
            throw IOException("Could not create storage directory: ${context.baseDir.absolutePath}")
        }
        val stagingDir = File(context.baseDir, ".backup_staging_${UUID.randomUUID().toString().take(12)}")
        if (!stagingDir.mkdirs()) {
            throw IOException("Could not create backup staging directory")
        }
        val createdFiles = mutableListOf<File>()

        try {
            val stagingPrefix = canonicalDirPrefix(stagingDir)
            val seenEntryPaths = mutableSetOf<String>()
            var entryCount = 0
            var totalUncompressed = 0L

            var manifestJson: String? = null
            var legacyManifestJson: String? = null
            val stagedEntries = linkedMapOf<String, StagedArchiveEntry>()
            val corruptEntryPaths = linkedSetOf<String>()
            val unsupportedEntryPaths = linkedSetOf<String>()
            val warnings = mutableListOf<String>()

            // Count compressed input bytes safely while streaming ZipInputStream.
            val countingInput = BoundedInputStream(inputStream, maxCompressedBytes) {
                "Backup archive exceeds maximum allowed size (${maxCompressedBytes / (1024 * 1024)} MB)"
            }

            ZipInputStream(countingInput).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val zipEntry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ARCHIVE_ENTRIES) {
                        throw SecurityException("Backup archive contains too many entries (max $MAX_ARCHIVE_ENTRIES)")
                    }
                    val normalizedName = validateAndNormalizeZipEntryName(zipEntry.name)
                    if (!seenEntryPaths.add(normalizedName)) {
                        throw IllegalArgumentException("Duplicate archive entry rejected: $normalizedName")
                    }
                    if (zipEntry.isDirectory) {
                        zis.closeEntry()
                        continue
                    }

                    if (normalizedName == MANIFEST_ENTRY_NAME) {
                        val content = readZipEntryBytesBounded(
                            zis,
                            MAX_JSON_BYTES,
                            totalUncompressed,
                            MAX_TOTAL_UNCOMPRESSED_BYTES,
                            "backup.json exceeds maximum size (10 MB)"
                        )
                        totalUncompressed += content.size.toLong()
                        manifestJson = String(content, StandardCharsets.UTF_8)
                        zis.closeEntry()
                        continue
                    }
                    if (normalizedName == LEGACY_MANIFEST_ENTRY_NAME) {
                        val content = readZipEntryBytesBounded(
                            zis,
                            MAX_JSON_BYTES,
                            totalUncompressed,
                            MAX_TOTAL_UNCOMPRESSED_BYTES,
                            "doubts.json exceeds maximum size (10 MB)"
                        )
                        totalUncompressed += content.size.toLong()
                        legacyManifestJson = String(content, StandardCharsets.UTF_8)
                        zis.closeEntry()
                        continue
                    }

                    val ext = extensionOf(normalizedName)
                    val kind = classifyExtension(ext)
                    if (kind == null) {
                        unsupportedEntryPaths.add(normalizedName)
                        warnings.add("Skipped unsupported archive entry: $normalizedName")
                        zis.closeEntry()
                        continue
                    }

                    val targetFile = File(stagingDir, normalizedName)
                    val canonicalTarget = targetFile.canonicalPath
                    if (!canonicalTarget.startsWith(stagingPrefix)) {
                        throw SecurityException("Unsafe archive path rejected: ${zipEntry.name}")
                    }
                    val parent = targetFile.parentFile
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw IOException("Could not create staging directory for $normalizedName")
                    }

                    var entryBytes = 0L
                    val digest = MessageDigest.getInstance("SHA-256")
                    FileOutputStream(targetFile).use { fos ->
                        while (true) {
                            val read = zis.read(buf)
                            if (read < 0) break
                            entryBytes += read.toLong()
                            totalUncompressed += read.toLong()
                            if (entryBytes > MAX_SINGLE_MEDIA_BYTES) {
                                throw IllegalArgumentException(
                                    "Archive entry exceeds size limit (${MAX_SINGLE_MEDIA_BYTES / (1024 * 1024)} MB): $normalizedName"
                                )
                            }
                            if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                throw SecurityException(
                                    "Extracted archive exceeds maximum allowed size (${MAX_TOTAL_UNCOMPRESSED_BYTES / (1024 * 1024)} MB)"
                                )
                            }
                            digest.update(buf, 0, read)
                            fos.write(buf, 0, read)
                        }
                        fos.flush()
                    }
                    val actualSha = digest.digest().toHex()
                    val inspection = validateContent(targetFile, kind, ext, entryBytes, actualSha)
                    if (!inspection.valid) {
                        corruptEntryPaths.add(normalizedName)
                        warnings.add("Corrupt media entry skipped ($normalizedName): ${inspection.error ?: "invalid"}")
                        runCatching { targetFile.delete() }
                    } else {
                        stagedEntries[normalizedName] = StagedArchiveEntry(
                            normalizedEntryPath = normalizedName,
                            file = targetFile,
                            kind = kind,
                            sizeBytes = entryBytes,
                            sha256 = actualSha
                        )
                    }
                    zis.closeEntry()
                }
            }

            val rawManifest = manifestJson ?: legacyManifestJson
                ?: throw IllegalArgumentException("Backup archive is missing backup.json")

            val trimmed = rawManifest.trim()
            val doubtsArr: JSONArray
            val vaultObj: JSONObject?
            val mediaManifestById = linkedMapOf<String, ManifestMediaEntry>()
            val mediaManifestByPath = linkedMapOf<String, ManifestMediaEntry>()

            if (trimmed.startsWith("{")) {
                val root = JSONObject(trimmed)
                doubtsArr = root.optJSONArray("doubts")
                    ?: throw IllegalArgumentException("Missing \"doubts\" array in backup.json")
                vaultObj = if (root.has("vault") && !root.isNull("vault")) {
                    root.optJSONObject("vault")
                        ?: throw IllegalArgumentException("Invalid \"vault\" section in backup.json")
                } else {
                    null
                }
                val mediaArr = root.optJSONArray("media")
                if (mediaArr != null) {
                    for (i in 0 until mediaArr.length()) {
                        val mObj = mediaArr.optJSONObject(i) ?: continue
                        val rawEntry = DoubtJsonCodec.optNonBlankString(mObj, "entryPath") ?: continue
                        val normalizedEntry = validateAndNormalizeZipEntryName(rawEntry)
                        val mediaId = DoubtJsonCodec.optNonBlankString(mObj, "mediaId") ?: normalizedEntry
                        val origName = DoubtJsonCodec.optNonBlankString(mObj, "originalFileName")
                            ?: File(normalizedEntry).name
                        val declaredKind = when (DoubtJsonCodec.optNonBlankString(mObj, "kind")?.lowercase(Locale.ROOT)) {
                            "image" -> MediaKind.IMAGE
                            "attachment" -> MediaKind.ATTACHMENT
                            else -> classifyExtension(extensionOf(normalizedEntry))
                        }
                        val expectedSha = DoubtJsonCodec.optNonBlankString(mObj, "sha256")?.lowercase(Locale.ROOT)
                        val mime = DoubtJsonCodec.optNonBlankString(mObj, "mimeType")
                            ?: mimeTypeFor(extensionOf(normalizedEntry))
                        val mEntry = ManifestMediaEntry(
                            mediaId = mediaId,
                            entryPath = normalizedEntry,
                            originalFileName = origName,
                            kind = declaredKind,
                            mimeType = mime,
                            expectedSha256 = expectedSha
                        )
                        mediaManifestById[mediaId] = mEntry
                        mediaManifestByPath[normalizedEntry] = mEntry
                    }
                }
            } else if (trimmed.startsWith("[")) {
                doubtsArr = JSONArray(trimmed)
                vaultObj = null
            } else {
                throw IllegalArgumentException("Unsupported backup manifest format")
            }

            validateVaultJson(vaultObj)

            // Verify SHA-256 checksums for any staged entry declared in the manifest.
            for ((entryPath, manifestEntry) in mediaManifestByPath) {
                val staged = stagedEntries[entryPath] ?: continue
                val expectedSha = manifestEntry.expectedSha256
                if (expectedSha != null && expectedSha.isNotEmpty() && !staged.sha256.equals(expectedSha, ignoreCase = true)) {
                    stagedEntries.remove(entryPath)
                    corruptEntryPaths.add(entryPath)
                    warnings.add("Checksum mismatch for media entry: $entryPath")
                    runCatching { staged.file.delete() }
                }
            }

            // Stage items and restore ONLY media referenced by non-duplicate new items.
            val existingIds = context.existingDoubts.map { it.id }.toMutableSet()
            val restoredPathByEntry = linkedMapOf<String, String>()
            val restoredKindByEntry = linkedMapOf<String, MediaKind>()

            var skippedDuplicates = 0
            var restoredImages = 0
            var restoredAttachments = 0
            var missingImages = 0
            var missingMedia = 0
            var failedMedia = 0
            val accountedCorruptEntries = mutableSetOf<String>()
            val accountedUnsupportedEntries = mutableSetOf<String>()

            fun resolveAndRestoreMedia(
                mediaIdHint: String?,
                rawPathRef: String?,
                expectImage: Boolean,
                ownerLabel: String
            ): String? {
                val manifestEntry = mediaIdHint?.let { mediaManifestById[it] }
                    ?: rawPathRef?.let { ref ->
                        val normalized = tryNormalizeCandidateEntryRef(ref)
                        normalized?.let { mediaManifestByPath[it] }
                            ?: matchEntryByBasename(ref, mediaManifestByPath)
                    }

                val candidateEntryPath = manifestEntry?.entryPath
                    ?: rawPathRef?.let { ref ->
                        tryNormalizeCandidateEntryRef(ref)
                            ?.takeIf { it in stagedEntries || it in corruptEntryPaths || it in unsupportedEntryPaths }
                            ?: matchStagedByBasename(ref, stagedEntries, corruptEntryPaths, unsupportedEntryPaths)
                    }

                if (candidateEntryPath == null) {
                    missingMedia++
                    if (expectImage) missingImages++
                    warnings.add("Missing media for \"$ownerLabel\": ${rawPathRef?.let { File(it).name } ?: mediaIdHint ?: "unknown"}")
                    return null
                }

                if (candidateEntryPath in unsupportedEntryPaths) {
                    accountedUnsupportedEntries.add(candidateEntryPath)
                    return null
                }
                if (candidateEntryPath in corruptEntryPaths) {
                    accountedCorruptEntries.add(candidateEntryPath)
                    return null
                }

                restoredPathByEntry[candidateEntryPath]?.let { return it }

                val staged = stagedEntries[candidateEntryPath]
                if (staged == null) {
                    missingMedia++
                    if (expectImage) missingImages++
                    warnings.add("Media referenced in manifest is missing from archive for \"$ownerLabel\": $candidateEntryPath")
                    return null
                }

                val preferredName = manifestEntry?.originalFileName ?: File(candidateEntryPath).name
                val destDir = if (staged.kind == MediaKind.IMAGE) context.capturesDir else context.attachmentsDir
                if (!destDir.exists() && !destDir.mkdirs()) {
                    failedMedia++
                    warnings.add("Could not create destination directory for $preferredName")
                    return null
                }

                return try {
                    val (destFile, wasNewlyCreated) = restoreFileSafely(destDir, preferredName, staged)
                    if (wasNewlyCreated) {
                        createdFiles.add(destFile)
                    }
                    val restoredPath = destFile.absolutePath
                    restoredPathByEntry[candidateEntryPath] = restoredPath
                    restoredKindByEntry[candidateEntryPath] = staged.kind
                    if (staged.kind == MediaKind.IMAGE) restoredImages++ else restoredAttachments++
                    restoredPath
                } catch (e: Exception) {
                    failedMedia++
                    warnings.add("Failed to restore $preferredName for \"$ownerLabel\": ${e.message ?: e.javaClass.simpleName}")
                    null
                }
            }

            val parsedNewItems = mutableListOf<DoubtItem>()
            for (i in 0 until doubtsArr.length()) {
                val obj = doubtsArr.optJSONObject(i)
                    ?: throw IllegalArgumentException("Invalid doubt entry at index $i")
                val itemId = DoubtJsonCodec.optNonBlankString(obj, "id")
                if (itemId != null && !existingIds.add(itemId)) {
                    skippedDuplicates++
                    continue
                }

                val ownerLabel = DoubtJsonCodec.optNonBlankString(obj, "shortCode")
                    ?: DoubtJsonCodec.optNonBlankString(obj, "title")
                    ?: "Item ${i + 1}"

                val rawImage = DoubtJsonCodec.optNonBlankString(obj, "imagePath")
                val imageMediaId = DoubtJsonCodec.optNonBlankString(obj, "mediaId")
                val missingImageHint = DoubtJsonCodec.optNonBlankString(obj, "missingImageFileName")
                val resolvedImage = when {
                    rawImage != null || imageMediaId != null -> {
                        val refPath = rawImage ?: imageMediaId
                        val extKind = rawImage?.let { classifyExtension(extensionOf(it)) }
                        resolveAndRestoreMedia(
                            mediaIdHint = imageMediaId,
                            rawPathRef = refPath,
                            expectImage = extKind == MediaKind.IMAGE,
                            ownerLabel = ownerLabel
                        )
                    }
                    missingImageHint != null -> {
                        missingMedia++
                        missingImages++
                        warnings.add("Image \"$missingImageHint\" was missing when backup was exported for \"$ownerLabel\"")
                        null
                    }
                    else -> null
                }

                val rawAttachments = DoubtJsonCodec.readAttachmentPathList(obj)
                val attachmentMediaIdsArr = obj.optJSONArray("attachmentMediaIds")
                val resolvedAttachments = mutableListOf<String>()
                if (rawAttachments.isNotEmpty()) {
                    rawAttachments.forEachIndexed { idx, attRef ->
                        val attMediaId = if (attachmentMediaIdsArr != null && idx < attachmentMediaIdsArr.length() && !attachmentMediaIdsArr.isNull(idx)) {
                            attachmentMediaIdsArr.optString(idx, "").takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                        val restored = resolveAndRestoreMedia(
                            mediaIdHint = attMediaId,
                            rawPathRef = attRef,
                            expectImage = false,
                            ownerLabel = ownerLabel
                        )
                        if (restored != null && restored !in resolvedAttachments) {
                            resolvedAttachments.add(restored)
                        }
                    }
                } else if (attachmentMediaIdsArr != null) {
                    for (idx in 0 until attachmentMediaIdsArr.length()) {
                        if (attachmentMediaIdsArr.isNull(idx)) continue
                        val attMediaId = attachmentMediaIdsArr.optString(idx, "").takeIf { it.isNotBlank() } ?: continue
                        val restored = resolveAndRestoreMedia(
                            mediaIdHint = attMediaId,
                            rawPathRef = null,
                            expectImage = false,
                            ownerLabel = ownerLabel
                        )
                        if (restored != null && restored !in resolvedAttachments) {
                            resolvedAttachments.add(restored)
                        }
                    }
                }

                parsedNewItems.add(
                    DoubtJsonCodec.parseItem(
                        obj = obj,
                        imagePathOverride = resolvedImage,
                        useImageOverride = true,
                        attachmentPathsOverride = resolvedAttachments
                    )
                )
            }

            // Include any corrupt or unsupported entries even if unreferenced by new items.
            val totalCorrupt = (corruptEntryPaths + accountedCorruptEntries).size
            val totalUnsupported = (unsupportedEntryPaths + accountedUnsupportedEntries).size

            return commitImportPlan(
                context = context,
                vaultObj = vaultObj,
                newItems = parsedNewItems,
                skippedDuplicates = skippedDuplicates,
                restoredImages = restoredImages,
                restoredAttachments = restoredAttachments,
                missingImages = missingImages,
                missingMedia = missingMedia,
                failedMedia = failedMedia,
                corruptMedia = totalCorrupt,
                unsupportedEntries = totalUnsupported,
                warnings = warnings,
                isLegacyJsonBackup = false,
                createdFiles = createdFiles
            )
        } catch (e: Exception) {
            rollbackCreatedFiles(createdFiles)
            throw e
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private fun commitImportPlan(
        context: ImportContext,
        vaultObj: JSONObject?,
        newItems: List<DoubtItem>,
        skippedDuplicates: Int,
        restoredImages: Int,
        restoredAttachments: Int,
        missingImages: Int,
        missingMedia: Int,
        failedMedia: Int,
        corruptMedia: Int,
        unsupportedEntries: Int,
        warnings: List<String>,
        isLegacyJsonBackup: Boolean,
        createdFiles: List<File>
    ): ImportCommitPlan {
        val existingCodes = context.existingDoubts
            .mapNotNull { it.shortCode.trim().takeIf(String::isNotEmpty)?.lowercase(Locale.ROOT) }
            .toMutableSet()

        var nextShortCodeCandidate = context.initialShortCodeCounter.coerceAtLeast(1)
        val maxExistingCode = context.existingDoubts
            .mapNotNull { DoubtItem.parseShortCodeNumber(it.shortCode) }
            .maxOrNull() ?: 0
        if (maxExistingCode >= nextShortCodeCandidate) {
            nextShortCodeCandidate = maxExistingCode + 1
        }

        val stagedNewItems = mutableListOf<DoubtItem>()
        for (item in newItems) {
            val candidateCode = item.shortCode.trim()
            val finalItem = if (candidateCode.isBlank() ||
                !existingCodes.add(candidateCode.lowercase(Locale.ROOT))
            ) {
                var fresh: String
                do {
                    fresh = DoubtItem.formatShortCode(nextShortCodeCandidate++)
                } while (!existingCodes.add(fresh.lowercase(Locale.ROOT)))
                item.copy(shortCode = fresh)
            } else {
                val parsedNum = DoubtItem.parseShortCodeNumber(candidateCode)
                if (parsedNum != null && parsedNum >= nextShortCodeCandidate) {
                    nextShortCodeCandidate = parsedNum + 1
                }
                item
            }
            stagedNewItems.add(finalItem)
        }

        val referencedFolders = stagedNewItems
            .filter { it.isVaulted && !it.vaultSubjectId.isNullOrBlank() }
            .map { Triple(it.vaultSubjectId!!, it.vaultChapterId, it.subject) }

        val stagedVault = stageVaultImport(
            existingSubjects = context.existingSubjects,
            existingChapters = context.existingChapters,
            root = vaultObj,
            referencedFolders = referencedFolders
        )

        val chapterSubjectById = stagedVault.nextChapters.associate { it.id to it.subjectId }
        val normalizedNewItems = stagedNewItems.map { item ->
            if (item.isVaulted && !item.vaultChapterId.isNullOrBlank()) {
                val actualSubjectId = chapterSubjectById[item.vaultChapterId]
                if (actualSubjectId != null && actualSubjectId != item.vaultSubjectId) {
                    item.copy(vaultSubjectId = actualSubjectId)
                } else {
                    item
                }
            } else {
                item
            }
        }

        val nextAllDoubts = ArrayList<DoubtItem>(context.existingDoubts.size + normalizedNewItems.size).apply {
            addAll(context.existingDoubts)
            addAll(normalizedNewItems)
        }

        if (stagedVault.changed || normalizedNewItems.isNotEmpty()) {
            val vaultPayload = VaultRepository.buildJsonObject(stagedVault.nextSubjects, stagedVault.nextChapters).toString()
            val doubtsPayload = DoubtJsonCodec.toJsonArray(nextAllDoubts).toString()

            AtomicJsonStore.BackupTransaction.commitTwoFiles(
                baseDir = context.baseDir,
                vaultFile = context.vaultFile,
                vaultPayload = vaultPayload,
                doubtsFile = context.doubtsFile,
                doubtsPayload = doubtsPayload,
                beforeSecondSwapHook = context.beforeSecondSwapHook
            )
        } else if (createdFiles.isNotEmpty()) {
            // Defensive cleanup if somehow media was created without any record change.
            rollbackCreatedFiles(createdFiles)
        }

        return ImportCommitPlan(
            result = BackupImportResult(
                importedDoubts = normalizedNewItems.size,
                importedSubjects = stagedVault.importedSubjects,
                importedChapters = stagedVault.importedChapters,
                skippedDuplicates = skippedDuplicates,
                restoredImagesCount = restoredImages,
                restoredAttachmentsCount = restoredAttachments,
                missingImagesCount = missingImages,
                missingMediaCount = missingMedia,
                failedMediaCount = failedMedia,
                corruptMediaCount = corruptMedia,
                unsupportedEntriesCount = unsupportedEntries,
                warnings = warnings,
                isLegacyJsonBackup = isLegacyJsonBackup
            ),
            nextDoubts = nextAllDoubts,
            addedDoubts = normalizedNewItems,
            nextSubjects = stagedVault.nextSubjects,
            nextChapters = stagedVault.nextChapters,
            vaultChanged = stagedVault.changed,
            nextShortCodeCounter = nextShortCodeCandidate
        )
    }

    private fun restoreFileSafely(
        destDir: File,
        preferredFileName: String,
        staged: StagedArchiveEntry
    ): Pair<File, Boolean> {
        val ext = extensionOf(staged.normalizedEntryPath)
        val safeBase = sanitizeFileName(preferredFileName, ext)
        val stem = safeBase.substringBeforeLast('.', safeBase).ifBlank { "media" }
        val suffix = if (ext.isNotEmpty()) ".$ext" else ""

        // Check exact preferred filename first; reuse if content matches byte-for-byte.
        val directCandidate = File(destDir, safeBase)
        if (directCandidate.exists()) {
            val existingSha = runCatching { computeSha256(directCandidate) }.getOrNull()
            if (existingSha != null && existingSha.equals(staged.sha256, ignoreCase = true)) {
                return directCandidate to false
            }
        } else {
            AtomicJsonStore.copyFileDurably(staged.file, directCandidate)
            return directCandidate to true
        }

        // Different file already occupies preferred name — pick deterministic collision-safe name.
        val sha8 = staged.sha256.take(8)
        var attempt = 0
        while (true) {
            val candidateName = if (attempt == 0) {
                "${stem}_$sha8$suffix"
            } else {
                "${stem}_${sha8}_$attempt$suffix"
            }
            val candidate = File(destDir, candidateName)
            if (candidate.exists()) {
                val existingSha = runCatching { computeSha256(candidate) }.getOrNull()
                if (existingSha != null && existingSha.equals(staged.sha256, ignoreCase = true)) {
                    return candidate to false
                }
                attempt++
                continue
            }
            AtomicJsonStore.copyFileDurably(staged.file, candidate)
            return candidate to true
        }
    }

    private fun rollbackCreatedFiles(createdFiles: List<File>) {
        for (file in createdFiles.asReversed()) {
            runCatching {
                if (file.exists()) file.delete()
            }
        }
    }

    private fun ensureWritable(context: ImportContext) {
        if (context.isDoubtsReadOnly) {
            throw IllegalStateException(
                context.doubtsReadOnlyReason ?: "Cannot restore backup while doubts.json failed to load"
            )
        }
        if (context.isVaultReadOnly) {
            throw IllegalStateException(
                context.vaultReadOnlyReason ?: "Cannot restore backup while vault_folders.json failed to load"
            )
        }
    }

    private fun validateVaultJson(root: JSONObject?) {
        if (root == null) return
        if (root.has("subjects") && !root.isNull("subjects")) {
            val subArr = root.optJSONArray("subjects")
                ?: throw IllegalArgumentException("Invalid \"subjects\" array in backup vault section")
            for (i in 0 until subArr.length()) {
                subArr.optJSONObject(i)
                    ?: throw IllegalArgumentException("Invalid vault subject entry at index $i")
            }
        }
        if (root.has("chapters") && !root.isNull("chapters")) {
            val chArr = root.optJSONArray("chapters")
                ?: throw IllegalArgumentException("Invalid \"chapters\" array in backup vault section")
            for (i in 0 until chArr.length()) {
                chArr.optJSONObject(i)
                    ?: throw IllegalArgumentException("Invalid vault chapter entry at index $i")
            }
        }
    }

    private fun stageVaultImport(
        existingSubjects: List<VaultSubject>,
        existingChapters: List<VaultChapter>,
        root: JSONObject?,
        referencedFolders: List<Triple<String, String?, String>>
    ): VaultRepository.StagedVaultImport {
        return VaultRepository.stageImportFromState(
            existingSubjects = existingSubjects,
            existingChapters = existingChapters,
            root = root,
            referencedFolders = referencedFolders
        )
    }

    internal fun validateAndNormalizeZipEntryName(rawName: String): String {
        if (rawName.isBlank()) {
            throw SecurityException("Archive contains an empty entry name")
        }
        if (rawName.contains('\u0000') || rawName.contains('\\')) {
            throw SecurityException("Unsafe archive entry name rejected: $rawName")
        }
        if (rawName.startsWith("/") || WINDOWS_DRIVE_PREFIX.containsMatchIn(rawName)) {
            throw SecurityException("Absolute archive entry path rejected: $rawName")
        }
        val trimmedTrailing = rawName.trimEnd('/')
        if (trimmedTrailing.isEmpty()) {
            throw SecurityException("Unsafe archive entry path rejected: $rawName")
        }
        val segments = trimmedTrailing.split('/')
        val cleanSegments = mutableListOf<String>()
        for (segment in segments) {
            if (segment.isEmpty() || segment == ".") continue
            if (segment == "..") {
                throw SecurityException("Path traversal entry rejected in archive: $rawName")
            }
            cleanSegments.add(segment)
        }
        if (cleanSegments.isEmpty()) {
            throw SecurityException("Unsafe archive entry path rejected: $rawName")
        }
        return cleanSegments.joinToString("/")
    }

    private fun tryNormalizeCandidateEntryRef(ref: String): String? {
        val clean = ref.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("/") || clean.contains('\\') || clean.contains('\u0000')) return null
        if (WINDOWS_DRIVE_PREFIX.containsMatchIn(clean)) return null
        val segments = clean.split('/')
        val out = mutableListOf<String>()
        for (seg in segments) {
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") return null
            out.add(seg)
        }
        return if (out.isEmpty()) null else out.joinToString("/")
    }

    private fun matchEntryByBasename(
        rawRef: String,
        manifestByPath: Map<String, ManifestMediaEntry>
    ): ManifestMediaEntry? {
        val targetName = File(rawRef).name
        if (targetName.isBlank()) return null
        val matches = manifestByPath.values.filter {
            it.originalFileName.equals(targetName, ignoreCase = true) ||
                File(it.entryPath).name.equals(targetName, ignoreCase = true)
        }
        return matches.singleOrNull()
    }

    private fun matchStagedByBasename(
        rawRef: String,
        staged: Map<String, StagedArchiveEntry>,
        corrupt: Set<String>,
        unsupported: Set<String>
    ): String? {
        val targetName = File(rawRef).name
        if (targetName.isBlank()) return null
        val allKeys = staged.keys + corrupt + unsupported
        return allKeys.filter { File(it).name.equals(targetName, ignoreCase = true) }.singleOrNull()
    }

    private fun allocateUniqueArchiveEntryPath(
        originalFileName: String,
        ext: String,
        sha256: String,
        usedEntryPaths: MutableSet<String>
    ): String {
        val safeName = sanitizeFileName(originalFileName, ext)
        val stem = safeName.substringBeforeLast('.', safeName).ifBlank { "media" }.take(64)
        val suffix = if (ext.isNotEmpty()) ".$ext" else ""
        val sha8 = sha256.take(8)
        var attempt = 0
        while (true) {
            val candidate = if (attempt == 0) {
                "$MEDIA_ENTRY_PREFIX${stem}_$sha8$suffix"
            } else {
                "$MEDIA_ENTRY_PREFIX${stem}_${sha8}_$attempt$suffix"
            }
            if (usedEntryPaths.add(candidate)) return candidate
            attempt++
        }
    }

    private fun sanitizeFileName(rawName: String, ext: String): String {
        val base = File(rawName).name
        val rawStem = if (ext.isNotEmpty() && base.lowercase(Locale.ROOT).endsWith(".$ext")) {
            base.dropLast(ext.length + 1)
        } else {
            base.substringBeforeLast('.', base)
        }
        val cleanStem = rawStem
            .replace(SAFE_FILENAME_CHARS, "_")
            .replace("..", "_")
            .trim('_', '.')
            .ifBlank { "media" }
            .take(80)
        return if (ext.isNotEmpty()) "$cleanStem.$ext" else cleanStem
    }

    private fun extensionOf(name: String): String {
        val base = File(name).name
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot >= base.lastIndex) return ""
        return base.substring(dot + 1).lowercase(Locale.ROOT)
    }

    private fun classifyExtension(ext: String): MediaKind? = when {
        ext in IMAGE_EXTENSIONS -> MediaKind.IMAGE
        ext in ATTACHMENT_EXTENSIONS -> MediaKind.ATTACHMENT
        else -> null
    }

    private fun mimeTypeFor(ext: String): String = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "txt" -> "text/plain"
        "md" -> "text/markdown"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    private fun inspectFile(file: File, kind: MediaKind, ext: String): MediaInspection {
        val size = file.length()
        if (size <= 0L) return MediaInspection(0L, "", valid = false, error = "File is empty")
        if (size > MAX_SINGLE_MEDIA_BYTES) {
            return MediaInspection(size, "", valid = false, error = "File exceeds max size limit")
        }
        val sha = computeSha256(file)
        return validateContent(file, kind, ext, size, sha)
    }

    private fun validateContent(
        file: File,
        kind: MediaKind,
        ext: String,
        sizeBytes: Long,
        sha256: String
    ): MediaInspection {
        if (sizeBytes <= 0L) {
            return MediaInspection(sizeBytes, sha256, valid = false, error = "File is empty")
        }
        return when {
            kind == MediaKind.IMAGE -> {
                val head = readHeadBytes(file, 16)
                if (hasValidImageSignature(head, ext)) {
                    MediaInspection(sizeBytes, sha256, valid = true)
                } else {
                    MediaInspection(sizeBytes, sha256, valid = false, error = "Invalid image header")
                }
            }
            ext == "pdf" -> {
                val head = readHeadBytes(file, 8)
                val ok = head.size >= 5 &&
                    head[0] == '%'.code.toByte() &&
                    head[1] == 'P'.code.toByte() &&
                    head[2] == 'D'.code.toByte() &&
                    head[3] == 'F'.code.toByte() &&
                    head[4] == '-'.code.toByte()
                if (ok) MediaInspection(sizeBytes, sha256, valid = true)
                else MediaInspection(sizeBytes, sha256, valid = false, error = "Invalid PDF header")
            }
            ext == "json" -> {
                val text = try {
                    decodeStrictUtf8(file.readBytes())
                } catch (_: Exception) {
                    return MediaInspection(sizeBytes, sha256, valid = false, error = "Invalid UTF-8 in JSON attachment")
                }
                val trimmed = text.trim()
                val validJson = when {
                    trimmed.startsWith("{") -> runCatching { JSONObject(trimmed) }.isSuccess
                    trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.isSuccess
                    else -> false
                }
                if (validJson) MediaInspection(sizeBytes, sha256, valid = true)
                else MediaInspection(sizeBytes, sha256, valid = false, error = "Malformed JSON attachment")
            }
            else -> {
                // Text attachments (.txt, .md, .csv): verify valid UTF-8 and no binary null bytes.
                try {
                    val bytes = file.readBytes()
                    if (bytes.any { it == 0.toByte() }) {
                        return MediaInspection(sizeBytes, sha256, valid = false, error = "Unexpected binary data in text attachment")
                    }
                    decodeStrictUtf8(bytes)
                    MediaInspection(sizeBytes, sha256, valid = true)
                } catch (_: Exception) {
                    MediaInspection(sizeBytes, sha256, valid = false, error = "Invalid UTF-8 encoding in text attachment")
                }
            }
        }
    }

    private fun hasValidImageSignature(head: ByteArray, ext: String): Boolean {
        if (head.size < 2) return false
        val isJpeg = head.size >= 3 &&
            (head[0].toInt() and 0xFF) == 0xFF &&
            (head[1].toInt() and 0xFF) == 0xD8 &&
            (head[2].toInt() and 0xFF) == 0xFF
        val isPng = head.size >= 8 &&
            (head[0].toInt() and 0xFF) == 0x89 &&
            head[1] == 'P'.code.toByte() &&
            head[2] == 'N'.code.toByte() &&
            head[3] == 'G'.code.toByte() &&
            head[4] == 0x0D.toByte() &&
            head[5] == 0x0A.toByte() &&
            head[6] == 0x1A.toByte() &&
            head[7] == 0x0A.toByte()
        val isWebp = head.size >= 12 &&
            head[0] == 'R'.code.toByte() &&
            head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() &&
            head[3] == 'F'.code.toByte() &&
            head[8] == 'W'.code.toByte() &&
            head[9] == 'E'.code.toByte() &&
            head[10] == 'B'.code.toByte() &&
            head[11] == 'P'.code.toByte()
        val isGif = head.size >= 6 &&
            head[0] == 'G'.code.toByte() &&
            head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() &&
            head[3] == '8'.code.toByte() &&
            (head[4] == '7'.code.toByte() || head[4] == '9'.code.toByte()) &&
            head[5] == 'a'.code.toByte()
        val isBmp = head[0] == 'B'.code.toByte() && head[1] == 'M'.code.toByte()

        return when (ext) {
            "jpg", "jpeg" -> isJpeg
            "png" -> isPng
            "webp" -> isWebp
            "gif" -> isGif
            "bmp" -> isBmp
            else -> isJpeg || isPng || isWebp || isGif || isBmp
        }
    }

    private fun readHeadBytes(file: File, maxLen: Int): ByteArray {
        val out = ByteArray(maxLen)
        FileInputStream(file).use { fis ->
            val read = fis.read(out)
            return if (read <= 0) ByteArray(0) else out.copyOf(read)
        }
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String {
        val hexChars = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    private fun canonicalDirPrefix(dir: File): String {
        val canonical = try {
            dir.canonicalPath
        } catch (_: Exception) {
            dir.absolutePath
        }
        return if (canonical.endsWith(File.separator)) canonical else canonical + File.separator
    }

    private fun readUtf8Bounded(input: InputStream, maxBytes: Long, errorMessage: String): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read.toLong()
            if (total > maxBytes) {
                throw IllegalArgumentException(errorMessage)
            }
            out.write(buf, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readZipEntryBytesBounded(
        zis: ZipInputStream,
        maxEntryBytes: Long,
        alreadyUncompressed: Long,
        maxTotalBytes: Long,
        entryErrorMessage: String
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var entryTotal = 0L
        while (true) {
            val read = zis.read(buf)
            if (read < 0) break
            entryTotal += read.toLong()
            if (entryTotal > maxEntryBytes) {
                throw IllegalArgumentException(entryErrorMessage)
            }
            if (alreadyUncompressed + entryTotal > maxTotalBytes) {
                throw SecurityException("Extracted archive exceeds maximum allowed size")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
        private val errorMessage: () -> String
    ) : InputStream() {
        private var totalRead = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                totalRead++
                if (totalRead > maxBytes) throw SecurityException(errorMessage())
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                totalRead += n.toLong()
                if (totalRead > maxBytes) throw SecurityException(errorMessage())
            }
            return n
        }
    }
}
