package dev.jdtech.jellyfin.syncplay

import dev.jdtech.jellyfin.api.JellyfinApi
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.sockets.subscribe
import org.jellyfin.sdk.model.api.GroupStateType
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SyncPlayCommandMessage
import org.jellyfin.sdk.model.api.SyncPlayGroupDoesNotExistUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupLeftUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage
import org.jellyfin.sdk.model.api.SyncPlayNotInGroupUpdate
import org.jellyfin.sdk.model.api.SyncPlayPlayQueueUpdate
import org.jellyfin.sdk.model.api.SyncPlayStateUpdate
import timber.log.Timber

data class SyncPlayState(
    val isInGroup: Boolean = false,
    val groupId: UUID? = null,
    val currentItemId: UUID? = null,
    val currentPlaylistItemId: UUID? = null,
    val lastCommand: SendCommandType? = null,
    val lastPingMs: Long = 0L,
)

sealed interface SyncPlayEvent {
    data class Unpause(val positionMs: Long, val targetLocalTimeMs: Long) : SyncPlayEvent

    data class Pause(val positionMs: Long) : SyncPlayEvent

    data class Seek(val positionMs: Long) : SyncPlayEvent

    data object Stop : SyncPlayEvent

    data class PlayQueue(
        val itemId: UUID,
        val playlistItemId: UUID,
        val startPositionMs: Long,
        val isPlaying: Boolean,
    ) : SyncPlayEvent

    data class Resync(val positionMs: Long, val isPlaying: Boolean) : SyncPlayEvent

    data object GroupWaiting : SyncPlayEvent
}

sealed interface SyncPlayDriftAction {
    data object InSync : SyncPlayDriftAction

    data class AdjustSpeed(val speedMultiplier: Float) : SyncPlayDriftAction

    data class PauseWait(val waitMs: Long) : SyncPlayDriftAction

    data class Seek(val targetPositionMs: Long) : SyncPlayDriftAction
}

