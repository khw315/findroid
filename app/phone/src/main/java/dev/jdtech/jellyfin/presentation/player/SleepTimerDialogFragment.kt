package dev.jdtech.jellyfin.presentation.player

import android.app.Dialog
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.player.local.presentation.SleepTimerState
import kotlin.math.ceil

class SleepTimerDialogFragment(private val viewModel: PlayerViewModel) : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val activity = requireActivity()
        val presetMinutes = listOf(30, 60, 90)
        val labels = buildList {
            add(getString(R.string.sleep_timer_off))
            presetMinutes.forEach { add(getString(R.string.sleep_timer_minutes, it)) }
            add(getString(R.string.sleep_timer_end_of_video))
        }

        val currentState = viewModel.uiState.value.sleepTimerState
        val checkedItem =
            when (currentState) {
                is SleepTimerState.Off -> 0
                is SleepTimerState.EndOfMedia -> labels.lastIndex
                is SleepTimerState.Countdown ->
                    presetMinutes.indexOf(currentState.selectedMinutes).let {
                        if (it >= 0) it + 1 else -1
                    }
            }

        val title =
            when (currentState) {
                is SleepTimerState.Countdown -> {
                    val remainingMin =
                        ceil(currentState.remainingMs / 60_000.0).toInt().coerceAtLeast(1)
                    "${getString(R.string.sleep_timer)} • ${getString(R.string.sleep_timer_remaining, remainingMin)}"
                }
                else -> getString(R.string.sleep_timer)
            }

        return MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), checkedItem) { dialog, which ->
                when (which) {
                    0 -> viewModel.cancelSleepTimer()
                    labels.lastIndex -> viewModel.setSleepTimerEndOfMedia()
                    else -> viewModel.setSleepTimerMinutes(presetMinutes[which - 1])
                }
                dialog.dismiss()
            }
            .create()
    }

    override fun onDestroy() {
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
}
