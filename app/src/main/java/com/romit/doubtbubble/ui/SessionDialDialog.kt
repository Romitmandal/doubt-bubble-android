package com.romit.doubtbubble.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.OverlaySessionDialBinding

object SessionDialDialog {

    fun show(
        context: Context,
        initialStartMillis: Long? = null,
        initialEndMillis: Long? = null,
        initialLabel: String = "",
        onConfirm: (startMillis: Long, endMillis: Long, label: String) -> Unit
    ) {
        if (context is Activity && (context.isFinishing || context.isDestroyed)) return
        val binding = OverlaySessionDialBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context, R.style.Theme_DoubtBubble_TransparentDialog)
        dialog.setContentView(binding.root)
        dialog.setCanceledOnTouchOutside(true)

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        }

        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        fun hideIme() {
            runCatching {
                imm.hideSoftInputFromWindow(binding.etDialLabel.windowToken, 0)
            }
        }

        var currentLabel = SessionPrefs.sanitizeLabel(initialLabel)
        var confirmed = false
        fun renderLabelPill(editing: Boolean) {
            if (editing) {
                binding.tvDialLabelPill.visibility = View.GONE
                binding.etDialLabel.visibility = View.VISIBLE
                binding.btnDialLabelDone.visibility = View.VISIBLE
                binding.etDialLabel.setText(currentLabel)
                binding.etDialLabel.setSelection(currentLabel.length)
                binding.etDialLabel.requestFocus()
                binding.etDialLabel.post {
                    if (dialog.isShowing) {
                        imm.showSoftInput(binding.etDialLabel, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            } else {
                hideIme()
                binding.etDialLabel.clearFocus()
                binding.etDialLabel.visibility = View.GONE
                binding.btnDialLabelDone.visibility = View.GONE
                binding.tvDialLabelPill.visibility = View.VISIBLE
                binding.tvDialLabelPill.text = if (currentLabel.isNotBlank()) currentLabel else "+ Label"
            }
        }

        fun commitInlineLabel() {
            currentLabel = SessionPrefs.sanitizeLabel(binding.etDialLabel.text?.toString().orEmpty())
            renderLabelPill(editing = false)
        }

        renderLabelPill(editing = false)
        binding.layoutLabelPill.setOnClickListener {
            if (binding.etDialLabel.visibility != View.VISIBLE) {
                renderLabelPill(editing = true)
            }
        }
        binding.btnDialLabelDone.setOnClickListener { commitInlineLabel() }
        binding.etDialLabel.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitInlineLabel()
                true
            } else {
                false
            }
        }

        dialog.setOnDismissListener { hideIme() }

        binding.sessionDialView.setInitialSession(initialStartMillis, initialEndMillis)
        binding.sessionDialView.onSessionConfirmed = { startMs, endMs ->
            if (!confirmed) {
                confirmed = true
                if (binding.etDialLabel.visibility == View.VISIBLE) {
                    currentLabel = SessionPrefs.sanitizeLabel(binding.etDialLabel.text?.toString().orEmpty())
                }
                hideIme()
                if (dialog.isShowing) dialog.dismiss()
                onConfirm(startMs, endMs, currentLabel)
            }
        }
        binding.sessionDialView.onCancelRequested = { if (dialog.isShowing) dialog.dismiss() }
        binding.dialRoot.setOnClickListener { if (dialog.isShowing) dialog.dismiss() }

        dialog.show()
    }
}
