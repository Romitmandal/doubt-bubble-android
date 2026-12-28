package com.romit.doubtbubble.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.DoubtRepository.SessionGroup
import com.romit.doubtbubble.databinding.DialogBulkTagBinding
import com.romit.doubtbubble.databinding.DialogEditDoubtBinding
import com.romit.doubtbubble.model.DoubtItem
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

object DoubtEditorDialogs {

    fun showAddNoteToSessionDialog(
        activity: AppCompatActivity,
        repository: DoubtRepository,
        session: SessionGroup
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialogBinding = DialogEditDoubtBinding.inflate(activity.layoutInflater)
        dialogBinding.layoutEditScreenshotHeader.visibility = View.GONE
        dialogBinding.tilEditContent.hint = "Doubt details"
        dialogBinding.chipGroupEditCategory.check(R.id.chipEditCatNote)
        val activeTags = mutableListOf<String>()
        val palette = AppThemeManager.palette(activity)
        val contentEditor = RichTextEditorController.attach(dialogBinding.etEditContent, palette.isDark)
        val solutionEditor = RichTextEditorController.attach(dialogBinding.etEditSolution, palette.isDark)
        wireSolutionToggle(dialogBinding, initialSolution = "", solutionEditor = solutionEditor)
        wireSymbolsStrip(dialogBinding, contentEditor, solutionEditor)
        wireSectionAndQNumberBar(dialogBinding)
        wireTagEditor(
            context = activity,
            chipGroupActive = dialogBinding.chipGroupEditActiveTags,
            chipGroupPresets = dialogBinding.chipGroupEditPresetTags,
            etNewTag = dialogBinding.etEditNewTag,
            btnAddTag = dialogBinding.btnAddEditTag,
            activeTags = activeTags
        )

        val chipBg = AppThemeManager.chipBgStateList(palette.primaryContainer, palette.chipBg)
        val chipText = AppThemeManager.chipTextStateList(palette.onPrimaryContainer, palette.textSecondary)
        for (i in 0 until dialogBinding.chipGroupEditCategory.childCount) {
            (dialogBinding.chipGroupEditCategory.getChildAt(i) as? Chip)?.apply {
                chipBackgroundColor = chipBg
                setTextColor(chipText)
                checkedIconTint = android.content.res.ColorStateList.valueOf(palette.onPrimaryContainer)
            }
        }
        for (i in 0 until dialogBinding.chipGroupEditSubject.childCount) {
            (dialogBinding.chipGroupEditSubject.getChildAt(i) as? Chip)?.apply {
                chipBackgroundColor = chipBg
                setTextColor(chipText)
                checkedIconTint = android.content.res.ColorStateList.valueOf(palette.onPrimaryContainer)
            }
        }
        AppThemeManager.applySwitchTint(dialogBinding.switchEditResolved, palette)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Add Note • ${session.title}")
            .setView(dialogBinding.root)
            .setPositiveButton("Add", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            contentEditor.detach()
            solutionEditor.detach()
        }

        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        dialog.setOnShowListener {
            AppThemeManager.styleAlertDialog(dialog, palette)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val title = dialogBinding.etEditTitle.text?.toString()?.trim().orEmpty()
                val content = contentEditor.exportMarkup().trim()
                val solutionText = solutionEditor.exportMarkup().trim()
                if (title.isEmpty() && content.isEmpty() && solutionText.isEmpty()) {
                    dialogBinding.tilEditContent.error = "Enter a title or note first"
                    Toast.makeText(activity, "Enter a title or note first", Toast.LENGTH_SHORT).show()
                    dialogBinding.etEditContent.requestFocus()
                    return@setOnClickListener
                }
                dialogBinding.tilEditContent.error = null
                val pendingTag = dialogBinding.etEditNewTag.text?.toString().orEmpty()
                val normalizedPending = DoubtItem.normalizeTag(pendingTag)
                val isDuplicatePending = normalizedPending.isNotEmpty() &&
                    activeTags.any { it.equals(normalizedPending, ignoreCase = true) }
                if (normalizedPending.isNotEmpty() && !isDuplicatePending &&
                    !addNormalizedTag(activeTags, normalizedPending) &&
                    nonCopyTagCount(activeTags) >= DoubtItem.MAX_TAGS
                ) {
                    Toast.makeText(
                        activity,
                        "Skipped \"$pendingTag\" — max ${DoubtItem.MAX_TAGS} tags",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                val category = when (dialogBinding.chipGroupEditCategory.checkedChipId) {
                    R.id.chipEditCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                    R.id.chipEditCatDoubt -> DoubtItem.CATEGORY_DOUBT
                    else -> DoubtItem.CATEGORY_NOTE
                }
                val subject = when (dialogBinding.chipGroupEditSubject.checkedChipId) {
                    R.id.chipEditMath -> "Math"
                    R.id.chipEditScience -> "Science"
                    R.id.chipEditSst -> "SST"
                    R.id.chipEditEnglish -> "English"
                    R.id.chipEditOther -> "Other"
                    else -> ""
                }
                val addRes = repository.addItemToSpecificSession(
                    rawTitle = title,
                    content = content,
                    subject = subject,
                    category = category,
                    tags = activeTags,
                    imagePath = null,
                    targetDateIso = session.dateIso,
                    targetSessionId = session.sessionId,
                    targetSessionLabel = session.rawLabel,
                    targetStartMillis = session.startMillis,
                    targetEndMillis = session.endMillis,
                    isSolved = dialogBinding.switchEditResolved.isChecked,
                    solutionText = solutionText
                )
                if (!addRes.persisted) {
                    Toast.makeText(
                        activity,
                        repository.lastWriteError ?: "Could not save note — storage read-only",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                Toast.makeText(activity, "Added note to ${session.title}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            dialogBinding.etEditContent.requestFocus()
            dialogBinding.etEditContent.post {
                if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(dialogBinding.etEditContent, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        dialog.show()
    }

    fun showBulkTagDialog(
        activity: AppCompatActivity,
        repository: DoubtRepository,
        items: List<DoubtItem>,
        titleLabel: String,
        showUndoPill: (message: String, onUndo: () -> Unit) -> Unit,
        onApplied: (() -> Unit)? = null
    ) {
        if (items.isEmpty() || activity.isFinishing || activity.isDestroyed) return
        val singleItem = items.singleOrNull()
        val dialogBinding = DialogBulkTagBinding.inflate(activity.layoutInflater)
        dialogBinding.tvBulkTagSubtitle.text = if (singleItem != null) {
            "Update category, subject, or tags for \"$titleLabel\""
        } else {
            "Applying to ${items.size} items in \"$titleLabel\""
        }

        if (singleItem != null) {
            val catId = when (singleItem.category) {
                DoubtItem.CATEGORY_SKIPPED_OR -> R.id.chipBulkCatOr
                DoubtItem.CATEGORY_DOUBT -> R.id.chipBulkCatDoubt
                else -> R.id.chipBulkCatNote
            }
            dialogBinding.chipGroupBulkCategory.check(catId)
            dialogBinding.chipBulkCatKeep.visibility = View.GONE

            val subId = when (singleItem.subject) {
                "Math" -> R.id.chipBulkSubMath
                "Science" -> R.id.chipBulkSubScience
                "SST" -> R.id.chipBulkSubSst
                "English" -> R.id.chipBulkSubEnglish
                "Other" -> R.id.chipBulkSubOther
                else -> R.id.chipBulkSubClear
            }
            dialogBinding.chipGroupBulkSubject.check(subId)
            dialogBinding.chipBulkSubKeep.visibility = View.GONE
        }

        val tagsToAdd = mutableListOf<String>()
        wireTagEditor(
            context = activity,
            chipGroupActive = dialogBinding.chipGroupBulkAddTags,
            chipGroupPresets = dialogBinding.chipGroupBulkPresetTags,
            etNewTag = dialogBinding.etBulkNewTag,
            btnAddTag = dialogBinding.btnBulkAddTag,
            activeTags = tagsToAdd
        )

        val existingTags = items.flatMap { it.tags }
            .distinctBy { it.lowercase() }
            .sortedBy { it.lowercase() }
        val tagsToRemove = mutableSetOf<String>()
        val palette = AppThemeManager.palette(activity)
        val chipBg = AppThemeManager.chipBgStateList(palette.primaryContainer, palette.chipBg)
        val chipText = AppThemeManager.chipTextStateList(palette.onPrimaryContainer, palette.textSecondary)
        for (i in 0 until dialogBinding.chipGroupBulkCategory.childCount) {
            (dialogBinding.chipGroupBulkCategory.getChildAt(i) as? Chip)?.apply {
                chipBackgroundColor = chipBg
                setTextColor(chipText)
                checkedIconTint = android.content.res.ColorStateList.valueOf(palette.onPrimaryContainer)
            }
        }
        for (i in 0 until dialogBinding.chipGroupBulkSubject.childCount) {
            (dialogBinding.chipGroupBulkSubject.getChildAt(i) as? Chip)?.apply {
                chipBackgroundColor = chipBg
                setTextColor(chipText)
                checkedIconTint = android.content.res.ColorStateList.valueOf(palette.onPrimaryContainer)
            }
        }
        if (existingTags.isNotEmpty()) {
            dialogBinding.layoutBulkRemoveTags.visibility = View.VISIBLE
            for (tag in existingTags) {
                val chip = Chip(activity).apply {
                    text = tag
                    isCheckable = true
                    chipBackgroundColor = AppThemeManager.chipBgStateList(palette.dangerContainer, palette.chipBg)
                    setTextColor(AppThemeManager.chipTextStateList(palette.danger, palette.textPrimary))
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) tagsToRemove.add(tag) else tagsToRemove.remove(tag)
                    }
                }
                dialogBinding.chipGroupBulkRemoveTags.addView(chip)
            }
        }

        val bulkDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(if (singleItem != null) "Category & Tags" else "Tag / Category All")
            .setView(dialogBinding.root)
            .setPositiveButton("Apply") { _, _ ->
                val pendingTag = dialogBinding.etBulkNewTag.text?.toString().orEmpty()
                val normalizedPending = DoubtItem.normalizeTag(pendingTag)
                val isDuplicatePending = normalizedPending.isNotEmpty() &&
                    tagsToAdd.any { it.equals(normalizedPending, ignoreCase = true) }
                var pendingTagDropped = false
                if (normalizedPending.isNotEmpty() && !isDuplicatePending) {
                    val added = addNormalizedTag(tagsToAdd, normalizedPending)
                    if (!added && nonCopyTagCount(tagsToAdd) >= DoubtItem.MAX_TAGS) {
                        pendingTagDropped = true
                    }
                }
                val newCategory = when (dialogBinding.chipGroupBulkCategory.checkedChipId) {
                    R.id.chipBulkCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                    R.id.chipBulkCatDoubt -> DoubtItem.CATEGORY_DOUBT
                    R.id.chipBulkCatNote -> DoubtItem.CATEGORY_NOTE
                    else -> null
                }
                val newSubject = when (dialogBinding.chipGroupBulkSubject.checkedChipId) {
                    R.id.chipBulkSubMath -> "Math"
                    R.id.chipBulkSubScience -> "Science"
                    R.id.chipBulkSubSst -> "SST"
                    R.id.chipBulkSubEnglish -> "English"
                    R.id.chipBulkSubOther -> "Other"
                    R.id.chipBulkSubClear -> ""
                    else -> null
                }
                val snapshots = items.map { it.copy() }
                val result = repository.bulkUpdateMetaWithStats(
                    ids = items.map { it.id }.toSet(),
                    category = newCategory,
                    subject = newSubject,
                    addTags = tagsToAdd,
                    removeTags = tagsToRemove.toList()
                )
                if (result.updatedCount > 0) {
                    val msg = buildString {
                        append("Updated ${result.updatedCount}")
                        if (result.cappedCount > 0) {
                            append(" • ${result.cappedCount} hit ${DoubtItem.MAX_TAGS}-tag max")
                        }
                        if (pendingTagDropped) {
                            append(" • \"$pendingTag\" skipped")
                        }
                    }
                    showUndoPill(msg) {
                        repository.restoreItemSnapshots(snapshots)
                    }
                } else if (result.cappedCount > 0 || pendingTagDropped) {
                    Toast.makeText(
                        activity,
                        if (pendingTagDropped) {
                            "Skipped \"$pendingTag\" — max ${DoubtItem.MAX_TAGS} tags"
                        } else {
                            "${result.cappedCount} item(s) already at ${DoubtItem.MAX_TAGS}-tag max"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                } else if (repository.isReadOnly || repository.lastWriteError != null) {
                    Toast.makeText(
                        activity,
                        repository.lastWriteError ?: repository.lastLoadError ?: "Could not save changes — storage read-only",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(activity, "No changes made", Toast.LENGTH_SHORT).show()
                }
                onApplied?.invoke()
            }
            .setNegativeButton("Cancel", null)
            .create()
        bulkDialog.setOnShowListener { AppThemeManager.styleAlertDialog(bulkDialog, palette) }
        bulkDialog.show()
    }

    fun showEditDialog(
        activity: AppCompatActivity,
        repository: DoubtRepository,
        dialogThumbExecutor: ExecutorService,
        item: DoubtItem,
        focusDoubtNote: Boolean = false,
        onShare: (DoubtItem) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialogBinding = DialogEditDoubtBinding.inflate(activity.layoutInflater)
        val palette = AppThemeManager.palette(activity)
        val initialTitle = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        dialogBinding.etEditTitle.setText(initialTitle)
        val contentEditor = RichTextEditorController.attach(dialogBinding.etEditContent, palette.isDark)
        val solutionEditor = RichTextEditorController.attach(dialogBinding.etEditSolution, palette.isDark)
        contentEditor.loadMarkup(item.content)
        wireSolutionToggle(dialogBinding, initialSolution = item.solutionText, solutionEditor = solutionEditor)
        wireSymbolsStrip(dialogBinding, contentEditor, solutionEditor)
        dialogBinding.switchEditResolved.isChecked = item.isEffectivelySolved

        val initialCatChip = when (item.category) {
            DoubtItem.CATEGORY_SKIPPED_OR -> R.id.chipEditCatOr
            DoubtItem.CATEGORY_DOUBT -> R.id.chipEditCatDoubt
            else -> R.id.chipEditCatNote
        }
        val preserveCategorySuffix = DoubtItem.hasCategorySuffix(initialTitle) ||
            !item.imagePath.isNullOrBlank() ||
            !item.questionLabel.isNullOrBlank() ||
            DoubtItem.isCaptureLikeLabel(initialTitle)
        dialogBinding.chipGroupEditCategory.check(initialCatChip)

        // Sync trailing "• OR" / "• DOUBT" suffix live when category chip changes (even through NOTE)
        dialogBinding.chipGroupEditCategory.setOnCheckedStateChangeListener { _, checkedIds ->
            val cat = when (checkedIds.firstOrNull()) {
                R.id.chipEditCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                R.id.chipEditCatDoubt -> DoubtItem.CATEGORY_DOUBT
                else -> DoubtItem.CATEGORY_NOTE
            }
            val current = dialogBinding.etEditTitle.text?.toString().orEmpty()
            val synced = DoubtItem.syncCategorySuffix(current, cat, forceAppendForCapture = preserveCategorySuffix)
            if (synced != current) {
                dialogBinding.etEditTitle.setText(synced)
                dialogBinding.etEditTitle.setSelection(synced.length)
            }
        }

        wireSectionAndQNumberBar(dialogBinding)

        val activeTags = item.tags.toMutableList()
        wireTagEditor(
            context = activity,
            chipGroupActive = dialogBinding.chipGroupEditActiveTags,
            chipGroupPresets = dialogBinding.chipGroupEditPresetTags,
            etNewTag = dialogBinding.etEditNewTag,
            btnAddTag = dialogBinding.btnAddEditTag,
            activeTags = activeTags
        )

        var dialogDismissed = false
        var dialogBitmap: Bitmap? = null

        val screenshotPath = item.imagePath?.takeIf { it.isNotBlank() }
        if (screenshotPath != null) {
            dialogBinding.layoutEditScreenshotHeader.visibility = View.VISIBLE
            dialogBinding.tvEditScreenshotLabel.text = initialTitle
            dialogBinding.tilEditContent.hint = "Specific doubt note"
            dialogBinding.ivEditThumbnail.tag = screenshotPath
            dialogBinding.ivEditThumbnail.setImageDrawable(null)
            val thumbFile = File(screenshotPath)
            if (thumbFile.exists()) {
                loadDialogThumbnailAsync(
                    activity = activity,
                    executor = dialogThumbExecutor,
                    path = screenshotPath,
                    target = dialogBinding.ivEditThumbnail,
                    isDismissed = { dialogDismissed },
                    onAttached = { dialogBitmap = it }
                )
            }
            dialogBinding.etEditTitle.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    dialogBinding.tvEditScreenshotLabel.text =
                        s?.toString()?.trim().orEmpty().ifBlank { initialTitle }
                }
            })
        } else {
            dialogBinding.layoutEditScreenshotHeader.visibility = View.GONE
            dialogBinding.tilEditContent.hint = "Doubt details"
        }

        when (item.subject) {
            "Math" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditMath)
            "Science" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditScience)
            "SST" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditSst)
            "English" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditEnglish)
            "Other" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditOther)
            else -> dialogBinding.chipGroupEditSubject.clearCheck()
        }

        val dialogTitle = if (screenshotPath != null) {
            if (item.content.isBlank()) "Add Doubt" else "Edit Doubt"
        } else {
            "View / Edit"
        }

        val chipBg = AppThemeManager.chipBgStateList(palette.primaryContainer, palette.chipBg)
        val chipText = AppThemeManager.chipTextStateList(palette.onPrimaryContainer, palette.textSecondary)
        for (i in 0 until dialogBinding.chipGroupEditCategory.childCount) {
            (dialogBinding.chipGroupEditCategory.getChildAt(i) as? Chip)?.apply {
                chipBackgroundColor = chipBg
                setTextColor(chipText)
                checkedIconTint = android.content.res.ColorStateList.valueOf(palette.onPrimaryContainer)
            }
        }
        for (i in 0 until dialogBinding.chipGroupEditSubject.childCount) {
            (dialogBinding.chipGroupEditSubject.getChildAt(i) as? Chip)?.apply {
                chipBackgroundColor = chipBg
                setTextColor(chipText)
                checkedIconTint = android.content.res.ColorStateList.valueOf(palette.onPrimaryContainer)
            }
        }
        AppThemeManager.applySwitchTint(dialogBinding.switchEditResolved, palette)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(dialogTitle)
            .setView(dialogBinding.root)
            .setPositiveButton("Save", null)
            .setNeutralButton("Share") { _, _ ->
                onShare(repository.getDoubtById(item.id) ?: item)
            }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setCanceledOnTouchOutside(false)

        dialog.setOnDismissListener {
            dialogDismissed = true
            contentEditor.detach()
            solutionEditor.detach()
            dialogBinding.ivEditThumbnail.tag = null
            dialogBinding.ivEditThumbnail.setImageDrawable(null)
            val bm = dialogBitmap
            dialogBitmap = null
            if (bm != null && !bm.isRecycled) {
                bm.recycle()
            }
        }

        val saveAction = {
            val latest = repository.getDoubtById(item.id) ?: item
            val newCategory = when (dialogBinding.chipGroupEditCategory.checkedChipId) {
                R.id.chipEditCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                R.id.chipEditCatDoubt -> DoubtItem.CATEGORY_DOUBT
                else -> DoubtItem.CATEGORY_NOTE
            }
            val rawTitle = dialogBinding.etEditTitle.text?.toString()?.trim().orEmpty()
                .ifEmpty { initialTitle }
            val newTitle = DoubtItem.syncCategorySuffix(
                rawTitle,
                newCategory,
                forceAppendForCapture = preserveCategorySuffix
            )
            val newContent = contentEditor.exportMarkup().trim()
            val newSolutionText = solutionEditor.exportMarkup().trim()
            val newSubject = when (dialogBinding.chipGroupEditSubject.checkedChipId) {
                R.id.chipEditMath -> "Math"
                R.id.chipEditScience -> "Science"
                R.id.chipEditSst -> "SST"
                R.id.chipEditEnglish -> "English"
                R.id.chipEditOther -> "Other"
                else -> ""
            }
            val pendingTag = dialogBinding.etEditNewTag.text?.toString().orEmpty()
            val normalizedPending = DoubtItem.normalizeTag(pendingTag)
            val isDuplicatePending = normalizedPending.isNotEmpty() &&
                activeTags.any { it.equals(normalizedPending, ignoreCase = true) }
            if (normalizedPending.isNotEmpty() && !isDuplicatePending &&
                !addNormalizedTag(activeTags, normalizedPending) &&
                nonCopyTagCount(activeTags) >= DoubtItem.MAX_TAGS
            ) {
                Toast.makeText(
                    activity,
                    "Skipped \"$pendingTag\" — max ${DoubtItem.MAX_TAGS} tags",
                    Toast.LENGTH_SHORT
                ).show()
            }
            val solved = dialogBinding.switchEditResolved.isChecked
            val updatedOk = repository.updateDoubt(
                latest.copy(
                    title = newTitle,
                    questionLabel = if (latest.questionLabel != null || !latest.imagePath.isNullOrBlank()) newTitle else null,
                    content = newContent,
                    solutionText = newSolutionText,
                    subject = newSubject,
                    category = newCategory,
                    tags = DoubtItem.normalizeTags(activeTags),
                    resolved = solved,
                    isSolved = solved
                )
            )
            if (!updatedOk) {
                Toast.makeText(
                    activity,
                    repository.lastWriteError ?: "Could not save changes — storage read-only",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                dialog.dismiss()
            }
        }

        if (focusDoubtNote) {
            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            dialog.setOnShowListener {
                AppThemeManager.styleAlertDialog(dialog, palette)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { saveAction() }
                dialogBinding.etEditContent.requestFocus()
                dialogBinding.etEditContent.setSelection(dialogBinding.etEditContent.text?.length ?: 0)
                dialogBinding.etEditContent.post {
                    if (!dialogDismissed && !activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.showSoftInput(dialogBinding.etEditContent, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }
        } else {
            dialog.setOnShowListener {
                AppThemeManager.styleAlertDialog(dialog, palette)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { saveAction() }
            }
        }

        dialog.show()
    }

    fun confirmDelete(
        context: Context,
        repository: DoubtRepository,
        item: DoubtItem
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val displayTitle = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Move \"$displayTitle\" to Trash?")
                .setMessage("You can restore it or delete it permanently from Settings → Trash Bin.")
                .setPositiveButton("Move to Trash") { _, _ ->
                    if (repository.softDeleteDoubt(item.id) == null) {
                        Toast.makeText(
                            context,
                            repository.lastWriteError ?: "Could not move item to Trash",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton("Cancel", null),
            AppThemeManager.palette(context)
        )
    }

    private fun wireSymbolsStrip(
        dialogBinding: DialogEditDoubtBinding,
        contentEditor: RichTextEditorController,
        solutionEditor: RichTextEditorController
    ) {
        val syncListener: (com.romit.doubtbubble.model.RichTextDocument.ActiveStyle) -> Unit = {
            dialogBinding.symbolsStripEdit.refreshActiveStates()
        }
        contentEditor.setActiveStyleListener(syncListener)
        solutionEditor.setActiveStyleListener(syncListener)

        dialogBinding.symbolsStripEdit.setTargetProvider {
            when {
                dialogBinding.etEditSolution.hasFocus() -> dialogBinding.etEditSolution
                dialogBinding.etEditContent.hasFocus() -> dialogBinding.etEditContent
                dialogBinding.tilEditSolution.visibility == View.VISIBLE &&
                    dialogBinding.etEditSolution.isFocused -> dialogBinding.etEditSolution
                else -> dialogBinding.etEditContent
            }
        }
        dialogBinding.etEditContent.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) dialogBinding.symbolsStripEdit.refreshActiveStates()
        }
        dialogBinding.etEditSolution.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) dialogBinding.symbolsStripEdit.refreshActiveStates()
        }
    }

    private fun wireSolutionToggle(
        dialogBinding: DialogEditDoubtBinding,
        initialSolution: String,
        solutionEditor: RichTextEditorController
    ) {
        val cleanInitial = initialSolution.trim()
        solutionEditor.loadMarkup(cleanInitial)
        var isExpanded = cleanInitial.isNotEmpty()

        val updateBadge: (String) -> Unit = { text ->
            val hasText = text.trim().isNotEmpty()
            val badgePalette = AppThemeManager.palette(dialogBinding.root.context)
            dialogBinding.tvEditSolutionBadge.text = if (hasText) "Added" else "Optional"
            dialogBinding.tvEditSolutionBadge.setTextColor(
                if (hasText) badgePalette.noteText else badgePalette.textTertiary
            )
        }
        updateBadge(cleanInitial)
        dialogBinding.tilEditSolution.visibility = if (isExpanded) View.VISIBLE else View.GONE
        dialogBinding.ivEditSolutionChevron.rotation = if (isExpanded) 180f else 0f

        dialogBinding.etEditSolution.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateBadge(s?.toString().orEmpty())
            }
        })

