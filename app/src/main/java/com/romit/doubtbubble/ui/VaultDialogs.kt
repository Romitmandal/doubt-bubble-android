package com.romit.doubtbubble.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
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
        val binding = DialogVaultFolderBinding.inflate(LayoutInflater.from(context))
        binding.tilFolderName.hint = "Subject name (e.g. Maths)"
        binding.etFolderName.setText(existing?.name.orEmpty())
        binding.etFolderName.setSelection(existing?.name?.length ?: 0)

        var selectedColor = existing?.colorHex ?: VaultRepository.SUBJECT_COLORS.first()
        val density = context.resources.displayMetrics.density

        // Quick-add suggestion chips when creating a new subject
        if (existing == null) {
            binding.layoutQuickSuggestions.visibility = View.VISIBLE
            for (preset in VaultRepository.QUICK_ADD_SUBJECTS) {
                val chip = Chip(context).apply {
                    text = preset
                    isClickable = true
                    isCheckable = false
                    setChipBackgroundColorResource(R.color.chip_bg)
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    setOnClickListener {
                        binding.etFolderName.setText(preset)
                        binding.etFolderName.setSelection(preset.length)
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
                            ContextCompat.getColor(context, R.color.text_primary)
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

        MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "New Subject" else "Edit Subject")
            .setView(binding.root)
            .setPositiveButton(if (existing == null) "Create" else "Save") { _, _ ->
                val rawName = binding.etFolderName.text?.toString().orEmpty()
                val clean = VaultRepository.sanitizeName(rawName)
                if (clean.isEmpty()) {
                    Toast.makeText(context, "Enter a subject name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (existing == null) {
                    val dupe = vaultRepo.findSubjectByName(clean)
                    if (dupe != null) {
                        Toast.makeText(context, "\"${dupe.name}\" already exists", Toast.LENGTH_SHORT).show()
                        onSaved(dupe)
                    } else {
                        val created = vaultRepo.addSubject(clean, selectedColor)
                        onSaved(created)
                    }
                } else {
                    vaultRepo.renameSubject(existing.id, clean, selectedColor)
                    onSaved(existing.copy(name = clean, colorHex = selectedColor))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showCreateOrRenameChapterDialog(
        context: Context,
        vaultRepo: VaultRepository,
        subjectId: String,
        existing: VaultChapter? = null,
        onSaved: (VaultChapter) -> Unit
    ) {
        val binding = DialogVaultFolderBinding.inflate(LayoutInflater.from(context))
        binding.tilFolderName.hint = "Chapter name (e.g. Ch 4 Quadratics)"
        binding.etFolderName.setText(existing?.name.orEmpty())
        binding.etFolderName.setSelection(existing?.name?.length ?: 0)

        MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "New Chapter" else "Rename Chapter")
            .setView(binding.root)
            .setPositiveButton(if (existing == null) "Create" else "Save") { _, _ ->
                val rawName = binding.etFolderName.text?.toString().orEmpty()
                val clean = VaultRepository.sanitizeName(rawName)
                if (clean.isEmpty()) {
                    Toast.makeText(context, "Enter a chapter name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (existing == null) {
                    val dupe = vaultRepo.findChapterByName(subjectId, clean)
                    if (dupe != null) {
                        Toast.makeText(context, "\"${dupe.name}\" already exists", Toast.LENGTH_SHORT).show()
                        onSaved(dupe)
                    } else {
                        onSaved(vaultRepo.addChapter(subjectId, clean))
                    }
                } else {
                    vaultRepo.renameChapter(existing.id, clean)
                    onSaved(existing.copy(name = clean))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showDeleteSubjectDialog(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        subject: VaultSubject,
        onDeleted: () -> Unit
    ) {
        val (_, total) = doubtRepo.getSubjectStats(subject.id)
        if (total == 0) {
            MaterialAlertDialogBuilder(context)
                .setTitle("Delete \"${subject.name}\"?")
                .setMessage("This subject and its chapters will be removed.")
                .setPositiveButton("Delete") { _, _ ->
                    vaultRepo.deleteSubject(subject.id)
                    onDeleted()
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("Delete \"${subject.name}\"?")
            .setMessage("This subject contains $total saved item(s). Keep them safely in Recent or delete them permanently?")
            .setPositiveButton("Keep in Recent") { _, _ ->
                doubtRepo.unvaultBySubject(subject.id)
                vaultRepo.deleteSubject(subject.id)
                Toast.makeText(context, "Removed folder • items kept in Recent", Toast.LENGTH_SHORT).show()
                onDeleted()
            }
            .setNeutralButton("Delete All") { _, _ ->
                doubtRepo.deleteItemsBySubject(subject.id)
                vaultRepo.deleteSubject(subject.id)
                Toast.makeText(context, "Deleted subject and $total item(s)", Toast.LENGTH_SHORT).show()
                onDeleted()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showDeleteChapterDialog(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        chapter: VaultChapter,
        onDeleted: () -> Unit
    ) {
        val (_, total) = doubtRepo.getChapterStats(chapter.id)
        if (total == 0) {
            MaterialAlertDialogBuilder(context)
                .setTitle("Delete \"${chapter.name}\"?")
                .setMessage("This empty chapter will be removed.")
                .setPositiveButton("Delete") { _, _ ->
                    vaultRepo.deleteChapter(chapter.id)
                    onDeleted()
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("Delete \"${chapter.name}\"?")
            .setMessage("This chapter contains $total saved item(s). Keep them safely in Recent or delete them permanently?")
            .setPositiveButton("Keep in Recent") { _, _ ->
                doubtRepo.unvaultByChapter(chapter.id)
                vaultRepo.deleteChapter(chapter.id)
                Toast.makeText(context, "Removed chapter • items kept in Recent", Toast.LENGTH_SHORT).show()
                onDeleted()
            }
            .setNeutralButton("Delete All") { _, _ ->
                doubtRepo.deleteItemsByChapter(chapter.id)
                vaultRepo.deleteChapter(chapter.id)
                Toast.makeText(context, "Deleted chapter and $total item(s)", Toast.LENGTH_SHORT).show()
                onDeleted()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showAddVaultNoteDialog(
        context: Context,
        doubtRepo: DoubtRepository,
        subject: VaultSubject,
        chapter: VaultChapter
    ) {
        val binding = DialogAddVaultNoteBinding.inflate(LayoutInflater.from(context))
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Add Note • ${chapter.name}")
            .setView(binding.root)
            .setPositiveButton("Save") { _, _ ->
                val title = binding.etVaultNoteTitle.text?.toString().orEmpty()
                val content = binding.etVaultNoteContent.text?.toString().orEmpty()
                if (title.isBlank() && content.isBlank()) {
                    Toast.makeText(context, "Enter a title or note first", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                doubtRepo.addVaultNote(
                    rawTitle = title,
                    content = content,
                    subjectId = subject.id,
                    chapterId = chapter.id,
                    subjectName = subject.name
                )
                Toast.makeText(context, "Saved to ${subject.name} → ${chapter.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        dialog.setOnShowListener {
            binding.etVaultNoteContent.requestFocus()
            binding.etVaultNoteContent.post {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(binding.etVaultNoteContent, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        dialog.show()
    }

    private sealed class PickerRow {
        data class LastUsedHeader(val subject: VaultSubject, val chapter: VaultChapter) : PickerRow()
        data class SubjectHeader(val subject: VaultSubject) : PickerRow()
        data class ChapterChoice(val subject: VaultSubject, val chapter: VaultChapter, val isLastUsed: Boolean) : PickerRow()
    }

    /**
     * Reusable 1-tap bottom sheet to file one or more DoubtItems into Subject -> Chapter.
     * Supports inline + Subject and + Chapter creation and remembers the last-used target.
     */
    fun showSaveToVaultPicker(
        context: Context,
        vaultRepo: VaultRepository,
        doubtRepo: DoubtRepository,
        item: DoubtItem,
        onFiled: ((VaultSubject, VaultChapter) -> Unit)? = null,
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
        onFiled: ((VaultSubject, VaultChapter) -> Unit)? = null,
        onDismissed: (() -> Unit)? = null
    ) {
        if (items.isEmpty()) {
            onDismissed?.invoke()
            return
        }
        val dialog = BottomSheetDialog(context)
        val binding = DialogSaveToVaultBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)
        if (onDismissed != null) {
            dialog.setOnDismissListener { onDismissed() }
        }

        if (items.size == 1) {
            val item = items.first()
            val itemLabel = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
            binding.tvPickerSubtitle.text = "Filing \"$itemLabel\" • immune to auto-delete"
        } else {
            val label = pickerTitle?.takeIf { it.isNotBlank() } ?: "${items.size} items"
            binding.tvPickerSubtitle.text = "Filing $label (${items.size}) • immune to auto-delete"
        }

        // Cap RecyclerView height cleanly to ~55% of screen height
        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.55f).toInt()
        binding.rvVaultPicker.layoutManager = LinearLayoutManager(context)
        binding.rvVaultPicker.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.height > maxListHeight) {
                v.post {
                    val lp = v.layoutParams
                    if (lp != null && lp.height != maxListHeight) {
                        lp.height = maxListHeight
                        v.layoutParams = lp
                    }
                }
            }
        }

        val itemIds = items.map { it.id }.toSet()
        val rows = mutableListOf<PickerRow>()
        val fileInto: (VaultSubject, VaultChapter) -> Unit = { subject, chapter ->
            doubtRepo.bulkAssignToVault(itemIds, subject.id, chapter.id)
            vaultRepo.recordLastUsed(subject.id, chapter.id)
            val toastMsg = if (items.size == 1) {
                "Saved to ${subject.name} → ${chapter.name}"
            } else {
                "Saved ${items.size} items to ${subject.name} → ${chapter.name}"
            }
            Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            onFiled?.invoke(subject, chapter)
        }

        lateinit var pickerAdapter: RecyclerView.Adapter<PickerVH>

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
            if (lastSub != null && lastCh != null) {
                rows.add(PickerRow.LastUsedHeader(lastSub, lastCh))
            }
            for (s in subjects) {
                rows.add(PickerRow.SubjectHeader(s))
                for (c in vaultRepo.getChapters(s.id)) {
                    rows.add(PickerRow.ChapterChoice(s, c, c.id == lastCh?.id))
                }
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
                when (val row = rows[position]) {
                    is PickerRow.LastUsedHeader -> {
                        val color = parseColorSafe(row.subject.colorHex, Color.parseColor("#A78BFA"))
                        b.root.setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                        b.root.setBackgroundResource(R.drawable.bg_vault_badge)
                        b.vPickerColorDot.visibility = View.VISIBLE
                        b.vPickerColorDot.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
                        b.tvPickerRowTitle.text = "${row.subject.name} → ${row.chapter.name}"
                        b.tvPickerRowTitle.setTypeface(null, Typeface.BOLD)
                        b.tvPickerRowTitle.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                        b.tvPickerRowBadge.visibility = View.VISIBLE
                        b.btnPickerRowAction.visibility = View.GONE
                        b.root.setOnClickListener { fileInto(row.subject, row.chapter) }
                    }
                    is PickerRow.SubjectHeader -> {
                        val color = parseColorSafe(row.subject.colorHex, Color.parseColor("#76A9FA"))
                        b.root.setPadding((10 * density).toInt(), (10 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
                        b.root.background = null
                        b.vPickerColorDot.visibility = View.VISIBLE
                        b.vPickerColorDot.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
                        b.tvPickerRowTitle.text = row.subject.name
                        b.tvPickerRowTitle.setTypeface(null, Typeface.BOLD)
                        b.tvPickerRowTitle.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                        b.tvPickerRowBadge.visibility = View.GONE
                        b.btnPickerRowAction.visibility = View.VISIBLE
                        b.btnPickerRowAction.setOnClickListener {
                            showCreateOrRenameChapterDialog(context, vaultRepo, row.subject.id) { createdChapter ->
                                fileInto(row.subject, createdChapter)
                            }
                        }
                        b.root.setOnClickListener(null)
                    }
                    is PickerRow.ChapterChoice -> {
                        val color = parseColorSafe(row.subject.colorHex, Color.parseColor("#A78BFA"))
                        b.root.setPadding((28 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                        val outValue = android.util.TypedValue()
                        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                        b.root.setBackgroundResource(outValue.resourceId)
                        b.vPickerColorDot.visibility = if (row.isLastUsed) View.VISIBLE else View.GONE
                        if (row.isLastUsed) {
                            b.vPickerColorDot.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
                        }
                        b.tvPickerRowTitle.text = "↳  ${row.chapter.name}"
                        b.tvPickerRowTitle.setTypeface(null, if (row.isLastUsed) Typeface.BOLD else Typeface.NORMAL)
                        b.tvPickerRowTitle.setTextColor(
                            ContextCompat.getColor(
                                context,
                                if (row.isLastUsed) R.color.vault_accent else R.color.text_primary
                            )
                        )
                        b.tvPickerRowBadge.visibility = View.GONE
                        b.btnPickerRowAction.visibility = View.GONE
                        b.root.setOnClickListener { fileInto(row.subject, row.chapter) }
                    }
                }
            }
        }

        binding.rvVaultPicker.adapter = pickerAdapter
        binding.btnPickerNewSubject.setOnClickListener {
            showCreateOrRenameSubjectDialog(context, vaultRepo) { createdSubject ->
                rebuildRows()
                showCreateOrRenameChapterDialog(context, vaultRepo, createdSubject.id) { createdChapter ->
                    fileInto(createdSubject, createdChapter)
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
