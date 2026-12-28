package com.romit.doubtbubble.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.BackupArchiveManager
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.DoubtRepository.DoubtFilter
import com.romit.doubtbubble.data.DoubtRepository.SessionGroup
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.model.RichTextMarkup
import java.io.File

object DoubtShareHelper {

    private fun resolveShareableFile(path: String?): File? {
        val clean = path?.takeIf { it.isNotBlank() } ?: return null
        val file = File(clean)
        return file.takeIf { it.exists() && it.isFile && it.length() > 0L }
    }

    private fun resolveImageMimeType(files: List<File>): String {
        val mimes = files.map { file ->
            when (file.extension.lowercase()) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "bmp" -> "image/bmp"
                else -> "image/*"
            }
        }.distinct()
        return if (mimes.size == 1) mimes[0] else "image/*"
    }

    private fun strippedSolution(item: DoubtItem): String =
        RichTextMarkup.stripFormatting(item.solutionText).trim()

    fun shareMixedItems(context: Context, items: List<DoubtItem>, subjectTitle: String) {
        val validImagePairs = mutableListOf<Triple<DoubtItem, File, Uri>>()
        val textOnlyItems = mutableListOf<DoubtItem>()
        var missingImageCount = 0

        for (item in items) {
            val hasImagePath = !item.imagePath.isNullOrBlank()
            val file = resolveShareableFile(item.imagePath)
            if (file == null) {
                if (hasImagePath) missingImageCount++
                textOnlyItems.add(item)
                continue
            }
            val uri = try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } catch (_: Exception) {
                null
            }
            if (uri != null) {
                validImagePairs.add(Triple(item, file, uri))
            } else {
                missingImageCount++
                textOnlyItems.add(item)
            }
        }

        if (missingImageCount > 0 && validImagePairs.isNotEmpty()) {
            val msg = if (missingImageCount == 1) {
                "1 missing image skipped — included as text"
            } else {
                "$missingImageCount missing images skipped — included as text"
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }

        if (validImagePairs.isEmpty()) {
            if (items.any { !it.imagePath.isNullOrBlank() } && items.all { it.content.isBlank() && it.solutionText.isBlank() && it.questionLabel.isNullOrBlank() }) {
                Toast.makeText(context, "No shareable images found", Toast.LENGTH_SHORT).show()
                return
            }
            if (missingImageCount > 0) {
                val msg = if (missingImageCount == 1) {
                    "Image file missing — sharing text only"
                } else {
                    "$missingImageCount image files missing — sharing text only"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
            val body = items.mapIndexed { idx, item ->
                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                val note = RichTextMarkup.stripFormatting(item.content).trim()
                val solution = strippedSolution(item)
                val tagSuffix = if (item.tags.isNotEmpty()) " [${item.tags.joinToString(", ")}]" else ""
                buildString {
                    append("${idx + 1}. $label$tagSuffix")
                    if (note.isNotBlank()) append("\n$note")
                    if (solution.isNotBlank()) append("\nSolution: $solution")
                }
            }.joinToString("\n\n")
            shareText(context, body, subjectTitle)
            return
        }

        val uris = ArrayList<Uri>(validImagePairs.size)
        val files = ArrayList<File>(validImagePairs.size)
        validImagePairs.forEach { (_, file, uri) ->
            files.add(file)
            uris.add(uri)
        }
        val orderedItems = validImagePairs.map { it.first } + textOnlyItems
        val hasMixedTextNotes = textOnlyItems.isNotEmpty()
        val caption = buildShareCaption(orderedItems, markTextOnlyNotes = hasMixedTextNotes)
        val mimeType = resolveImageMimeType(files)

        val intent = if (uris.size == 1) {
            val uri = uris[0]
            Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, subjectTitle)
                clipData = ClipData.newUri(context.contentResolver, "DoubtBubble screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, subjectTitle)
                val clip = ClipData.newUri(context.contentResolver, "DoubtBubble screenshot", uris[0])
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        if (uris.size > 1 || hasMixedTextNotes) {
            copyShareTextFallback(context, caption)
        }
        try {
            val chooser = Intent.createChooser(intent, "Share selected items").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to share selected items", Toast.LENGTH_SHORT).show()
        }
    }

    fun handleCopySession(
        context: Context,
        repository: DoubtRepository,
        sessionPrefs: SessionPrefs,
        session: SessionGroup
    ) {
        val plainDoubts = repository.formatSessionForCopy(session)
        if (plainDoubts.isBlank()) {
            Toast.makeText(context, "No doubts in this section", Toast.LENGTH_SHORT).show()
            return
        }
        val count = session.doubts.size
        copyText(context, plainDoubts, "Copied $count ${if (count == 1) "item" else "items"}")

        if (sessionPrefs.askToClearAfterCopyAll) {
            if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
            val palette = AppThemeManager.palette(context)
            val fullCount = repository.getDoubtsBySession(session.dateIso, session.sessionId).size
                .takeIf { it > 0 } ?: count
            val vaultedCount = repository.countVaultedInSession(session.dateIso, session.sessionId)
            val nonVaulted = (fullCount - vaultedCount).coerceAtLeast(0)
            if (vaultedCount > 0 && nonVaulted == 0) {
                AppThemeManager.showStyledDialog(
                    MaterialAlertDialogBuilder(context)
                        .setTitle("Clear Copied Session?")
                        .setMessage("All $fullCount item(s) in \"${session.title}\" are saved in your Vault. Delete them permanently or keep them?")
                        .setPositiveButton("Delete All ($fullCount)") { _, _ ->
                            val removed = repository.deleteSessionDoubts(session.dateIso, session.sessionId, skipVaulted = false)
                            if (removed > 0) {
                                Toast.makeText(context, "Session cleared", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, repository.lastWriteError ?: "Could not clear session", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("Keep", null),
                    palette
                )
            } else if (vaultedCount > 0) {
                AppThemeManager.showStyledDialog(
                    MaterialAlertDialogBuilder(context)
                        .setTitle("Clear Copied Session?")
                        .setMessage("$vaultedCount item(s) are saved in your Vault. Clear only non-vaulted items ($nonVaulted) or delete everything?")
                        .setPositiveButton("Keep Vaulted ($nonVaulted)") { _, _ ->
                            val removed = repository.deleteSessionDoubts(session.dateIso, session.sessionId, skipVaulted = true)
                            if (removed > 0) {
                                Toast.makeText(context, "Cleared $removed item(s) • Vaulted kept safe", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, repository.lastWriteError ?: "Could not clear session", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNeutralButton("Delete All ($fullCount)") { _, _ ->
                            val removed = repository.deleteSessionDoubts(session.dateIso, session.sessionId, skipVaulted = false)
                            if (removed > 0) {
                                Toast.makeText(context, "Session cleared", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, repository.lastWriteError ?: "Could not clear session", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("Keep", null),
                    palette
                )
            } else {
                AppThemeManager.showStyledDialog(
                    MaterialAlertDialogBuilder(context)
                        .setTitle("Clear Copied Session?")
                        .setMessage("Remove all $fullCount item(s) from \"${session.title}\"?")
                        .setPositiveButton("Clear") { _, _ ->
                            val removed = repository.deleteSessionDoubts(session.dateIso, session.sessionId)
                            if (removed > 0) {
                                Toast.makeText(context, "Session cleared", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, repository.lastWriteError ?: "Could not clear session", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("Keep", null),
                    palette
                )
            }
        }
    }

    fun confirmClearSession(
        context: Context,
        repository: DoubtRepository,
        session: SessionGroup
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val palette = AppThemeManager.palette(context)
        val count = repository.getDoubtsBySession(session.dateIso, session.sessionId).size
            .takeIf { it > 0 } ?: session.doubts.size
        val vaultedCount = repository.countVaultedInSession(session.dateIso, session.sessionId)
        val nonVaulted = (count - vaultedCount).coerceAtLeast(0)
        if (vaultedCount > 0 && nonVaulted == 0) {
            AppThemeManager.showStyledDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle("Clear Section?")
                    .setMessage("All $count item(s) in \"${session.title}\" are saved in your Vault. Delete them permanently?")
                    .setPositiveButton("Delete All ($count)") { _, _ ->
                        val removed = repository.deleteSessionDoubts(
                            session.dateIso,
                            session.sessionId,
                            skipVaulted = false
                        )
                        if (removed > 0) {
                            Toast.makeText(context, "Cleared $removed item(s)", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, repository.lastWriteError ?: "Could not clear section", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Cancel", null),
                palette
            )
        } else if (vaultedCount > 0) {
            AppThemeManager.showStyledDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle("Clear Section?")
                    .setMessage("$vaultedCount of $count item(s) are saved in your Vault. Keep vaulted items safe?")
                    .setPositiveButton("Keep Vaulted ($nonVaulted)") { _, _ ->
                        val removed = repository.deleteSessionDoubts(
                            session.dateIso,
                            session.sessionId,
                            skipVaulted = true
                        )
                        if (removed > 0) {
                            Toast.makeText(context, "Cleared $removed item(s) • $vaultedCount kept in Vault", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, repository.lastWriteError ?: "Could not clear section", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNeutralButton("Delete All ($count)") { _, _ ->
                        val removed = repository.deleteSessionDoubts(
                            session.dateIso,
                            session.sessionId,
                            skipVaulted = false
                        )
                        if (removed > 0) {
                            Toast.makeText(context, "Cleared $removed item(s)", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, repository.lastWriteError ?: "Could not clear section", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Cancel", null),
                palette
            )
        } else {
            AppThemeManager.showStyledDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle("Clear Section?")
                    .setMessage("Delete $count item(s) in \"${session.title}\"? Other sessions will not be affected.")
                    .setPositiveButton("Clear") { _, _ ->
                        val removed = repository.deleteSessionDoubts(session.dateIso, session.sessionId)
                        if (removed > 0) {
                            Toast.makeText(context, "Cleared $removed item(s)", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, repository.lastWriteError ?: "Could not clear section", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Cancel", null),
                palette
            )
        }
    }

    fun showShareSessionFilterDialog(
        context: Context,
        repository: DoubtRepository,
        session: SessionGroup
    ) {
        val fullSession = repository.getDayGroups(DoubtFilter.ALL)
            .firstOrNull { it.dateIso == session.dateIso }
            ?.sessions
            ?.firstOrNull { it.sectionKey == session.sectionKey }
            ?: session
        showShareCategoryDialog(context, fullSession.doubts, fullSession.title)
    }

    fun showShareCategoryDialog(
        context: Context,
        allItems: List<DoubtItem>,
        title: String
    ) {
        if (allItems.isEmpty()) {
            Toast.makeText(context, "No items in this section", Toast.LENGTH_SHORT).show()
            return
        }
        val screenshots = allItems.filter { resolveShareableFile(it.imagePath) != null }
        val skippedOr = screenshots.filter { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
        val doubts = screenshots.filter { it.category == DoubtItem.CATEGORY_DOUBT }
        val unsolved = screenshots.filter { !it.isEffectivelySolved }

        val options = arrayOf(
            "All Screenshots (${screenshots.size})",
            "Only Skipped / OR (${skippedOr.size})",
            "Only Doubts (${doubts.size})",
            "Unsolved Only (${unsolved.size})",
            "All (Screenshots + Doubts) (${allItems.size})"
        )

        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Share All • $title")
                .setItems(options) { _, which ->
                    if (which == 4) {
                        shareAllWithDoubts(context, allItems, title)
                        return@setItems
                    }
                    val (selected, emptyLabel) = when (which) {
                        0 -> screenshots to "No screenshot images in this section"
                        1 -> skippedOr to "No Skipped / OR screenshots in this section"
                        2 -> doubts to "No Doubt screenshots in this section"
                        else -> unsolved to "No unsolved screenshots in this section"
                    }
                    if (selected.isEmpty()) {
                        Toast.makeText(context, emptyLabel, Toast.LENGTH_SHORT).show()
                        return@setItems
                    }
                    shareScreenshotItems(context, selected, title)
                }
                .setNegativeButton("Cancel", null),
            AppThemeManager.palette(context)
        )
    }

    /**
     * Shares all valid screenshot images together with their corresponding numbered doubt text,
     * solution, status, and tags in a single ACTION_SEND_MULTIPLE intent. Items with valid images
     * are numbered #01..#N matching EXTRA_STREAM 1-to-1; any text-only or missing-image entries
     * follow clearly labeled without shifting image numbering.
     */
    fun shareAllWithDoubts(
        context: Context,
        items: List<DoubtItem>,
        title: String
    ) {
        if (items.isEmpty()) {
            Toast.makeText(context, "No items available to share", Toast.LENGTH_SHORT).show()
            return
        }

        val withValidImage = mutableListOf<Triple<DoubtItem, File, Uri>>()
        val withoutValidImage = mutableListOf<DoubtItem>()

        for (item in items) {
            val file = resolveShareableFile(item.imagePath)
            if (file == null) {
                withoutValidImage.add(item)
                continue
            }
            val uri = try {
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
            } catch (_: Exception) {
                null
            }
            if (uri != null) {
                withValidImage.add(Triple(item, file, uri))
            } else {
                withoutValidImage.add(item)
            }
        }

        val textBuilder = StringBuilder()
        var seq = 1
        withValidImage.forEach { (item, _, _) ->
            if (textBuilder.isNotEmpty()) textBuilder.append("\n\n")
            textBuilder.append(formatCombinedShareEntry(seq++, item, hasImage = true))
        }
        if (withoutValidImage.isNotEmpty()) {
            if (textBuilder.isNotEmpty()) {
                textBuilder.append("\n\n--- Notes / Missing Images ---\n\n")
            }
            withoutValidImage.forEachIndexed { idx, item ->
                if (idx > 0) textBuilder.append("\n\n")
                textBuilder.append(formatCombinedShareEntry(seq++, item, hasImage = false))
            }
        }
        val combinedText = textBuilder.toString().trim()

        if (withValidImage.isEmpty()) {
            shareText(context, combinedText, title)
            return
        }

        val uris = ArrayList<Uri>(withValidImage.size)
        val files = ArrayList<File>(withValidImage.size)
        for ((_, file, uri) in withValidImage) {
            files.add(file)
            uris.add(uri)
        }
        val mimeType = resolveImageMimeType(files)

        val intent = if (uris.size == 1) {
            val uri = uris[0]
            Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, combinedText)
                putExtra(Intent.EXTRA_SUBJECT, title)
                clipData = ClipData.newUri(context.contentResolver, "DoubtBubble screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_TEXT, combinedText)
                putExtra(Intent.EXTRA_SUBJECT, title)
                val clip = ClipData.newUri(context.contentResolver, "DoubtBubble screenshot", uris[0])
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        if (uris.size > 1 || withoutValidImage.isNotEmpty()) {
            copyShareTextFallback(context, combinedText)
        }

        try {
            val chooser = Intent.createChooser(intent, "Share screenshots & doubts").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to share screenshots & doubts", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatCombinedShareEntry(
        number: Int,
        item: DoubtItem,
        hasImage: Boolean
    ): String {
        val num = number.toString().padStart(2, '0')
        val label = (item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title).trim()
        val note = RichTextMarkup.stripFormatting(item.content).trim()
        val solution = strippedSolution(item)
        val doubtLine = when {
            note.isNotBlank() -> note
            label.isNotBlank() -> "(No doubt text — $label)"
            else -> "(No doubt text)"
        }
        val categoryLabel = when (item.category) {
            DoubtItem.CATEGORY_SKIPPED_OR -> "Skipped / OR"
            DoubtItem.CATEGORY_DOUBT -> "Doubt"
            else -> "Note"
        }
        val solvedLabel = if (item.isEffectivelySolved) "Solved" else "Unsolved"
        val statusLine = buildString {
            append("$solvedLabel • $categoryLabel")
            if (!hasImage) append(" • No image attached")
        }
        val tagsLine = if (item.tags.isNotEmpty()) item.tags.joinToString(", ") else "None"
        return buildString {
            append("#$num — Doubt: $doubtLine")
            if (solution.isNotBlank()) append("\nSolution: $solution")
            append("\nStatus: $statusLine")
            append("\nTags: $tagsLine")
        }
    }

    fun shareScreenshotItems(
        context: Context,
        items: List<DoubtItem>,
        sessionTitle: String
    ) {
        val validItems = mutableListOf<DoubtItem>()
        val validFiles = ArrayList<File>()
        val uris = ArrayList<Uri>()

        for (item in items) {
            val file = resolveShareableFile(item.imagePath) ?: continue
            try {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                validItems.add(item)
                validFiles.add(file)
                uris.add(uri)
            } catch (_: Exception) {
                // Skip files that cannot be resolved through FileProvider
            }
        }

        if (uris.isEmpty()) {
            Toast.makeText(
                context,
                "No screenshot images available to share",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val caption = buildShareCaption(validItems)
        val mimeType = resolveImageMimeType(validFiles)
        val intent = if (uris.size == 1) {
            val uri = uris[0]
            Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, sessionTitle)
                clipData = ClipData.newUri(context.contentResolver, "DoubtBubble screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, sessionTitle)
                val clip = ClipData.newUri(context.contentResolver, "DoubtBubble screenshot", uris[0])
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        if (uris.size > 1) {
            copyShareTextFallback(context, caption)
        }

        try {
            val chooser = Intent.createChooser(intent, "Share screenshots").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to share screenshots", Toast.LENGTH_SHORT).show()
        }
    }

    fun buildShareCaption(items: List<DoubtItem>, markTextOnlyNotes: Boolean = false): String {
        val trailingTag = Regex("\\s*•\\s*(?:OR|DOUBT)\\s*$", RegexOption.IGNORE_CASE)
        return items.mapIndexed { index, item ->
            val rawLabel = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
            val label = rawLabel.replace(trailingTag, "").trim().ifBlank { rawLabel }
            val category = when (item.category) {
                DoubtItem.CATEGORY_SKIPPED_OR -> "OR"
                DoubtItem.CATEGORY_DOUBT -> "DOUBT"
                else -> "NOTE"
            }
            val isTextOnly = resolveShareableFile(item.imagePath) == null
            val textOnlyTag = if (markTextOnlyNotes && isTextOnly) " (text note — no image)" else ""
            val note = RichTextMarkup.stripFormatting(item.content).trim()
            val solution = strippedSolution(item)
            val base = "${index + 1}. $label ($category)$textOnlyTag"
            buildString {
                append(base)
                if (note.isNotBlank()) append(" — $note")
                if (solution.isNotBlank()) append("\nSolution: $solution")
            }
        }.joinToString("\n")
    }

    fun shareDoubt(context: Context, item: DoubtItem) {
        val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        val cleanNote = RichTextMarkup.stripFormatting(item.content).trim()
        val solution = strippedSolution(item)
        val imgPath = item.imagePath?.takeIf { it.isNotBlank() }
        if (imgPath != null) {
            val file = resolveShareableFile(imgPath)
            if (file == null) {
                Toast.makeText(context, "Screenshot file not found", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                val shareText = buildString {
                    append(label)
                    if (cleanNote.isNotBlank()) append("\n$cleanNote")
                    if (solution.isNotBlank()) append("\nSolution: $solution")
                }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = resolveImageMimeType(listOf(file))
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, shareText)
                    putExtra(Intent.EXTRA_SUBJECT, label)
                    clipData = ClipData.newUri(context.contentResolver, "DoubtBubble screenshot", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(intent, "Share question").apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(chooser)
            } catch (_: Exception) {
                Toast.makeText(context, "Unable to share screenshot", Toast.LENGTH_SHORT).show()
            }
        } else {
            val prefix = if (item.subject.isNotBlank()) "[${item.subject}] " else ""
            val body = buildString {
                append("$prefix$label")
                if (cleanNote.isNotBlank()) append("\n$cleanNote")
                if (solution.isNotBlank()) append("\nSolution: $solution")
            }.trim()
            shareText(context, body, label)
        }
    }

    fun showExportDialog(
        context: Context,
        repository: DoubtRepository,
        vaultRepo: VaultRepository? = null,
        onSaveBackupFile: (() -> Unit)? = null,
        onRestoreBackupFile: (() -> Unit)? = null
    ) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (onSaveBackupFile != null) {
            actions.add("Save Backup Archive (.zip)" to onSaveBackupFile)
        }
        if (onRestoreBackupFile != null) {
            actions.add("Restore / Import Backup (.zip / .json)" to onRestoreBackupFile)
        }
        actions.add("Share All as Plain Text" to {
            shareText(context, repository.exportAllAsText(), "DoubtBubble Doubts")
        })
        actions.add("Share All as JSON (metadata only)" to {
            val payload = if (vaultRepo != null) {
                repository.exportBackupV2Json(vaultRepo)
            } else {
                repository.exportAllAsJson()
            }
            shareText(context, payload, "DoubtBubble JSON Backup")
        })
        actions.add("Copy All to Clipboard" to {
            copyText(context, repository.exportAllAsText(), "Copied all doubts to clipboard")
        })

        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (20 * density).toInt()
        val padBottom = (8 * density).toInt()
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, padBottom)
            addView(
                TextView(context).apply {
                    text = "Export / Backup Doubts"
                    textSize = 18f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(palette.textPrimary)
                }
            )
            addView(
                TextView(context).apply {
                    text = "ZIP backups include doubts, notes, tags, Vault folders, screenshots & attachments for full cross-app migration. Legacy .json backups remain supported for metadata."
                    textSize = 12f
                    setPadding(0, (4 * density).toInt(), 0, 0)
                    setTextColor(palette.textSecondary)
                }
            )
        }

        val labels = actions.map { it.first }.toTypedArray()
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setCustomTitle(header)
                .setItems(labels) { _, which ->
                    actions.getOrNull(which)?.second?.invoke()
                }
                .setNegativeButton("Close", null),
            palette
        )
    }

    fun presentBackupExportResult(
        context: Context,
        result: BackupArchiveManager.BackupExportResult
    ) {
        val mediaSummary = buildString {
            append("${result.packagedImagesCount} image(s)")
            if (result.packagedAttachmentsCount > 0) {
                append(", ${result.packagedAttachmentsCount} attachment(s)")
            }
        }
        if (!result.hasMediaIssues) {
            Toast.makeText(
                context,
                "Backup saved (.zip) • ${result.exportedDoubts} item(s), $mediaSummary",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val details = buildString {
            append("Exported ${result.exportedDoubts} item(s)")
            if (result.exportedSubjects > 0 || result.exportedChapters > 0) {
                append(", ${result.exportedSubjects} subject(s), ${result.exportedChapters} folder(s)")
            }
            append("\nPackaged media: $mediaSummary")
            if (result.missingMediaCount > 0) append("\nMissing media: ${result.missingMediaCount}")
            if (result.failedMediaCount > 0) append("\nFailed/unreadable media: ${result.failedMediaCount}")
            if (result.unsupportedMediaCount > 0) append("\nUnsupported media skipped: ${result.unsupportedMediaCount}")
            if (result.warnings.isNotEmpty()) {
                append("\n\nDetails:\n")
                append(result.warnings.take(8).joinToString("\n") { "• $it" })
                if (result.warnings.size > 8) {
                    append("\n• ...and ${result.warnings.size - 8} more")
                }
            }
        }
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Backup Saved with Media Warnings")
                .setMessage(details)
                .setPositiveButton("OK", null),
            AppThemeManager.palette(context)
        )
    }

    fun presentBackupImportResult(
        context: Context,
        result: BackupArchiveManager.BackupImportResult
    ) {
        val folders = result.importedSubjects + result.importedChapters
        if (result.isFullySuccessful) {
            val summary = buildString {
                append("Restored ${result.importedDoubts} item(s)")
                if (folders > 0) {
                    append(", ${result.importedSubjects} subject(s), ${result.importedChapters} folder(s)")
                }
                if (result.restoredImagesCount > 0) {
                    append(" • ${result.restoredImagesCount} image(s)")
                }
                if (result.restoredAttachmentsCount > 0) {
                    append(" • ${result.restoredAttachmentsCount} attachment(s)")
                }
                if (result.skippedDuplicates > 0) {
                    append(" (${result.skippedDuplicates} duplicate(s) skipped)")
                }
            }
            Toast.makeText(context, summary, Toast.LENGTH_LONG).show()
            return
        }

        val details = buildString {
            append("Imported records: ${result.importedDoubts}")
            append("\nSkipped duplicates: ${result.skippedDuplicates}")
            if (folders > 0) {
                append("\nVault folders added: ${result.importedSubjects} subject(s), ${result.importedChapters} folder(s)")
            }
            append("\nImages restored: ${result.restoredImagesCount}")
            append("\nAttachments restored: ${result.restoredAttachmentsCount}")
            if (result.missingMediaCount > 0) {
                append("\nMissing media: ${result.missingMediaCount}")
            }
            if (result.failedMediaCount > 0) {
                append("\nFailed media restoration: ${result.failedMediaCount}")
            }
            if (result.corruptMediaCount > 0) {
                append("\nCorrupt media entries: ${result.corruptMediaCount}")
            }
            if (result.unsupportedEntriesCount > 0) {
                append("\nUnsupported entries: ${result.unsupportedEntriesCount}")
            }
            if (result.isLegacyJsonBackup) {
                append("\n\nThis was a legacy JSON-only backup. Media files stored in another app installation cannot be restored from JSON alone. Export a .zip backup archive from the source app and import it here.")
            }
            if (result.warnings.isNotEmpty()) {
                append("\n\nDetails:\n")
                append(result.warnings.take(8).joinToString("\n") { "• $it" })
                if (result.warnings.size > 8) {
                    append("\n• ...and ${result.warnings.size - 8} more")
                }
            }
        }
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Backup Restored with Warnings")
                .setMessage(details)
                .setPositiveButton("OK", null),
            AppThemeManager.palette(context)
        )
    }

    fun shareText(context: Context, content: String, subject: String) {
        if (content.isBlank()) {
            Toast.makeText(context, "No doubts to export yet", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, content)
        }
        try {
            context.startActivity(Intent.createChooser(intent, subject))
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to share text", Toast.LENGTH_SHORT).show()
        }
    }

    fun copyText(context: Context, text: String, toastMessage: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DoubtBubble", text))
        Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun copyShareTextFallback(context: Context, text: String) {
        if (text.isBlank()) return
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("DoubtBubble Doubts", text))
            Toast.makeText(context, "Doubts text copied in case app drops text", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
        }
    }
}