        dialogBinding.layoutToggleEditSolution.setOnClickListener {
            isExpanded = !isExpanded
            dialogBinding.tilEditSolution.visibility = if (isExpanded) View.VISIBLE else View.GONE
            MotionTokens.springRotate(dialogBinding.ivEditSolutionChevron, if (isExpanded) 180f else 0f)
            if (isExpanded) {
                MotionTokens.popView(dialogBinding.tilEditSolution, 0.96f)
            }
        }
    }

    private fun wireSectionAndQNumberBar(dialogBinding: DialogEditDoubtBinding) {
        val secRegex = Regex("\\bSec\\s+[A-D]\\b", RegexOption.IGNORE_CASE)
        // Replace only explicit Q# tokens so capture IDs like "#03" are preserved!
        val qRegex = Regex("\\bQ\\s*\\d+\\b", RegexOption.IGNORE_CASE)
        val trailingCatRegex = Regex("(\\s*•\\s*(?:OR|DOUBT|NOTE)\\s*)$", RegexOption.IGNORE_CASE)

        val applySection: (String) -> Unit = { secLabel ->
            val current = dialogBinding.etEditTitle.text?.toString().orEmpty().trim()
            val next = if (secRegex.containsMatchIn(current)) {
                current.replaceFirst(secRegex, secLabel)
            } else {
                val trailingMatch = trailingCatRegex.find(current)
                if (trailingMatch != null) {
                    val head = current.removeSuffix(trailingMatch.value).trim()
                    if (head.isEmpty()) "$secLabel${trailingMatch.value}" else "$head • $secLabel${trailingMatch.value}"
                } else if (current.isEmpty()) {
                    secLabel
                } else {
                    "$secLabel • $current"
                }
            }
            dialogBinding.etEditTitle.setText(next)
            dialogBinding.etEditTitle.setSelection(next.length)
        }

        dialogBinding.chipEditSecA.setOnClickListener { applySection("Sec A") }
        dialogBinding.chipEditSecB.setOnClickListener { applySection("Sec B") }
        dialogBinding.chipEditSecC.setOnClickListener { applySection("Sec C") }
        dialogBinding.chipEditSecD.setOnClickListener { applySection("Sec D") }

        val applyQNumber: () -> Unit = {
            val digits = dialogBinding.etEditQNumber.text?.toString()?.trim().orEmpty()
            if (digits.isNotEmpty()) {
                val qToken = "Q$digits"
                val current = dialogBinding.etEditTitle.text?.toString().orEmpty().trim()
                val next = if (qRegex.containsMatchIn(current)) {
                    current.replaceFirst(qRegex, qToken)
                } else {
                    val trailingMatch = trailingCatRegex.find(current)
                    if (trailingMatch != null) {
                        val head = current.removeSuffix(trailingMatch.value).trim()
                        if (head.isEmpty()) "$qToken${trailingMatch.value}" else "$head • $qToken${trailingMatch.value}"
                    } else if (current.isEmpty()) {
                        qToken
                    } else {
                        "$current • $qToken"
                    }
                }
                dialogBinding.etEditTitle.setText(next)
                dialogBinding.etEditTitle.setSelection(next.length)
                dialogBinding.etEditQNumber.setText("")
            }
        }
        dialogBinding.btnApplyEditQNumber.setOnClickListener { applyQNumber() }
        dialogBinding.etEditQNumber.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyQNumber()
                true
            } else {
                false
            }
        }
    }

    private fun wireTagEditor(
        context: Context,
        chipGroupActive: ChipGroup,
        chipGroupPresets: ChipGroup,
        etNewTag: TextInputEditText,
        btnAddTag: View,
        activeTags: MutableList<String>
    ) {
        val p = AppThemeManager.palette(context)
        val presetChips = mutableListOf<Pair<String, Chip>>()
        val syncPresetHighlight = {
            for ((preset, chip) in presetChips) {
                val isActive = activeTags.any { it.equals(preset, ignoreCase = true) }
                if (isActive) {
                    chip.chipBackgroundColor = android.content.res.ColorStateList.valueOf(p.primaryContainer)
                    chip.setTextColor(p.onPrimaryContainer)
                    chip.setChipIconResource(R.drawable.ic_check)
                    chip.isChipIconVisible = true
                    chip.chipIconTint = android.content.res.ColorStateList.valueOf(p.onPrimaryContainer)
                } else {
                    chip.chipBackgroundColor = android.content.res.ColorStateList.valueOf(p.chipBg)
                    chip.setTextColor(p.textPrimary)
                    chip.isChipIconVisible = false
                }
            }
        }

        lateinit var renderActive: () -> Unit
        renderActive = {
            chipGroupActive.removeAllViews()
            for (tag in activeTags) {
                val chip = Chip(context).apply {
                    text = tag
                    isCloseIconVisible = true
                    chipBackgroundColor = android.content.res.ColorStateList.valueOf(p.primaryContainer)
                    setTextColor(p.onPrimaryContainer)
                    closeIconTint = android.content.res.ColorStateList.valueOf(p.onPrimaryContainer)
                    setOnCloseIconClickListener {
                        activeTags.removeAll { it.equals(tag, ignoreCase = true) }
                        renderActive()
                    }
                }
                chipGroupActive.addView(chip)
            }
            syncPresetHighlight()
        }

        val submitNewTag: () -> Unit = {
            val raw = etNewTag.text?.toString().orEmpty()
            if (raw.isNotBlank()) {
                val added = addNormalizedTag(activeTags, raw)
                if (added) {
                    etNewTag.setText("")
                    renderActive()
                } else if (nonCopyTagCount(activeTags) >= DoubtItem.MAX_TAGS) {
                    Toast.makeText(context, "Up to ${DoubtItem.MAX_TAGS} tags per item", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnAddTag.setOnClickListener { submitNewTag() }
        etNewTag.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitNewTag()
                true
            } else {
                false
            }
        }

        chipGroupPresets.removeAllViews()
        for (preset in DoubtItem.PRESET_TAGS) {
            val chip = Chip(context).apply {
                text = preset
                isCheckable = false
                setOnClickListener {
                    val exists = activeTags.any { it.equals(preset, ignoreCase = true) }
                    if (exists) {
                        activeTags.removeAll { it.equals(preset, ignoreCase = true) }
                    } else if (!addNormalizedTag(activeTags, preset)) {
                        Toast.makeText(
                            context,
                            "Up to ${DoubtItem.MAX_TAGS} tags per item",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    renderActive()
                    MotionTokens.popView(this, 0.92f)
                }
            }
            presetChips.add(preset to chip)
            chipGroupPresets.addView(chip)
        }
        renderActive()
    }

    private fun nonCopyTagCount(tags: Collection<String>): Int =
        tags.count { !it.equals(DoubtItem.TAG_COPY, ignoreCase = true) }

    private fun addNormalizedTag(target: MutableList<String>, raw: String): Boolean {
        val clean = DoubtItem.normalizeTag(raw)
        if (clean.isEmpty()) return false
        if (target.any { it.equals(clean, ignoreCase = true) }) return false
        if (!clean.equals(DoubtItem.TAG_COPY, ignoreCase = true) && nonCopyTagCount(target) >= DoubtItem.MAX_TAGS) {
            return false
        }
        target.add(clean)
        return true
    }

    private fun loadDialogThumbnailAsync(
        activity: AppCompatActivity,
        executor: ExecutorService,
        path: String,
        target: ImageView,
        isDismissed: () -> Boolean,
        onAttached: (Bitmap) -> Unit
    ) {
        if (executor.isShutdown) return
        try {
            executor.execute {
                val bitmap = decodeDialogThumbnail(path) ?: return@execute
                if (activity.isFinishing || activity.isDestroyed || isDismissed()) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    return@execute
                }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || isDismissed() || target.tag != path) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    } else if (!bitmap.isRecycled) {
                        onAttached(bitmap)
                        target.setImageBitmap(bitmap)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun decodeDialogThumbnail(path: String): Bitmap? =
        ImageDecodeHelper.decodeSampledBitmap(
            file = File(path),
            maxWidthPx = 320,
            maxHeightPx = 320,
            preferredConfig = Bitmap.Config.RGB_565
        )
}
