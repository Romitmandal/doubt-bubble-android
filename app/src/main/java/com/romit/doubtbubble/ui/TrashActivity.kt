package com.romit.doubtbubble.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.ActivityTrashBinding
import com.romit.doubtbubble.model.DoubtItem

class TrashActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTrashBinding
    private lateinit var repository: DoubtRepository
    private lateinit var sessionPrefs: SessionPrefs
    private lateinit var adapter: TrashAdapter
    private lateinit var activePalette: AppThemeManager.Palette

    private val repoListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            refreshTrashList()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTrashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DoubtRepository.getInstance(this)
        sessionPrefs = SessionPrefs.getInstance(this)
        activePalette = AppThemeManager.palette(this)
        AppThemeManager.applyWindowChrome(this, activePalette)

        binding.layoutTrashRoot.setBackgroundColor(activePalette.surface)
        binding.tvTrashTopTitle.setTextColor(activePalette.textPrimary)
        binding.btnTrashBack.imageTintList = ColorStateList.valueOf(activePalette.textPrimary)
        binding.btnTrashRestoreAll.setTextColor(activePalette.primary)
        binding.btnTrashEmpty.setTextColor(activePalette.danger)
        AppThemeManager.applyCardChrome(binding.cardTrashAutoClean, activePalette)
        binding.tvTrashAutoCleanTitle.setTextColor(activePalette.textPrimary)
        binding.tvTrashRetentionSummary.setTextColor(activePalette.textSecondary)
        binding.layoutTrashSegmentTrack.background = AppThemeManager.pillDrawable(activePalette.surfaceLow)
        AppThemeManager.applyOverline(binding.tvTrashCountHeader, activePalette)
        binding.tvTrashEmptyTitle.setTextColor(activePalette.textPrimary)
        binding.tvTrashEmptySubtitle.setTextColor(activePalette.textSecondary)

        binding.btnTrashBack.setOnClickListener { finish() }

        adapter = TrashAdapter(
            getRetentionDays = { sessionPrefs.trashAutoDeleteMode.days },
            onRestoreClick = { item ->
                val restored = repository.restoreDoubt(item.id)
                if (restored != null) {
                    val label = restored.shortCode.ifBlank { restored.title }
                    Toast.makeText(this, "Restored $label", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, repository.lastWriteError ?: "Could not restore item", Toast.LENGTH_LONG).show()
                }
            },
            onDeleteForeverClick = { item ->
                confirmDeleteForever(item)
            }
        )

        binding.rvTrash.layoutManager = LinearLayoutManager(this)
        binding.rvTrash.adapter = adapter

        binding.btnTrashRestoreAll.setOnClickListener { confirmRestoreAll() }
        binding.btnTrashEmpty.setOnClickListener { confirmEmptyTrash() }

        bindAutoDeleteSelector()
        refreshTrashList()
    }

    override fun onStart() {
        super.onStart()
        repository.addListener(repoListener)
        refreshTrashList()
    }

    override fun onStop() {
        repository.removeListener(repoListener)
        super.onStop()
    }

    override fun onDestroy() {
        adapter.shutdown()
        super.onDestroy()
    }

    private fun bindAutoDeleteSelector() {
        val updateSelection = { mode: SessionPrefs.TrashAutoDeleteMode ->
            applySegmentSelection(
                binding.optTrashAutoOff to (mode == SessionPrefs.TrashAutoDeleteMode.OFF),
                binding.optTrashAuto7d to (mode == SessionPrefs.TrashAutoDeleteMode.DAYS_7),
                binding.optTrashAuto30d to (mode == SessionPrefs.TrashAutoDeleteMode.DAYS_30)
            )
            binding.tvTrashRetentionSummary.text = when (mode) {
                SessionPrefs.TrashAutoDeleteMode.OFF ->
                    "Items stay in Trash until you delete them permanently"
                SessionPrefs.TrashAutoDeleteMode.DAYS_7 ->
                    "Auto-cleans items trashed more than 7 days ago"
                SessionPrefs.TrashAutoDeleteMode.DAYS_30 ->
                    "Auto-cleans items trashed more than 30 days ago"
            }
        }
        updateSelection(sessionPrefs.trashAutoDeleteMode)

        val selectMode = { mode: SessionPrefs.TrashAutoDeleteMode ->
            val previous = sessionPrefs.trashAutoDeleteMode
            sessionPrefs.trashAutoDeleteMode = mode
            updateSelection(mode)
            if (mode.days > 0 && previous != mode) {
                val purged = repository.purgeExpiredTrashed(mode.days)
                if (purged > 0) {
                    val word = if (purged == 1) "item" else "items"
                    Toast.makeText(
                        this,
                        "Auto-cleaned $purged expired $word from Trash",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            adapter.notifyDataSetChanged()
        }

        binding.optTrashAutoOff.setOnClickListener {
            selectMode(SessionPrefs.TrashAutoDeleteMode.OFF)
            MotionTokens.popView(it, 0.94f)
        }
        binding.optTrashAuto7d.setOnClickListener {
            selectMode(SessionPrefs.TrashAutoDeleteMode.DAYS_7)
            MotionTokens.popView(it, 0.94f)
        }
        binding.optTrashAuto30d.setOnClickListener {
            selectMode(SessionPrefs.TrashAutoDeleteMode.DAYS_30)
            MotionTokens.popView(it, 0.94f)
        }
    }

    private fun refreshTrashList() {
        val items = repository.getTrashedDoubts()
        adapter.submitList(items)

        val count = items.size
        val hasItems = count > 0
        binding.tvTrashCountHeader.text = when (count) {
            0 -> "0 ITEMS IN TRASH"
            1 -> "1 ITEM IN TRASH"
            else -> "$count ITEMS IN TRASH"
        }
        binding.rvTrash.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.layoutTrashEmpty.visibility = if (hasItems) View.GONE else View.VISIBLE

        binding.btnTrashRestoreAll.isEnabled = hasItems
        binding.btnTrashRestoreAll.alpha = if (hasItems) 1f else 0.4f
        binding.btnTrashEmpty.isEnabled = hasItems
        binding.btnTrashEmpty.alpha = if (hasItems) 1f else 0.4f
    }

    private fun confirmDeleteForever(item: DoubtItem) {
        val label = item.shortCode.takeIf { it.isNotBlank() }?.let { "$it • " }.orEmpty() +
            (item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title)
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Delete permanently?")
                .setMessage("\"$label\" will be removed forever. Shared screenshots used by other doubts are kept safe.")
                .setPositiveButton("Delete Forever") { _, _ ->
                    if (repository.deleteDoubt(item.id)) {
                        Toast.makeText(this, "Deleted permanently", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, repository.lastWriteError ?: "Could not delete item", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null),
            activePalette
        )
    }

    private fun confirmRestoreAll() {
        val count = repository.getTrashedCount()
        if (count == 0) return
        val word = if (count == 1) "item" else "items"
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Restore all $count $word?")
                .setMessage("All items in Trash will return to their original folders and sessions.")
                .setPositiveButton("Restore All") { _, _ ->
                    val restored = repository.restoreAllTrashed()
                    if (restored > 0) {
                        Toast.makeText(this, "Restored $restored $word", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, repository.lastWriteError ?: "Could not restore items", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null),
            activePalette
        )
    }

    private fun confirmEmptyTrash() {
        val count = repository.getTrashedCount()
        if (count == 0) return
        val word = if (count == 1) "item" else "items"
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Empty Trash ($count $word)?")
                .setMessage("This permanently deletes all items in Trash. Screenshots still used by active doubts will not be deleted.")
                .setPositiveButton("Empty Trash") { _, _ ->
                    val removed = repository.emptyTrash()
                    if (removed > 0) {
                        Toast.makeText(this, "Permanently deleted $removed $word", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, repository.lastWriteError ?: "Could not empty Trash", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null),
            activePalette
        )
    }

    private fun applySegmentSelection(vararg options: Pair<TextView, Boolean>) {
        AppThemeManager.applySegmentSelection(activePalette, resources.displayMetrics.density, *options)
    }

    companion object {
        fun createIntent(context: Context): Intent = Intent(context, TrashActivity::class.java)
    }
}