class SyncPlayManager(
    private val jellyfinApi: JellyfinApi,
    private val repository: SyncPlayRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(SyncPlayState())
    val state = _state.asStateFlow()

    private val _events = MutableSharedFlow<SyncPlayEvent>(extraBufferCapacity = 16)
    val events = _events.asSharedFlow()

    private var commandSubscription: Job? = null
    private var groupUpdateSubscription: Job? = null
    private var pingJob: Job? = null

    @Volatile var isApplyingRemoteCommand: Boolean = false
    @Volatile var isPlayerActive: Boolean = false
    @Volatile var lastOpenedPlaylistItemId: UUID? = null
    @Volatile var lastOpenedItemId: UUID? = null
    @Volatile private var ignoreLocalEventsUntilMs: Long = 0L

    @Volatile private var serverTimeOffsetMs: Long = 0L
    @Volatile private var hasTimeSync: Boolean = false
    @Volatile private var anchorPositionMs: Long? = null
    @Volatile private var anchorServerTimeMs: Long? = null
    @Volatile private var hasAuthoritativeAnchor: Boolean = false
    @Volatile private var isGroupPlaying: Boolean = false
    @Volatile private var lastHardSeekAtMs: Long = 0L

    fun markRemoteCommandApplied(windowMs: Long = 350L) {
        ignoreLocalEventsUntilMs = System.currentTimeMillis() + windowMs
    }

    suspend fun setNewQueue(
        playingQueue: List<UUID>,
        playingItemPosition: Int = 0,
        startPositionTicks: Long = 0L,
    ) {
        repository.syncPlaySetNewQueue(
            playingQueue = playingQueue,
            playingItemPosition = playingItemPosition,
            startPositionTicks = startPositionTicks,
        )
    }

    private fun shouldIgnoreLocalEvent(): Boolean =
        isApplyingRemoteCommand || System.currentTimeMillis() < ignoreLocalEventsUntilMs

    fun startListening() {
        if (!hasTimeSync) {
            scope.launch { syncServerClock(samples = 3) }
        }
        if (commandSubscription?.isActive == true && groupUpdateSubscription?.isActive == true) {
            return
        }
        try {
            commandSubscription =
                jellyfinApi.api.webSocket
                    .subscribe<SyncPlayCommandMessage>()
                    .onEach { message ->
                        val command = message.data ?: return@onEach
                        val positionMs = (command.positionTicks ?: 0L) / 10_000L
                        val targetServerTimeMs = command.`when`.toUtcEpochMs()
                        val targetLocalTimeMs = targetServerTimeMs - serverTimeOffsetMs
                        _state.value =
                            _state.value.copy(
                                lastCommand = command.command,
                                currentPlaylistItemId = command.playlistItemId,
                            )

                        when (command.command) {
                            SendCommandType.UNPAUSE -> {
                                updateAnchor(
                                    positionMs = positionMs,
                                    serverTimeMs = targetServerTimeMs,
                                    playing = true,
                                    authoritative = true,
                                )
                                _events.tryEmit(
                                    SyncPlayEvent.Unpause(
                                        positionMs = positionMs,
                                        targetLocalTimeMs = targetLocalTimeMs,
                                    ),
                                )
                            }
                            SendCommandType.PAUSE -> {
                                updateAnchor(
                                    positionMs = positionMs,
                                    serverTimeMs = targetServerTimeMs,
                                    playing = false,
                                    authoritative = true,
                                )
                                _events.tryEmit(SyncPlayEvent.Pause(positionMs))
                            }
                            SendCommandType.SEEK -> {
                                updateAnchor(
                                    positionMs = positionMs,
                                    serverTimeMs = targetServerTimeMs,
                                    playing = isGroupPlaying,
                                    authoritative = true,
                                )
                                val adjustedPosition = getExpectedPositionMs() ?: positionMs
                                _events.tryEmit(SyncPlayEvent.Seek(adjustedPosition))
                            }
                            SendCommandType.STOP -> {
                                clearAnchor()
                                _events.tryEmit(SyncPlayEvent.Stop)
                            }
                        }
                    }
                    .launchIn(scope)

            groupUpdateSubscription =
                jellyfinApi.api.webSocket
                    .subscribe<SyncPlayGroupUpdateMessage>()
                    .onEach { message ->
                        when (val update = message.data) {
                            is SyncPlayPlayQueueUpdate -> {
                                val queue = update.data
                                val playingItem = queue.playlist.getOrNull(queue.playingItemIndex)
                                _state.value =
                                    _state.value.copy(
                                        isInGroup = true,
                                        groupId = update.groupId,
                                        currentItemId = playingItem?.itemId,
                                        currentPlaylistItemId = playingItem?.playlistItemId,
                                    )
                                if (playingItem != null) {
                                    val startPositionMs = queue.startPositionTicks / 10_000L
                                    // Do not extrapolate from queue.lastUpdate as an authoritative
                                    // anchor (it can overshoot if the group was paused/waiting).
                                    // Authoritative timing comes from SyncPlayCommandMessage after
                                    // the Buffering -> Ready handshake.
                                    isGroupPlaying = queue.isPlaying
                                    _events.tryEmit(
                                        SyncPlayEvent.PlayQueue(
                                            itemId = playingItem.itemId,
                                            playlistItemId = playingItem.playlistItemId,
                                            startPositionMs = startPositionMs,
                                            isPlaying = queue.isPlaying,
                                        ),
                                    )
                                }
                            }
                            is SyncPlayStateUpdate -> {
                                _state.value =
                                    _state.value.copy(
                                        isInGroup = true,
                                        groupId = update.groupId,
                                    )
                                when (update.data.state) {
                                    GroupStateType.WAITING -> {
                                        _events.tryEmit(SyncPlayEvent.GroupWaiting)
                                    }
                                    GroupStateType.PLAYING -> {
                                        isGroupPlaying = true
                                    }
                                    GroupStateType.PAUSED -> {
                                        isGroupPlaying = false
                                    }
                                    GroupStateType.IDLE -> {
                                        isGroupPlaying = false
                                    }
                                }
                            }
                            is SyncPlayGroupJoinedUpdate -> {
                                _state.value =
                                    _state.value.copy(
                                        isInGroup = true,
                                        groupId = update.groupId,
                                    )
                            }
                            is SyncPlayGroupLeftUpdate,
                            is SyncPlayNotInGroupUpdate,
                            is SyncPlayGroupDoesNotExistUpdate -> {
                                clearAnchor()
                                _state.value = SyncPlayState()
                                stopPingLoop()
                            }
                            else -> Unit
                        }
                    }
                    .launchIn(scope)
        } catch (e: Exception) {
            Timber.e(e, "Failed to subscribe to Jellyfin SyncPlay WebSocket messages")
        }
    }

    fun stopListening() {
        commandSubscription?.cancel()
        groupUpdateSubscription?.cancel()
        commandSubscription = null
        groupUpdateSubscription = null
        stopPingLoop()
    }

    fun onJoinedGroup(groupId: UUID) {
        _state.value = _state.value.copy(isInGroup = true, groupId = groupId)
        startListening()
        startPingLoop()
    }

    fun onLeftGroup() {
        clearAnchor()
        lastOpenedPlaylistItemId = null
        lastOpenedItemId = null
        _state.value = SyncPlayState()
        stopListening()
    }

    fun leaveGroup() {
        if (!_state.value.isInGroup) return
        onLeftGroup()
        scope.launch {
            try {
                repository.leaveSyncPlayGroup()
            } catch (e: Exception) {
                Timber.e(e, "Failed to leave SyncPlay group")
            }
        }
    }

    fun getExpectedPositionMs(): Long? {
        val basePosition = anchorPositionMs ?: return null
        val baseServerTime = anchorServerTimeMs ?: return basePosition
        if (!isGroupPlaying) return basePosition
        val estimatedServerNow = System.currentTimeMillis() + serverTimeOffsetMs
        val elapsedMs = (estimatedServerNow - baseServerTime).coerceAtLeast(0L)
        return (basePosition + elapsedMs).coerceAtLeast(0L)
    }

    fun evaluateDrift(currentPositionMs: Long, isPlayerPlaying: Boolean): SyncPlayDriftAction {
        if (!_state.value.isInGroup || shouldIgnoreLocalEvent()) {
            return SyncPlayDriftAction.InSync
        }
        if (!hasAuthoritativeAnchor || !isGroupPlaying || !isPlayerPlaying) {
            return SyncPlayDriftAction.InSync
        }
        val expectedMs = getExpectedPositionMs() ?: return SyncPlayDriftAction.InSync
        val signedDriftMs = currentPositionMs - expectedMs
        val absDriftMs = abs(signedDriftMs)

        if (absDriftMs <= IN_SYNC_THRESHOLD_MS) {
            return SyncPlayDriftAction.InSync
        }

        if (signedDriftMs in HARD_SEEK_THRESHOLD_MS..PAUSE_WAIT_MAX_MS) {
            val now = System.currentTimeMillis()
            if (now - lastHardSeekAtMs >= HARD_SEEK_COOLDOWN_MS) {
                lastHardSeekAtMs = now
                markRemoteCommandApplied(signedDriftMs + 1000L)
                Timber.d(
                    "SyncPlay guest ahead (%dms): local=%dms expected=%dms -> pause-wait",
                    signedDriftMs,
                    currentPositionMs,
                    expectedMs,
                )
                return SyncPlayDriftAction.PauseWait(signedDriftMs)
            }
        }

        if (absDriftMs >= HARD_SEEK_THRESHOLD_MS) {
            val now = System.currentTimeMillis()
            if (now - lastHardSeekAtMs >= HARD_SEEK_COOLDOWN_MS) {
                lastHardSeekAtMs = now
                markRemoteCommandApplied()
                Timber.d(
                    "SyncPlay large drift (%dms): local=%dms expected=%dms -> hard seek",
                    signedDriftMs,
                    currentPositionMs,
                    expectedMs,
                )
                return SyncPlayDriftAction.Seek(expectedMs)
            }
        }

        // Smooth speed-sync catch-up for 200ms..2000ms drift without buffering
        val speedMultiplier = if (signedDriftMs < 0L) 1.06f else 0.94f
        return SyncPlayDriftAction.AdjustSpeed(speedMultiplier)
    }

    fun requestManualResync() {
        if (!_state.value.isInGroup) return
        scope.launch {
            syncServerClock(samples = 2)
            val expectedMs = if (hasAuthoritativeAnchor) getExpectedPositionMs() else null
            if (expectedMs != null) {
                lastHardSeekAtMs = System.currentTimeMillis()
                markRemoteCommandApplied()
                _events.tryEmit(SyncPlayEvent.Resync(expectedMs, isGroupPlaying))
                return@launch
            }

            // Fallback: inspect active sessions of participants in the same SyncPlay group
            try {
                val groupId = _state.value.groupId
                val group = repository.getSyncPlayGroups().firstOrNull { it.groupId == groupId }
                val participants = group?.participants?.toSet().orEmpty()
                val currentDeviceId = jellyfinApi.jellyfin.deviceInfo?.id
                val session =
                    jellyfinApi.sessionApi.getSessions().content.firstOrNull { s ->
                        s.deviceId != currentDeviceId &&
                            s.nowPlayingItem != null &&
                            (participants.isEmpty() || s.userName in participants)
                    }
                val posMs = session?.playState?.positionTicks?.div(10_000L)
                val playing = session?.playState?.isPaused == false
                if (posMs != null) {
                    updateAnchor(
                        positionMs = posMs,
                        serverTimeMs = System.currentTimeMillis() + serverTimeOffsetMs,
                        playing = playing,
                        authoritative = true,
                    )
                    lastHardSeekAtMs = System.currentTimeMillis()
                    markRemoteCommandApplied()
                    _events.tryEmit(SyncPlayEvent.Resync(posMs, playing))
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to perform manual SyncPlay resync")
            }
        }
    }

    fun notifyPlay() {
        if (!_state.value.isInGroup || shouldIgnoreLocalEvent()) return
        scope.launch {
            try {
                repository.syncPlayUnpause()
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    fun notifyPause() {
        if (!_state.value.isInGroup || shouldIgnoreLocalEvent()) return
        scope.launch {
            try {
                repository.syncPlayPause()
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    fun notifySeek(positionMs: Long) {
        if (!_state.value.isInGroup || shouldIgnoreLocalEvent()) return
        updateAnchor(
            positionMs = positionMs,
            serverTimeMs = System.currentTimeMillis() + serverTimeOffsetMs,
            playing = isGroupPlaying,
            authoritative = true,
        )
        scope.launch {
            try {
                repository.syncPlaySeek(positionMs.times(10_000L))
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    fun notifyReady(positionMs: Long, isPlaying: Boolean) {
        val playlistItemId = _state.value.currentPlaylistItemId ?: return
        if (!_state.value.isInGroup) return
        scope.launch {
            try {
                repository.syncPlayReady(
                    `when` = LocalDateTime.now(ZoneOffset.UTC),
                    positionTicks = positionMs.times(10_000L),
                    isPlaying = isPlaying,
                    playlistItemId = playlistItemId,
                )
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    fun notifyBuffering(positionMs: Long, isPlaying: Boolean) {
        val playlistItemId = _state.value.currentPlaylistItemId ?: return
        if (!_state.value.isInGroup) return
        scope.launch {
            try {
                repository.syncPlayBuffering(
                    `when` = LocalDateTime.now(ZoneOffset.UTC),
                    positionTicks = positionMs.times(10_000L),
                    isPlaying = isPlaying,
                    playlistItemId = playlistItemId,
                )
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    private fun startPingLoop() {
        if (pingJob?.isActive == true) return
        pingJob = scope.launch {
            syncServerClock(samples = 3)
            while (isActive && _state.value.isInGroup) {
                delay(PING_INTERVAL_MS)
                syncServerClock(samples = 1)
            }
        }
    }

    private fun stopPingLoop() {
        pingJob?.cancel()
        pingJob = null
    }

    suspend fun syncServerClock(samples: Int = 1) {
        var bestRtt = Long.MAX_VALUE
        var bestOffset: Long? = null

        repeat(samples) {
            try {
                val t0 = System.currentTimeMillis()
                val response = jellyfinApi.systemApi.getUtcTime().content
                val t3 = System.currentTimeMillis()
                val t1 = response.requestReceptionTime.toUtcEpochMs()
                val t2 = response.responseTransmissionTime.toUtcEpochMs()
                val rtt = ((t3 - t0) - (t2 - t1)).coerceAtLeast(0L)
                val offset = ((t1 - t0) + (t2 - t3)) / 2L
                if (rtt < bestRtt) {
                    bestRtt = rtt
                    bestOffset = offset
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to sync UTC clock with Jellyfin server")
            }
        }

        val measuredOffset = bestOffset ?: return
        serverTimeOffsetMs =
            if (!hasTimeSync) {
                hasTimeSync = true
                measuredOffset
            } else {
                (serverTimeOffsetMs * 3L + measuredOffset) / 4L
            }
        _state.value = _state.value.copy(lastPingMs = bestRtt)

        try {
            repository.syncPlayPing(bestRtt)
        } catch (e: Exception) {
            Timber.w(e, "SyncPlay ping failed")
        }
    }

    private fun updateAnchor(
        positionMs: Long,
        serverTimeMs: Long,
        playing: Boolean,
        authoritative: Boolean = false,
    ) {
        anchorPositionMs = positionMs
        anchorServerTimeMs = serverTimeMs
        isGroupPlaying = playing
        if (authoritative) {
            hasAuthoritativeAnchor = true
        }
    }

    private fun clearAnchor() {
        anchorPositionMs = null
        anchorServerTimeMs = null
        hasAuthoritativeAnchor = false
        isGroupPlaying = false
    }

    private fun LocalDateTime.toUtcEpochMs(): Long = toInstant(ZoneOffset.UTC).toEpochMilli()

    companion object {
        private const val IN_SYNC_THRESHOLD_MS = 200L
        private const val HARD_SEEK_THRESHOLD_MS = 2000L
        private const val PAUSE_WAIT_MAX_MS = 5000L
        private const val HARD_SEEK_COOLDOWN_MS = 8000L
        private const val PING_INTERVAL_MS = 15_000L
    }
}
