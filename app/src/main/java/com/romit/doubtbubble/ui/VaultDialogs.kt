package com.romit.doubtbubble.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.databinding.DialogAddVaultNoteBinding
import com.romit.doubtbubble.databinding.DialogMultiImageImportBinding
import com.romit.doubtbubble.databinding.DialogSaveToVaultBinding
import com.romit.doubtbubble.databinding.DialogVaultFolderBinding
import com.romit.doubtbubble.databinding.ItemVaultPickerRowBinding
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.model.VaultChapter
import com.romit.doubtbubble.model.VaultSubject

object VaultDialogs {

    fun showCreateOrRenameSubjectDialog(
        context: Context,
        vaultRepo: VaultRepository,
        existing: VaultSubject? = null,
        onSaved: (VaultSubject) -> Unit
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val binding = DialogVaultFolderBinding.inflate(LayoutInflater.from(context))
        binding.tilFolderName.hint = "Subject name (e.g. Maths)"
        binding.etFolderName.setText(existing?.name.orEmpty())
        binding.etFolderName.setSelection(existing?.name?.length ?: 0)

        var selectedColor = existing?.colorHex ?: VaultRepository.SUBJECT_COLORS.first()
        val density = context.resources.displayMetrics.density
        val palette = AppThemeManager.palette(context)

        // Quick-add suggestion chips when creating a new subject
        if (existing == null) {
            binding.layoutQuickSuggestions.visibility = View.VISIBLE
            for (preset in VaultRepository.QUICK_ADD_SUBJECTS) {
                val chip = Chip(context).apply {
                    text = preset
                    isClickable = true
                    isCheckable = false
                    chipBackgroundColor = ColorStateList.valueOf(palette.chipBg)
                    setTextColor(palette.textPrimary)
                    setOnClickListener {
                        binding.etFolderName.setText(preset)
                        binding.etFolderName.setSelection(preset.length)
                        binding.tilFolderName.error = null
                        MotionTokens.popView(this, 0.92f)
                    }
                }
                binding.chipGroupQuickSubjects.addView(chip)
            }
        }

        // Accent color dots
        binding.layoutAccentColors.visibility = View.VISIBLE
        val dotViews = mutableListOf<Pair<String, View>>()
        val renderDots = {
            for ((hex, dot) in dotViews) {
                val isSelected = hex.equals(selectedColor, ignoreCase = true)
                val drawable = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(parseColorSafe(hex, Color.parseColor("#76A9FA")))
                    if (isSelected) {
                        setStroke(
                            (3f * density).toInt(),
                            palette.textPrimary
                        )
                    }
                }
                dot.background = drawable
                val scale = if (isSelected) 1.15f else 1.0f
                dot.scaleX = scale
                dot.scaleY = scale
            }
        }

