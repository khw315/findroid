package dev.jdtech.jellyfin.film.presentation.cast

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.jellyfin.sdk.model.api.SessionInfoDto
import timber.log.Timber

data class CastState(
    val sessions: List<SessionInfoDto> = emptyList(),
    val castingSessionIds: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class CastViewModel @Inject constructor(private val repository: JellyfinRepository) : ViewModel() {
    private val _state = MutableStateFlow(CastState())
    val state = _state.asStateFlow()

    private val pendingStopUntilMs = mutableMapOf<String, Long>()
    private val pendingPauseState = mutableMapOf<String, Pair<Boolean, Long>>()

    fun refresh(silent: Boolean = false) {
        viewModelScope.launch {
            if (!silent) {
                _state.value = _state.value.copy(isLoading = true, error = null)
            } else {
                _state.value = _state.value.copy(error = null)
            }
            try {
                val sessions = applyPendingOptimisticState(repository.getRemoteSessions())
                _state.value = _state.value.copy(sessions = sessions, isLoading = false)
            } catch (e: Exception) {
                Timber.e(e)
                _state.value = _state.value.copy(isLoading = false, error = e.localizedMessage)
            }
        }
    }

    fun castItem(
        sessionId: String,
        itemId: UUID,
        startPositionTicks: Long? = null,
        mediaSourceId: String? = null,
    ) {
        viewModelScope.launch {
            _state.value =
                _state.value.copy(
                    castingSessionIds = _state.value.castingSessionIds + sessionId,
                    error = null,
                )
            try {
                pendingStopUntilMs.remove(sessionId)
                pendingPauseState.remove(sessionId)
                repository.sendPlayToSession(
                    sessionId = sessionId,
                    itemIds = listOf(itemId),
                    startPositionTicks = startPositionTicks,
                    mediaSourceId = mediaSourceId,
                )
                // Remote clients (e.g. Jellyfin Web) can take 1-3s to load and report
                // nowPlayingItem back to the server. Poll silently until it shows up.
                for (waitMs in longArrayOf(600L, 1000L, 1500L)) {
                    delay(waitMs)
                    val sessions = applyPendingOptimisticState(repository.getRemoteSessions())
                    _state.value = _state.value.copy(sessions = sessions)
                    val updated = sessions.firstOrNull { it.id == sessionId }
                    if (updated?.nowPlayingItem != null) break
                }
            } catch (e: Exception) {
                Timber.e(e)
                _state.value = _state.value.copy(error = e.localizedMessage)
            } finally {
                _state.value =
                    _state.value.copy(
                        castingSessionIds = _state.value.castingSessionIds - sessionId,
                    )
            }
        }
    }

    fun sendPlaystate(
        sessionId: String,
        command: PlaystateCommand,
        seekPositionTicks: Long? = null,
    ) {
        viewModelScope.launch {
            try {
                repository.sendPlaystateCommand(sessionId, command, seekPositionTicks)
                val now = System.currentTimeMillis()
                when (command) {
                    PlaystateCommand.STOP -> {
                        pendingStopUntilMs[sessionId] = now + 3500L
                        pendingPauseState.remove(sessionId)
                    }
                    PlaystateCommand.PAUSE -> pendingPauseState[sessionId] = true to (now + 2000L)
                    PlaystateCommand.UNPAUSE ->
                        pendingPauseState[sessionId] = false to (now + 2000L)
                    else -> Unit
                }
                // Optimistically update local session state so play/pause/stop icons react
                // immediately while the remote client reports its updated state back to Jellyfin.
                _state.value =
                    _state.value.copy(
                        sessions = applyPendingOptimisticState(_state.value.sessions),
                    )
                delay(1000L)
                refresh(silent = true)
            } catch (e: Exception) {
                Timber.e(e)
                _state.value = _state.value.copy(error = e.localizedMessage)
            }
        }
    }

    private fun applyPendingOptimisticState(sessions: List<SessionInfoDto>): List<SessionInfoDto> {
        val now = System.currentTimeMillis()
        return sessions.map { session ->
            val id = session.id ?: return@map session
            var updated = session

            val stopUntil = pendingStopUntilMs[id]
            if (stopUntil != null) {
                if (updated.nowPlayingItem == null || now >= stopUntil) {
                    pendingStopUntilMs.remove(id)
                } else {
                    updated = updated.copy(nowPlayingItem = null)
                }
            }

            val pendingPause = pendingPauseState[id]
            if (pendingPause != null) {
                val (expectedPaused, until) = pendingPause
                if (updated.playState?.isPaused == expectedPaused || now >= until) {
                    pendingPauseState.remove(id)
                } else {
                    updated =
                        updated.copy(
                            playState = updated.playState?.copy(isPaused = expectedPaused),
                        )
                }
            }

            updated
        }
    }
}
