package dev.jdtech.jellyfin.presentation.player

import android.app.Dialog
import android.os.Bundle
import android.os.CountDownTimer
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.DialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import dev.jdtech.jellyfin.player.local.R

class SleepTimerEndedDialogFragment(
    private val onStay: () -> Unit,
    private val onExtend30Min: () -> Unit,
    private val onExit: () -> Unit,
) : DialogFragment() {
    private var countDownTimer: CountDownTimer? = null
    private var handled: Boolean = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val activity = requireActivity()
        isCancelable = false

        val dp = { value: Int ->
            TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    value.toFloat(),
                    resources.displayMetrics,
                )
                .toInt()
        }

        val root =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(24), dp(24), dp(20))
            }

        val titleView =
            TextView(activity).apply {
                text = getString(R.string.sleep_timer_ended_title)
                setTextAppearance(
                    com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall,
                )
            }

        val messageView =
            TextView(activity).apply {
                text = getString(R.string.sleep_timer_ended_message, GRACE_PERIOD_SECONDS)
                alpha = 0.75f
                setTextAppearance(
                    com.google.android.material.R.style.TextAppearance_Material3_BodyMedium,
                )
                layoutParams =
                    LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                        .apply { topMargin = dp(6) }
            }

        val progressBar =
            LinearProgressIndicator(activity).apply {
                max = PROGRESS_MAX
                progress = PROGRESS_MAX
                trackThickness = dp(4)
                trackCornerRadius = dp(4)
                wavelengthDeterminate = dp(28)
                waveAmplitude = dp(3)
                waveSpeed = dp(72)
                indicatorTrackGapSize = dp(4)
                trackStopIndicatorSize = dp(4)
                layoutParams =
                    LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                        .apply {
                            topMargin = dp(16)
                            bottomMargin = dp(20)
                        }
            }

        val buttonRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }

        val exitButton =
            MaterialButton(
                    activity,
                    null,
                    androidx.appcompat.R.attr.borderlessButtonStyle,
                )
                .apply {
                    text = getString(R.string.sleep_timer_exit_now)
                    cornerRadius = dp(20)
                    setOnClickListener {
                        handled = true
                        countDownTimer?.cancel()
                        dismissAllowingStateLoss()
                        onExit()
                    }
                }

        val spacer =
            View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
            }

        val extendButton =
            MaterialButton(
                    activity,
                    null,
                    com.google.android.material.R.attr.materialButtonTonalStyle,
                )
                .apply {
                    text = getString(R.string.sleep_timer_extend_30)
                    cornerRadius = dp(20)
                    layoutParams =
                        LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            )
                            .apply { marginEnd = dp(8) }
                    setOnClickListener {
                        handled = true
                        countDownTimer?.cancel()
                        dismissAllowingStateLoss()
                        onExtend30Min()
                    }
                }

        val stayButton =
            MaterialButton(
                    activity,
                    null,
                    com.google.android.material.R.attr.materialButtonStyle,
                )
                .apply {
                    text = getString(R.string.sleep_timer_stay)
                    cornerRadius = dp(20)
                    setOnClickListener {
                        handled = true
                        countDownTimer?.cancel()
                        dismissAllowingStateLoss()
                        onStay()
                    }
                }

        buttonRow.addView(exitButton)
        buttonRow.addView(spacer)
        buttonRow.addView(extendButton)
        buttonRow.addView(stayButton)

        root.addView(titleView)
        root.addView(messageView)
        root.addView(progressBar)
        root.addView(buttonRow)

        val dialog = MaterialAlertDialogBuilder(activity).setView(root).create()

        val totalMs = GRACE_PERIOD_SECONDS * 1000L
        countDownTimer =
            object : CountDownTimer(totalMs, 100L) {
                    override fun onTick(millisUntilFinished: Long) {
                        val seconds =
                            ((millisUntilFinished + 999L) / 1000L).toInt().coerceAtLeast(1)
                        messageView.text = getString(R.string.sleep_timer_ended_message, seconds)
                        progressBar.setProgressCompat(
                            ((millisUntilFinished * PROGRESS_MAX) / totalMs)
                                .toInt()
                                .coerceIn(
                                    0,
                                    PROGRESS_MAX,
                                ),
                            true,
                        )
                    }

                    override fun onFinish() {
                        if (!handled && isAdded) {
                            handled = true
                            progressBar.progress = 0
                            dismissAllowingStateLoss()
                            onExit()
                        }
                    }
                }
                .start()

        return dialog
    }

    override fun onStart() {
        super.onStart()
        val maxWidthPx =
            TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    400f,
                    resources.displayMetrics,
                )
                .toInt()
        val targetWidth = minOf(maxWidthPx, (resources.displayMetrics.widthPixels * 0.9f).toInt())
        dialog?.window?.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    override fun onDestroy() {
        countDownTimer?.cancel()
        countDownTimer = null
        super.onDestroy()
        // Fix for hiding the system bars on API < 30
        activity?.window?.let {
            WindowCompat.getInsetsController(it, it.decorView).apply {
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    companion object {
        private const val GRACE_PERIOD_SECONDS = 10
        private const val PROGRESS_MAX = 1000
    }
}