        for (hex in VaultRepository.SUBJECT_COLORS) {
            val touchSize = (48f * density).toInt()
            val dotSize = (28f * density).toInt()
            val dot = View(context).apply {
                layoutParams = FrameLayout.LayoutParams(dotSize, dotSize, Gravity.CENTER)
            }
            val wrapper = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(touchSize, touchSize)
                isClickable = true
                isFocusable = true
                contentDescription = "Color $hex"
                addView(dot)
                setOnClickListener {
                    selectedColor = hex
                    renderDots()
                    MotionTokens.popView(dot, 0.85f)
                }
            }
            dotViews.add(hex to dot)
            binding.rowColorDots.addView(wrapper)
        }
        renderDots()

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "New Subject" else "Edit Subject")
            .setView(binding.root)
            .setPositiveButton(if (existing == null) "Create" else "Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            AppThemeManager.styleAlertDialog(dialog, palette)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawName = binding.etFolderName.text?.toString().orEmpty()
                val clean = VaultRepository.sanitizeName(rawName)
                if (clean.isEmpty()) {
                    binding.tilFolderName.error = "Enter a subject name"
                    Toast.makeText(context, "Enter a subject name", Toast.LENGTH_SHORT).show()
                    binding.etFolderName.requestFocus()
                    return@setOnClickListener
                }
                binding.tilFolderName.error = null
                if (vaultRepo.isReadOnly) {
                    Toast.makeText(context, "Vault storage is read-only — cannot save", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (existing == null) {
                    val dupe = vaultRepo.findSubjectByName(clean)
                    if (dupe != null) {
                        Toast.makeText(context, "\"${dupe.name}\" already exists", Toast.LENGTH_SHORT).show()
                        onSaved(dupe)
                    } else {
                        try {
                            val created = vaultRepo.addSubject(clean, selectedColor)
                            onSaved(created)
                        } catch (e: Exception) {
                            Toast.makeText(context, e.message ?: "Could not save subject", Toast.LENGTH_LONG).show()
                            return@setOnClickListener
                        }
                    }
                } else {
                    if (!vaultRepo.renameSubject(existing.id, clean, selectedColor) && vaultRepo.lastWriteError != null) {
                        Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not save subject", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    onSaved(existing.copy(name = clean, colorHex = selectedColor))
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun showCreateOrRenameChapterDialog(
        context: Context,
        vaultRepo: VaultRepository,
        subjectId: String,
        parentChapterId: String? = null,
        existing: VaultChapter? = null,
        onSaved: (VaultChapter) -> Unit
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val binding = DialogVaultFolderBinding.inflate(LayoutInflater.from(context))
        val palette = AppThemeManager.palette(context)
        val effectiveParent = if (existing != null) existing.parentChapterId else parentChapterId
        binding.tilFolderName.hint = when {
            existing != null -> "Folder name"
            effectiveParent != null -> "Subfolder name (e.g. MCQ)"
            else -> "Folder name (e.g. Real Numbers)"
        }
        binding.etFolderName.setText(existing?.name.orEmpty())
        binding.etFolderName.setSelection(existing?.name?.length ?: 0)

        val title = when {
            existing != null -> "Rename Folder"
            effectiveParent != null -> "New Subfolder"
            else -> "New Folder"
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(binding.root)
            .setPositiveButton(if (existing == null) "Create" else "Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            AppThemeManager.styleAlertDialog(dialog, palette)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawName = binding.etFolderName.text?.toString().orEmpty()
                val clean = VaultRepository.sanitizeName(rawName)
                if (clean.isEmpty()) {
                    binding.tilFolderName.error = "Enter a folder name"
                    Toast.makeText(context, "Enter a folder name", Toast.LENGTH_SHORT).show()
                    binding.etFolderName.requestFocus()
                    return@setOnClickListener
                }
                binding.tilFolderName.error = null
                if (vaultRepo.isReadOnly) {
                    Toast.makeText(context, "Vault storage is read-only — cannot save", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (existing == null) {
                    val dupe = vaultRepo.findChildChapterByName(subjectId, effectiveParent, clean)
                    if (dupe != null) {
                        Toast.makeText(context, "\"${dupe.name}\" already exists here", Toast.LENGTH_SHORT).show()
                        onSaved(dupe)
                    } else {
                        try {
                            onSaved(vaultRepo.addChapter(subjectId, clean, effectiveParent))
                        } catch (e: Exception) {
                            Toast.makeText(context, e.message ?: "Could not save folder", Toast.LENGTH_LONG).show()
                            return@setOnClickListener
                        }
                    }
                } else {
                    if (!vaultRepo.renameChapter(existing.id, clean) && vaultRepo.lastWriteError != null) {
                        Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not save folder", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    onSaved(existing.copy(name = clean))
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun showDeleteSubjectDialog(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        subject: VaultSubject,
        onDeleted: () -> Unit
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val palette = AppThemeManager.palette(context)
        val (_, total) = doubtRepo.getSubjectStats(subject.id)
        val trashedCount = doubtRepo.countTrashedBySubject(subject.id)
        val trashedNote = when (trashedCount) {
            0 -> ""
            1 -> "\n1 trashed item will be unvaulted and kept safely in Trash."
            else -> "\n$trashedCount trashed items will be unvaulted and kept safely in Trash."
        }
        if (total == 0) {
            AppThemeManager.showStyledDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle("Delete \"${subject.name}\"?")
                    .setMessage("This subject and its chapters will be removed.$trashedNote")
                    .setPositiveButton("Delete") { _, _ ->
                        if (vaultRepo.isReadOnly || doubtRepo.isReadOnly) {
                            Toast.makeText(context, "Storage is read-only — cannot delete", Toast.LENGTH_LONG).show()
                            return@setPositiveButton
                        }
                        if (trashedCount > 0) {
                            doubtRepo.unvaultBySubject(subject.id)
                            if (doubtRepo.lastWriteError != null) {
                                Toast.makeText(context, doubtRepo.lastWriteError ?: "Could not update trashed items", Toast.LENGTH_LONG).show()
                                return@setPositiveButton
                            }
                        }
                        vaultRepo.deleteSubject(subject.id)
                        if (vaultRepo.lastWriteError != null) {
                            Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not delete subject", Toast.LENGTH_LONG).show()
                            return@setPositiveButton
                        }
                        onDeleted()
                    }
                    .setNegativeButton("Cancel", null),
                palette
            )
            return
        }

        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Delete \"${subject.name}\"?")
                .setMessage("This subject contains $total saved item(s). Keep them safely in Recent or delete them permanently?$trashedNote")
                .setPositiveButton("Keep in Recent") { _, _ ->
                    if (vaultRepo.isReadOnly || doubtRepo.isReadOnly) {
                        Toast.makeText(context, "Storage is read-only — cannot delete", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    doubtRepo.unvaultBySubject(subject.id)
                    if (doubtRepo.lastWriteError != null) {
                        Toast.makeText(context, doubtRepo.lastWriteError ?: "Could not unvault items", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    vaultRepo.deleteSubject(subject.id)
                    if (vaultRepo.lastWriteError != null) {
                        Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not delete subject", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    Toast.makeText(context, "Removed folder • items kept in Recent", Toast.LENGTH_SHORT).show()
                    onDeleted()
                }
                .setNeutralButton("Delete All") { _, _ ->
                    if (vaultRepo.isReadOnly || doubtRepo.isReadOnly) {
                        Toast.makeText(context, "Storage is read-only — cannot delete", Toast.LENGTH_LONG).show()
                        return@setNeutralButton
                    }
                    doubtRepo.deleteItemsBySubject(subject.id)
                    if (doubtRepo.lastWriteError != null) {
                        Toast.makeText(context, doubtRepo.lastWriteError ?: "Could not delete items", Toast.LENGTH_LONG).show()
                        return@setNeutralButton
                    }
                    vaultRepo.deleteSubject(subject.id)
                    if (vaultRepo.lastWriteError != null) {
                        Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not delete subject", Toast.LENGTH_LONG).show()
                        return@setNeutralButton
                    }
                    val suffix = if (trashedCount > 0) " ($trashedCount kept in Trash)" else ""
                    Toast.makeText(context, "Deleted subject and $total item(s)$suffix", Toast.LENGTH_SHORT).show()
                    onDeleted()
                }
                .setNegativeButton("Cancel", null),
            palette
        )
    }

    fun showDeleteChapterDialog(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        chapter: VaultChapter,
        onDeleted: () -> Unit
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val subtreeIds = vaultRepo.getDescendantChapterIds(chapter.id, includeSelf = true)
        val subfolderCount = (subtreeIds.size - 1).coerceAtLeast(0)
        val (_, total) = doubtRepo.getFolderSubtreeStats(subtreeIds)
        val trashedCount = doubtRepo.countTrashedByChapters(subtreeIds)
        val trashedNote = when (trashedCount) {
            0 -> ""
            1 -> "\n1 trashed item will be unvaulted and kept safely in Trash."
            else -> "\n$trashedCount trashed items will be unvaulted and kept safely in Trash."
        }
        val subfolderNote = when (subfolderCount) {
            0 -> ""
            1 -> "1 subfolder and "
            else -> "$subfolderCount subfolders and "
        }
        val palette = AppThemeManager.palette(context)
        if (total == 0) {
            val emptyMsg = (if (subfolderCount > 0) {
                "This folder and its $subfolderCount subfolder(s) will be removed."
            } else {
                "This empty folder will be removed."
            }) + trashedNote
            AppThemeManager.showStyledDialog(
                MaterialAlertDialogBuilder(context)
                    .setTitle("Delete \"${chapter.name}\"?")
                    .setMessage(emptyMsg)
                    .setPositiveButton("Delete") { _, _ ->
                        if (vaultRepo.isReadOnly || doubtRepo.isReadOnly) {
                            Toast.makeText(context, "Storage is read-only — cannot delete", Toast.LENGTH_LONG).show()
                            return@setPositiveButton
                        }
                        if (trashedCount > 0) {
                            doubtRepo.unvaultByChapters(subtreeIds)
                            if (doubtRepo.lastWriteError != null) {
                                Toast.makeText(context, doubtRepo.lastWriteError ?: "Could not update trashed items", Toast.LENGTH_LONG).show()
                                return@setPositiveButton
                            }
                        }
                        vaultRepo.deleteFolderSubtree(chapter.id)
                        if (vaultRepo.lastWriteError != null) {
                            Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not delete folder", Toast.LENGTH_LONG).show()
                            return@setPositiveButton
                        }
                        onDeleted()
                    }
                    .setNegativeButton("Cancel", null),
                palette
            )
            return
        }

        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Delete \"${chapter.name}\"?")
                .setMessage("This folder contains $subfolderNote$total saved item(s). Keep them safely in Recent or delete them permanently?$trashedNote")
                .setPositiveButton("Keep in Recent") { _, _ ->
                    if (vaultRepo.isReadOnly || doubtRepo.isReadOnly) {
                        Toast.makeText(context, "Storage is read-only — cannot delete", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    doubtRepo.unvaultByChapters(subtreeIds)
                    if (doubtRepo.lastWriteError != null) {
                        Toast.makeText(context, doubtRepo.lastWriteError ?: "Could not unvault items", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    vaultRepo.deleteFolderSubtree(chapter.id)
                    if (vaultRepo.lastWriteError != null) {
                        Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not delete folder", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    Toast.makeText(context, "Removed folder • items kept in Recent", Toast.LENGTH_SHORT).show()
                    onDeleted()
                }
                .setNeutralButton("Delete All") { _, _ ->
                    if (vaultRepo.isReadOnly || doubtRepo.isReadOnly) {
                        Toast.makeText(context, "Storage is read-only — cannot delete", Toast.LENGTH_LONG).show()
                        return@setNeutralButton
                    }
                    doubtRepo.deleteItemsByChapters(subtreeIds)
                    if (doubtRepo.lastWriteError != null) {
                        Toast.makeText(context, doubtRepo.lastWriteError ?: "Could not delete items", Toast.LENGTH_LONG).show()
                        return@setNeutralButton
                    }
                    vaultRepo.deleteFolderSubtree(chapter.id)
                    if (vaultRepo.lastWriteError != null) {
                        Toast.makeText(context, vaultRepo.lastWriteError ?: "Could not delete folder", Toast.LENGTH_LONG).show()
                        return@setNeutralButton
                    }
                    val suffix = if (trashedCount > 0) " ($trashedCount kept in Trash)" else ""
                    Toast.makeText(context, "Deleted folder and $total item(s)$suffix", Toast.LENGTH_SHORT).show()
                    onDeleted()
                }
                .setNegativeButton("Cancel", null),
            palette
        )
    }

    fun showAddVaultNoteDialog(
        context: Context,
        doubtRepo: DoubtRepository,
        subject: VaultSubject,
        chapter: VaultChapter?,
        breadcrumbPath: String? = null
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val targetLabel = chapter?.name ?: subject.name
        val destPath = breadcrumbPath?.takeIf { it.isNotBlank() }
            ?: if (chapter != null) "${subject.name} → ${chapter.name}" else subject.name
        val binding = DialogAddVaultNoteBinding.inflate(LayoutInflater.from(context))
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Add Note • $targetLabel")
            .setView(binding.root)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        dialog.setOnShowListener {
            AppThemeManager.styleAlertDialog(dialog, AppThemeManager.palette(context))
            val contentLayout = binding.etVaultNoteContent.parent?.parent as? com.google.android.material.textfield.TextInputLayout
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val title = binding.etVaultNoteTitle.text?.toString().orEmpty()
                val content = binding.etVaultNoteContent.text?.toString().orEmpty()
                if (title.isBlank() && content.isBlank()) {
                    contentLayout?.error = "Enter a title or note first"
                    Toast.makeText(context, "Enter a title or note first", Toast.LENGTH_SHORT).show()
                    binding.etVaultNoteContent.requestFocus()
                    return@setOnClickListener
                }
                contentLayout?.error = null
                val addRes = doubtRepo.addVaultNote(
                    rawTitle = title,
                    content = content,
                    subjectId = subject.id,
                    chapterId = chapter?.id,
                    subjectName = subject.name
                )
                if (!addRes.persisted) {
                    Toast.makeText(
                        context,
                        doubtRepo.lastWriteError ?: "Could not save note — storage read-only",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                Toast.makeText(context, "Saved to $destPath", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            binding.etVaultNoteContent.requestFocus()
            binding.etVaultNoteContent.post {
                val dead = context is android.app.Activity && (context.isFinishing || context.isDestroyed)
                if (!dead && dialog.isShowing) {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(binding.etVaultNoteContent, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        dialog.show()
    }

    /**
     * Multi-image import confirmation dialog:
     * Shows ONLY target folder confirmation and tag selector/input (no doubt/note text field).
     * Never creates tag-based subfolders automatically.
     */
    fun showMultiImageImportDialog(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        imageCount: Int,
        initialDestinationLabel: String,
        allowChangeVaultFolder: Boolean,
        initialVaultSubject: VaultSubject? = null,
        initialVaultChapter: VaultChapter? = null,
        onConfirm: (tags: List<String>, selectedSubject: VaultSubject?, selectedChapter: VaultChapter?) -> Unit
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) return
        val binding = DialogMultiImageImportBinding.inflate(LayoutInflater.from(context))
        var chosenSubject = initialVaultSubject
        var chosenChapter = initialVaultChapter

        val updateDestinationText = {
            val dest = if (allowChangeVaultFolder && chosenSubject != null) {
                vaultRepo.formatBreadcrumbPath(chosenSubject?.id, chosenChapter?.id)
                    .ifBlank { initialDestinationLabel }
            } else {
                initialDestinationLabel
            }
            binding.tvMultiImportDestination.text = dest
        }
        updateDestinationText()
        binding.tvMultiImportHint.text =
            "All $imageCount images will be saved directly inside this folder with the selected tags. No subfolder will be created."

        if (allowChangeVaultFolder && chosenSubject != null) {
            binding.btnMultiImportChangeFolder.visibility = View.VISIBLE
            binding.btnMultiImportChangeFolder.setOnClickListener {
                showVaultFolderTargetPicker(context, vaultRepo) { sub, ch ->
                    chosenSubject = sub
                    chosenChapter = ch
                    updateDestinationText()
                }
            }
        } else {
            binding.btnMultiImportChangeFolder.visibility = View.GONE
        }

        val activeTags = mutableListOf<String>()
        val availableTags = doubtRepo.getAllAvailableTags()
        val p = AppThemeManager.palette(context)
        val suggestionChips = mutableListOf<Pair<String, Chip>>()

        val syncSuggestionHighlight = {
            for ((tagName, chip) in suggestionChips) {
                val isActive = activeTags.any { it.equals(tagName, ignoreCase = true) }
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

        lateinit var renderActiveTags: () -> Unit
        renderActiveTags = {
            binding.chipGroupMultiActiveTags.removeAllViews()
            for (tag in activeTags) {
                val chip = Chip(context).apply {
                    text = tag
                    isCloseIconVisible = true
                    chipBackgroundColor = android.content.res.ColorStateList.valueOf(p.primaryContainer)
                    setTextColor(p.onPrimaryContainer)
                    closeIconTint = android.content.res.ColorStateList.valueOf(p.onPrimaryContainer)
                    setOnCloseIconClickListener {
                        activeTags.removeAll { it.equals(tag, ignoreCase = true) }
                        renderActiveTags()
                    }
                }
                binding.chipGroupMultiActiveTags.addView(chip)
            }
            syncSuggestionHighlight()
        }

        val addNormalized: (String) -> Boolean = { raw ->
            val clean = DoubtItem.normalizeTag(raw)
            when {
                clean.isEmpty() -> false
                activeTags.any { it.equals(clean, ignoreCase = true) } -> false
                activeTags.size >= DoubtItem.MAX_TAGS -> false
                else -> {
                    activeTags.add(clean)
                    true
                }
            }
        }

        val submitCustomTag = {
            val raw = binding.etMultiNewTag.text?.toString().orEmpty()
            if (raw.isNotBlank()) {
                if (addNormalized(raw)) {
                    binding.etMultiNewTag.setText("")
                    renderActiveTags()
                } else if (activeTags.size >= DoubtItem.MAX_TAGS) {
                    Toast.makeText(context, "Up to ${DoubtItem.MAX_TAGS} tags per image", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnMultiAddTag.setOnClickListener { submitCustomTag() }
        binding.etMultiNewTag.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitCustomTag()
                true
            } else {
                false
            }
        }

        for (tagName in availableTags) {
            val chip = Chip(context).apply {
                text = tagName
                isCheckable = false
                setOnClickListener {
                    if (activeTags.any { it.equals(tagName, ignoreCase = true) }) {
                        activeTags.removeAll { it.equals(tagName, ignoreCase = true) }
                    } else if (!addNormalized(tagName)) {
                        Toast.makeText(context, "Up to ${DoubtItem.MAX_TAGS} tags per image", Toast.LENGTH_SHORT).show()
                    }
                    renderActiveTags()
                    MotionTokens.popView(this, 0.92f)
                }
            }
            suggestionChips.add(tagName to chip)
            binding.chipGroupMultiPresetTags.addView(chip)
        }
        renderActiveTags()

        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Import $imageCount Images")
                .setView(binding.root)
                .setPositiveButton("Import ($imageCount)") { _, _ ->
                    val pending = binding.etMultiNewTag.text?.toString().orEmpty()
                    val normalizedPending = DoubtItem.normalizeTag(pending)
                    if (normalizedPending.isNotEmpty() &&
                        activeTags.none { it.equals(normalizedPending, ignoreCase = true) }
                    ) {
                        addNormalized(normalizedPending)
                    }
                    onConfirm(DoubtItem.normalizeTags(activeTags), chosenSubject, chosenChapter)
                }
                .setNegativeButton("Cancel", null),
            AppThemeManager.palette(context)
        )
    }

    private sealed class PickerRow {
        data class LastUsedHeader(
            val subject: VaultSubject,
            val chapter: VaultChapter?,
            val breadcrumb: String
        ) : PickerRow()

        data class SubjectHeader(val subject: VaultSubject) : PickerRow()

        data class ChapterChoice(
            val subject: VaultSubject,
            val chapter: VaultChapter,
            val depth: Int,
            val isLastUsed: Boolean
        ) : PickerRow()
    }

    /**
     * Reusable 1-tap bottom sheet to file one or more DoubtItems into any Subject or nested Folder.
     * Supports unlimited nesting depth, inline + Subject, + Folder, and + Subfolder creation.
     */
    fun showSaveToVaultPicker(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        item: DoubtItem,
        onFiled: ((VaultSubject, VaultChapter?) -> Unit)? = null,
        onDismissed: (() -> Unit)? = null
    ) {
        showSaveToVaultPickerForItems(
            context = context,
            vaultRepo = vaultRepo,
            doubtRepo = doubtRepo,
            items = listOf(item),
            pickerTitle = null,
            onFiled = onFiled,
            onDismissed = onDismissed
        )
    }

    fun showSaveToVaultPickerForItems(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        items: List<DoubtItem>,
        pickerTitle: String? = null,
        onFiled: ((VaultSubject, VaultChapter?) -> Unit)? = null,
        onDismissed: (() -> Unit)? = null
    ) {
        if (items.isEmpty()) {
            onDismissed?.invoke()
            return
        }
        val itemIds = items.map { it.id }.toSet()
        val subtitle = if (items.size == 1) {
            val item = items.first()
            val itemLabel = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
            "Filing \"$itemLabel\" • immune to auto-delete"
        } else {
            val label = pickerTitle?.takeIf { it.isNotBlank() } ?: "${items.size} items"
            "Filing $label (${items.size}) • immune to auto-delete"
        }
        showVaultFolderBottomSheet(
            context = context,
            vaultRepo = vaultRepo,
            title = "Save to Vault",
            subtitle = subtitle,
            onDismissed = onDismissed
        ) { subject, chapter ->
            if (doubtRepo.isReadOnly) {
                Toast.makeText(
                    context,
                    doubtRepo.lastLoadError ?: "Storage is read-only — cannot save to Vault",
                    Toast.LENGTH_LONG
                ).show()
                return@showVaultFolderBottomSheet
            }
            val moved = doubtRepo.bulkAssignToVault(itemIds, subject.id, chapter?.id)
            if (moved == 0 && doubtRepo.lastWriteError != null) {
                Toast.makeText(
                    context,
                    doubtRepo.lastWriteError ?: "Could not save to Vault",
                    Toast.LENGTH_LONG
                ).show()
                return@showVaultFolderBottomSheet
            }
            vaultRepo.recordLastUsed(subject.id, chapter?.id)
            val path = vaultRepo.formatBreadcrumbPath(subject.id, chapter?.id)
            val toastMsg = if (items.size == 1) {
                "Saved to $path"
            } else {
                "Saved ${items.size} items to $path"
            }
            Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
            onFiled?.invoke(subject, chapter)
        }
    }

    fun showVaultFolderTargetPicker(
        context: Context,
        vaultRepo: VaultRepository,
        onSelected: (VaultSubject, VaultChapter?) -> Unit
    ) {
        showVaultFolderBottomSheet(
            context = context,
            vaultRepo = vaultRepo,
            title = "Choose Folder",
            subtitle = "Select a subject or nested folder destination",
            onDismissed = null,
            onPicked = onSelected
        )
    }

    fun showCopyToFolderPickerForItems(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        items: List<DoubtItem>,
        pickerTitle: String = if (items.size == 1) {
            items.first().questionLabel?.takeIf { it.isNotBlank() } ?: items.first().title
        } else {
            "${items.size} items"
        },
        onCopied: (VaultSubject, VaultChapter?, Int) -> Unit = { _, _, _ -> }
    ) {
        if (items.isEmpty()) return
        showVaultFolderBottomSheet(
            context = context,
            vaultRepo = vaultRepo,
            title = "Copy to Folder",
            subtitle = "Copies \"$pickerTitle\" — shares images with zero extra space",
            onDismissed = null
        ) { subject, chapter ->
            if (doubtRepo.isReadOnly) {
                Toast.makeText(
                    context,
                    doubtRepo.lastLoadError ?: "Storage is read-only — cannot copy",
                    Toast.LENGTH_LONG
                ).show()
                return@showVaultFolderBottomSheet
            }
            val result = doubtRepo.copyItemsToFolder(
                refs = items.map { it.id },
                targetSubjectId = subject.id,
                targetChapterId = chapter?.id,
                targetSubjectName = subject.name
            )
            if (result.copiedCount == 0) {
                Toast.makeText(
                    context,
                    doubtRepo.lastWriteError ?: "Could not copy items",
                    Toast.LENGTH_LONG
                ).show()
                return@showVaultFolderBottomSheet
            }
            vaultRepo.recordLastUsed(subject.id, chapter?.id)
            val path = vaultRepo.formatBreadcrumbPath(subject.id, chapter?.id).ifBlank { subject.name }
            val word = if (result.copiedCount == 1) "item" else "items"
            Toast.makeText(context, "Copied ${result.copiedCount} $word to $path", Toast.LENGTH_SHORT).show()
            onCopied(subject, chapter, result.copiedCount)
        }
    }

    private fun showVaultFolderBottomSheet(
        context: Context,
        vaultRepo: VaultRepository,
        title: String,
        subtitle: String,
        onDismissed: (() -> Unit)?,
        onPicked: (VaultSubject, VaultChapter?) -> Unit
    ) {
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) {
            onDismissed?.invoke()
            return
        }
        val p = AppThemeManager.palette(context)
        val dialog = BottomSheetDialog(context)
        val binding = DialogSaveToVaultBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)
        dialog.setOnShowListener {
            AppThemeManager.styleBottomSheet(dialog, p)
        }
        binding.tvPickerSubtitle.setTextColor(p.textSecondary)
        binding.btnPickerNewSubject.setTextColor(p.primary)
        binding.btnPickerNewSubject.iconTint = android.content.res.ColorStateList.valueOf(p.primary)
        binding.tvPickerEmpty.setTextColor(p.textSecondary)
        if (onDismissed != null) {
            dialog.setOnDismissListener { onDismissed() }
        }

        // Update title cleanly if the layout has a title TextView or rely on subtitle
        binding.tvPickerSubtitle.text = subtitle
        val headerCol = binding.tvPickerSubtitle.parent as? LinearLayout
        val titleView = headerCol?.getChildAt(0) as? android.widget.TextView
        titleView?.setTextColor(p.textPrimary)
        if (title != "Save to Vault") {
            titleView?.text = title
        }

        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.58f).toInt()
        binding.rvVaultPicker.layoutManager = LinearLayoutManager(context)
        binding.rvVaultPicker.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.height > maxListHeight) {
                v.post {
                    if (!dialog.isShowing) return@post
                    val lp = v.layoutParams
                    if (lp != null && lp.height != maxListHeight) {
                        lp.height = maxListHeight
                        v.layoutParams = lp
                    }
                }
            }
        }

        val rows = mutableListOf<PickerRow>()
        val pickTarget: (VaultSubject, VaultChapter?) -> Unit = { subject, chapter ->
            dialog.dismiss()
            onPicked(subject, chapter)
        }

        lateinit var pickerAdapter: RecyclerView.Adapter<PickerVH>

        fun appendSubtree(
            subject: VaultSubject,
            parentId: String?,
            depth: Int,
            lastChId: String?,
            visited: MutableSet<String>
        ) {
            val children = vaultRepo.getChildChapters(subject.id, parentId)
            for (child in children) {
                if (!visited.add(child.id)) continue
                rows.add(
                    PickerRow.ChapterChoice(
                        subject = subject,
                        chapter = child,
                        depth = depth,
                        isLastUsed = child.id == lastChId
                    )
                )
                appendSubtree(subject, child.id, depth + 1, lastChId, visited)
            }
        }

        val rebuildRows: () -> Unit = {
            rows.clear()
            val subjects = vaultRepo.getSubjects()
            val lastSubId = vaultRepo.lastUsedSubjectId
            val lastChId = vaultRepo.lastUsedChapterId
            val lastSub = subjects.firstOrNull { it.id == lastSubId }
            val lastCh = if (lastSub != null && lastChId != null) {
                vaultRepo.getChapterById(lastChId)?.takeIf { it.subjectId == lastSub.id }
            } else {
                null
            }
            if (lastSub != null) {
                val crumb = vaultRepo.formatBreadcrumbPath(lastSub.id, lastCh?.id)
                rows.add(PickerRow.LastUsedHeader(lastSub, lastCh, crumb))
            }
            for (s in subjects) {
                rows.add(PickerRow.SubjectHeader(s))
                appendSubtree(s, null, 0, lastCh?.id, mutableSetOf())
            }
            binding.tvPickerEmpty.visibility = if (subjects.isEmpty()) View.VISIBLE else View.GONE
            binding.rvVaultPicker.visibility = if (subjects.isEmpty()) View.GONE else View.VISIBLE
            pickerAdapter.notifyDataSetChanged()
        }

        pickerAdapter = object : RecyclerView.Adapter<PickerVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PickerVH {
                return PickerVH(
                    ItemVaultPickerRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                )
            }

            override fun getItemCount(): Int = rows.size

            override fun onBindViewHolder(holder: PickerVH, position: Int) {
                val b = holder.binding
                val density = b.root.resources.displayMetrics.density
                val outValue = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)

                when (val row = rows[position]) {
                    is PickerRow.LastUsedHeader -> {
                        val tint = AppThemeManager.resolveSubjectTint(row.subject.name, row.subject.colorHex, p)
                        b.root.setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                        b.root.background = AppThemeManager.roundedDrawable(tint.containerBg, 10f * density)
                        b.vPickerColorDot.visibility = View.VISIBLE
                        b.vPickerColorDot.backgroundTintList = android.content.res.ColorStateList.valueOf(tint.color)
                        b.tvPickerRowTitle.text = row.breadcrumb
                        b.tvPickerRowTitle.setTypeface(null, Typeface.BOLD)
                        b.tvPickerRowTitle.setTextColor(p.textPrimary)
                        b.tvPickerRowBadge.setTextColor(tint.onContainer)
                        b.tvPickerRowBadge.visibility = View.VISIBLE
                        b.btnPickerRowAction.visibility = View.GONE
                        b.root.setOnClickListener { pickTarget(row.subject, row.chapter) }
                    }
                    is PickerRow.SubjectHeader -> {
                        val tint = AppThemeManager.resolveSubjectTint(row.subject.name, row.subject.colorHex, p)
                        b.root.setPadding((10 * density).toInt(), (8 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
                        b.root.setBackgroundResource(outValue.resourceId)
                        b.vPickerColorDot.visibility = View.VISIBLE
                        b.vPickerColorDot.backgroundTintList = android.content.res.ColorStateList.valueOf(tint.color)
                        b.tvPickerRowTitle.text = row.subject.name
                        b.tvPickerRowTitle.setTypeface(null, Typeface.BOLD)
                        b.tvPickerRowTitle.setTextColor(p.textPrimary)
                        b.tvPickerRowBadge.visibility = View.GONE
                        b.btnPickerRowAction.setTextColor(tint.color)
                        b.btnPickerRowAction.visibility = View.VISIBLE
                        b.btnPickerRowAction.text = "+ Folder"
                        b.btnPickerRowAction.setOnClickListener {
                            showCreateOrRenameChapterDialog(context, vaultRepo, row.subject.id, parentChapterId = null) { created ->
                                pickTarget(row.subject, created)
                            }
                        }
                        b.root.setOnClickListener { pickTarget(row.subject, null) }
                    }
                    is PickerRow.ChapterChoice -> {
                        val tint = AppThemeManager.resolveSubjectTint(row.subject.name, row.subject.colorHex, p)
                        val indentDp = 24 + minOf(row.depth, 5) * 16
                        b.root.setPadding((indentDp * density).toInt(), (2 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
                        b.root.setBackgroundResource(outValue.resourceId)
                        b.vPickerColorDot.visibility = if (row.isLastUsed) View.VISIBLE else View.GONE
                        if (row.isLastUsed) {
                            b.vPickerColorDot.backgroundTintList = android.content.res.ColorStateList.valueOf(tint.color)
                        }
                        val depthPrefix = if (row.depth > 5) "↳(L${row.depth + 1}) " else "↳ "
                        b.tvPickerRowTitle.text = "$depthPrefix${row.chapter.name}"
                        b.tvPickerRowTitle.setTypeface(null, if (row.isLastUsed) Typeface.BOLD else Typeface.NORMAL)
                        b.tvPickerRowTitle.setTextColor(if (row.isLastUsed) tint.color else p.textPrimary)
                        b.tvPickerRowBadge.visibility = View.GONE
                        b.btnPickerRowAction.setTextColor(tint.color)
                        b.btnPickerRowAction.visibility = View.VISIBLE
                        b.btnPickerRowAction.text = "+ Sub"
                        b.btnPickerRowAction.setOnClickListener {
                            showCreateOrRenameChapterDialog(
                                context = context,
                                vaultRepo = vaultRepo,
                                subjectId = row.subject.id,
                                parentChapterId = row.chapter.id
                            ) { created ->
                                pickTarget(row.subject, created)
                            }
                        }
                        b.root.setOnClickListener { pickTarget(row.subject, row.chapter) }
                    }
                }
            }
        }

        binding.rvVaultPicker.adapter = pickerAdapter
        binding.btnPickerNewSubject.setOnClickListener {
            showCreateOrRenameSubjectDialog(context, vaultRepo) { createdSubject ->
                rebuildRows()
                showCreateOrRenameChapterDialog(
                    context = context,
                    vaultRepo = vaultRepo,
                    subjectId = createdSubject.id,
                    parentChapterId = null
                ) { createdFolder ->
                    pickTarget(createdSubject, createdFolder)
                }
            }
        }

        rebuildRows()
        dialog.show()
    }

    private class PickerVH(val binding: ItemVaultPickerRowBinding) : RecyclerView.ViewHolder(binding.root)

    private fun parseColorSafe(hex: String, fallback: Int): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }
}
