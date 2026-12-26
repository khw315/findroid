package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidMovie
import dev.jdtech.jellyfin.models.FindroidSeason
import dev.jdtech.jellyfin.models.FindroidSegment
import dev.jdtech.jellyfin.models.FindroidSegmentType
import dev.jdtech.jellyfin.models.FindroidShow
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.PlayerPlayMethod
import dev.jdtech.jellyfin.player.core.domain.models.Trickplay
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.mpv.MPVPlayer
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.Constants
import dev.jdtech.jellyfin.syncplay.SyncPlayDriftAction
import dev.jdtech.jellyfin.syncplay.SyncPlayEvent
import dev.jdtech.jellyfin.syncplay.SyncPlayManager
import java.util.UUID
import javax.inject.Inject
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.PlayMethod
import timber.log.Timber

@HiltViewModel
class PlayerViewModel
@Inject
constructor(
    private val application: Application,
    private val playlistManager: PlaylistManager,
    private val repository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val savedStateHandle: SavedStateHandle,
    private val syncPlayManager: SyncPlayManager,
) : ViewModel(), Player.Listener {
    val player: Player

    private val _uiState =
        MutableStateFlow(
            UiState(
                currentItemTitle = "",
                currentSegment = null,
                currentSkipButtonStringRes = R.string.player_controls_skip_intro,
                currentTrickplay = null,
                currentChapters = emptyList(),
                fileLoaded = false,
                isRemoteStream = true,
                isInSyncPlayGroup = syncPlayManager.state.value.isInGroup,
            ),
        )
    val uiState = _uiState.asStateFlow()

    private val eventsChannel = Channel<PlayerEvents>()
    val eventsChannelFlow = eventsChannel.receiveAsFlow()

    data class UiState(
        val currentItemTitle: String,
        val currentSegment: FindroidSegment?,
        val currentSkipButtonStringRes: Int,
        val currentTrickplay: Trickplay?,
        val currentChapters: List<PlayerChapter>,
        val fileLoaded: Boolean,
        val isRemoteStream: Boolean = true,
        val isInSyncPlayGroup: Boolean = false,
        val sleepTimerState: SleepTimerState = SleepTimerState.Off,
    )

    private var items: MutableList<PlayerItem> = mutableListOf()
    private val fallbackAttemptedItemIds: MutableSet<UUID> = mutableSetOf()

    private val trackSelector = DefaultTrackSelector(application)
    var playWhenReady = true
    private var currentMediaItemIndex = savedStateHandle["mediaItemIndex"] ?: 0
    private var playbackPosition: Long = savedStateHandle["position"] ?: 0
    private var currentMediaItemSegments: List<FindroidSegment> = emptyList()

    // Segments preferences
    var segmentsSkipButton: Boolean = false
    private var segmentsSkipButtonTypes: Set<String> = emptySet()
    var segmentsSkipButtonDuration: Long = 0L
    var segmentsAutoSkip: Boolean = false
    private var segmentsAutoSkipTypes: Set<String> = emptySet()
    private var segmentsAutoSkipMode: String = "always"

    var playbackSpeed: Float = 1f
    var currentMaxBitrate: Int = 0
    var currentMaxHeight: Int? = null

    private data class SubtitleSelection(
        val disabled: Boolean,
        val language: String?,
        val label: String?,
        val index: Int,
    )

    private var pendingSubtitleSelection: SubtitleSelection? = null
    private var isSwitchingQuality: Boolean = false
    private var isSpeedSyncActive: Boolean = false
    private var hasPerformedInitialSyncPlaySnap: Boolean = false
    private var initialSyncPlayFallbackJob: Job? = null
    private var scheduledUnpauseJob: Job? = null
    private var sleepTimerJob: Job? = null

    var isInPictureInPictureMode: Boolean = false

    init {
        segmentsSkipButton = appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton)
        segmentsSkipButtonTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonType)
        segmentsSkipButtonDuration =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonDuration)
        segmentsAutoSkip = appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
        segmentsAutoSkipTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipType)
        segmentsAutoSkipMode =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipMode)

        val audioAttributes =
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .build()

        trackSelector.setParameters(
            trackSelector
                .buildUponParameters()
                .setTunnelingEnabled(true)
                .setPreferredAudioLanguage(
                    appPreferences.getValue(appPreferences.preferredAudioLanguage),
                )
                .setPreferredTextLanguage(
                    appPreferences.getValue(appPreferences.preferredSubtitleLanguage),
                ),
        )

        val playerBackend = appPreferences.getValue(appPreferences.playerBackend)
        player =
            when (playerBackend) {
                "exoplayer" -> {
                    val renderersFactory =
                        DefaultRenderersFactory(application)
                            .setExtensionRendererMode(
                                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
                            )
                    ExoPlayer.Builder(application, renderersFactory)
                        .setAudioAttributes(audioAttributes, true)
                        .setTrackSelector(trackSelector)
                        .setSeekBackIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekBackInc),
                        )
                        .setSeekForwardIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekForwardInc),
                        )
                        .setPauseAtEndOfMediaItems(true)
                        .build()
                }
                "mpv" -> {
                    MPVPlayer.Builder(application)
                        .setAudioAttributes(audioAttributes, true)
                        .setTrackSelectionParameters(trackSelector.parameters)
                        .setSeekBackIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekBackInc),
                        )
                        .setSeekForwardIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekForwardInc),
                        )
                        .setPauseAtEndOfMediaItems(true)
                        .setVideoOutput(appPreferences.getValue(appPreferences.playerMpvVo))
                        .setAudioOutput(appPreferences.getValue(appPreferences.playerMpvAo))
                        .setHwDec(appPreferences.getValue(appPreferences.playerMpvHwdec))
                        .build()
                }

                else -> throw RuntimeException("$playerBackend is not a valid player backend")
            }

        playbackSpeed =
            appPreferences.getValue(appPreferences.playerDefaultPlaybackSpeed)?.toFloatOrNull()
                ?: 1f
        if (playbackSpeed != 1f) {
            player.setPlaybackSpeed(playbackSpeed)
        }
    }

    fun initializePlayer(
        itemId: UUID,
        itemKind: String,
        startFromBeginning: Boolean = false,
        startPositionMs: Long? = null,
        fromSyncPlayQueue: Boolean = false,
    ) {
        syncPlayManager.isPlayerActive = true
        player.addListener(this)
        observeSyncPlayEvents()

        viewModelScope.launch {
            val startItem =
                try {
                    playlistManager.getInitialItem(
                        itemId = itemId,
                        itemKind = BaseItemKind.fromName(itemKind),
                        mediaSourceIndex = null,
                        startFromBeginning = startFromBeginning,
                    )
                } catch (e: Exception) {
                    Timber.e(e)
                    Toast.makeText(application, e.localizedMessage, Toast.LENGTH_LONG).show()
                    null
                }

            if (startItem == null) {
                Timber.e("No start item, stopping player initialization")
                return@launch
            }

            items = listOfNotNull(startItem).toMutableList()
            currentMediaItemIndex = items.indexOf(startItem)

            val mediaItems = mutableListOf<MediaItem>()
            try {
                for (item in items) {
                    mediaItems.add(item.toMediaItem())
                }
            } catch (e: Exception) {
                Timber.e(e)
            }

            val startPosition =
                when {
                    startPositionMs != null && startPositionMs >= 0L -> startPositionMs
                    playbackPosition == 0L ->
                        items.getOrNull(currentMediaItemIndex)?.playbackPosition ?: C.TIME_UNSET
                    else -> playbackPosition
                }

            hasPerformedInitialSyncPlaySnap = false
            initialSyncPlayFallbackJob?.cancel()
            player.setMediaItems(mediaItems, 0, startPosition)
            if (syncPlayManager.state.value.isInGroup) {
                if (
                    !fromSyncPlayQueue &&
                        syncPlayManager.state.value.currentItemId != startItem.itemId
                ) {
                    try {
                        syncPlayManager.setNewQueue(
                            playingQueue = listOf(startItem.itemId),
                            startPositionTicks = startPosition.coerceAtLeast(0L).times(10_000L),
                        )
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to set SyncPlay queue on player start")
                    }
                }
                syncPlayManager.markRemoteCommandApplied(2000L)
                player.playWhenReady = false
                player.prepare()
                syncPlayManager.notifyBuffering(
                    positionMs = startPosition.coerceAtLeast(0L),
                    isPlaying = false,
                )
            } else {
                player.prepare()
                player.play()
            }
        }
    }

    private fun observeSyncPlayEvents() {
        viewModelScope.launch {
            syncPlayManager.state.collect { syncState ->
                _uiState.update { it.copy(isInSyncPlayGroup = syncState.isInGroup) }
            }
        }
        viewModelScope.launch {
            syncPlayManager.events.collect { event ->
                syncPlayManager.isApplyingRemoteCommand = true
                syncPlayManager.markRemoteCommandApplied()
                try {
                    when (event) {
                        is SyncPlayEvent.Unpause -> {
                            initialSyncPlayFallbackJob?.cancel()
                            scheduledUnpauseJob?.cancel()
                            val delayMs = event.targetLocalTimeMs - System.currentTimeMillis()
                            if (delayMs > 40L) {
                                player.pause()
                                if (
                                    kotlin.math.abs(player.currentPosition - event.positionMs) >
                                        250L
                                ) {
                                    player.seekTo(event.positionMs)
                                }
                                scheduledUnpauseJob = viewModelScope.launch {
                                    delay(delayMs.coerceAtMost(5000L))
                                    syncPlayManager.isApplyingRemoteCommand = true
                                    syncPlayManager.markRemoteCommandApplied()
                                    try {
                                        player.playWhenReady = true
                                        player.play()
                                    } finally {
                                        syncPlayManager.isApplyingRemoteCommand = false
                                    }
                                }
                            } else {
                                val targetPos = event.positionMs + (-delayMs).coerceAtLeast(0L)
                                if (kotlin.math.abs(player.currentPosition - targetPos) > 400L) {
                                    player.seekTo(targetPos)
                                }
                                player.playWhenReady = true
                                player.play()
                            }
                        }
                        is SyncPlayEvent.Pause -> {
                            initialSyncPlayFallbackJob?.cancel()
                            scheduledUnpauseJob?.cancel()
                            player.playWhenReady = false
                            player.pause()
                            if (
                                kotlin.math.abs(player.currentPosition - event.positionMs) > 1500L
                            ) {
                                player.seekTo(event.positionMs)
                            }
                        }
                        is SyncPlayEvent.Seek -> {
                            player.seekTo(event.positionMs)
                        }
                        is SyncPlayEvent.Stop -> {
                            scheduledUnpauseJob?.cancel()
                            player.stop()
                        }
                        is SyncPlayEvent.PlayQueue -> {
                            val currentId = player.currentMediaItem?.mediaId
                            if (currentId != null && currentId != event.itemId.toString()) {
                                switchToSyncPlayItem(
                                    itemId = event.itemId,
                                    startPositionMs = event.startPositionMs,
                                )
                            } else {
                                if (
                                    kotlin.math.abs(
                                        player.currentPosition - event.startPositionMs,
                                    ) > 2500L
                                ) {
                                    player.seekTo(event.startPositionMs)
                                }
                                if (event.isPlaying) {
                                    player.playWhenReady = true
                                    player.play()
                                } else {
                                    player.playWhenReady = false
                                    player.pause()
                                }
                            }
                        }
                        is SyncPlayEvent.Resync -> {
                            scheduledUnpauseJob?.cancel()
                            player.seekTo(event.positionMs)
                            if (event.isPlaying) {
                                player.playWhenReady = true
                                player.play()
                            } else {
                                player.playWhenReady = false
                                player.pause()
                            }
                        }
                        is SyncPlayEvent.GroupWaiting -> {
                            when (player.playbackState) {
                                Player.STATE_READY ->
                                    syncPlayManager.notifyReady(
                                        positionMs = player.currentPosition,
                                        isPlaying = false,
                                    )
                                Player.STATE_BUFFERING ->
                                    syncPlayManager.notifyBuffering(
                                        positionMs = player.currentPosition,
                                        isPlaying = false,
                                    )
                                else -> Unit
                            }
                        }
                    }
                } finally {
                    syncPlayManager.isApplyingRemoteCommand = false
                }
            }
        }
    }

    fun checkSyncPlayDrift() {
        if (player.playbackState != Player.STATE_READY) return
        when (
            val action =
                syncPlayManager.evaluateDrift(
                    currentPositionMs = player.currentPosition,
                    isPlayerPlaying = player.isPlaying,
                )
        ) {
            is SyncPlayDriftAction.InSync -> {
                if (isSpeedSyncActive) {
                    isSpeedSyncActive = false
                    player.setPlaybackSpeed(playbackSpeed)
                }
            }
            is SyncPlayDriftAction.AdjustSpeed -> {
                isSpeedSyncActive = true
                player.setPlaybackSpeed(playbackSpeed * action.speedMultiplier)
            }
            is SyncPlayDriftAction.PauseWait -> {
                if (isSpeedSyncActive) {
                    isSpeedSyncActive = false
                    player.setPlaybackSpeed(playbackSpeed)
                }
                viewModelScope.launch {
                    syncPlayManager.isApplyingRemoteCommand = true
                    try {
                        player.pause()
                        delay(action.waitMs)
                        if (syncPlayManager.state.value.isInGroup) {
                            player.play()
                        }
                    } finally {
                        syncPlayManager.isApplyingRemoteCommand = false
                    }
                }
            }
            is SyncPlayDriftAction.Seek -> {
                if (isSpeedSyncActive) {
                    isSpeedSyncActive = false
                    player.setPlaybackSpeed(playbackSpeed)
                }
                syncPlayManager.isApplyingRemoteCommand = true
                try {
                    player.seekTo(action.targetPositionMs)
                } finally {
                    syncPlayManager.isApplyingRemoteCommand = false
                }
            }
        }
    }

    fun resyncSyncPlay() {
        syncPlayManager.requestManualResync()
    }

    private fun switchToSyncPlayItem(itemId: UUID, startPositionMs: Long) {
        viewModelScope.launch {
            val resolvedKind =
                try {
                    when (repository.getItem(itemId)) {
                        is FindroidMovie -> BaseItemKind.MOVIE
                        is FindroidEpisode -> BaseItemKind.EPISODE
                        is FindroidSeason -> BaseItemKind.SEASON
                        is FindroidShow -> BaseItemKind.SERIES
                        else -> BaseItemKind.MOVIE
                    }
                } catch (e: Exception) {
                    Timber.w(e, "Failed to resolve BaseItemKind for SyncPlay switch $itemId")
                    BaseItemKind.MOVIE
                }

            val nextItem =
                try {
                    playlistManager.getInitialItem(
                        itemId = itemId,
                        itemKind = resolvedKind,
                        mediaSourceIndex = null,
                        startFromBeginning = true,
                    )
                } catch (e: Exception) {
                    Timber.e(e, "Failed to load SyncPlay item $itemId")
                    null
                } ?: return@launch

            hasPerformedInitialSyncPlaySnap = false
            initialSyncPlayFallbackJob?.cancel()
            scheduledUnpauseJob?.cancel()
            items = mutableListOf(nextItem)
            currentMediaItemIndex = 0
            syncPlayManager.markRemoteCommandApplied(2000L)
            player.setMediaItems(
                listOf(nextItem.toMediaItem()),
                0,
                startPositionMs.coerceAtLeast(0L),
            )
            player.playWhenReady = false
            player.prepare()
            syncPlayManager.notifyBuffering(
                positionMs = startPositionMs.coerceAtLeast(0L),
                isPlaying = false,
            )
        }
    }

    private fun PlayerPlayMethod.toSdkPlayMethod(): PlayMethod =
        when (this) {
            PlayerPlayMethod.DIRECT_PLAY -> PlayMethod.DIRECT_PLAY
            PlayerPlayMethod.DIRECT_STREAM -> PlayMethod.DIRECT_STREAM
            PlayerPlayMethod.TRANSCODE -> PlayMethod.TRANSCODE
        }

    private fun PlayerItem.toMediaItem(): MediaItem {
        val streamUrl = mediaSourceUri
        val mediaSubtitles = externalSubtitles.map { externalSubtitle ->
            MediaItem.SubtitleConfiguration.Builder(externalSubtitle.uri)
                .setLabel(
                    externalSubtitle.title.ifBlank { application.getString(R.string.external) },
                )
                .setMimeType(externalSubtitle.mimeType)
                .setLanguage(externalSubtitle.language)
                .build()
        }

        val mediaItemBuilder =
            MediaItem.Builder()
                .setMediaId(itemId.toString())
                .setUri(streamUrl)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
                .setSubtitleConfigurations(mediaSubtitles)

        if (streamUrl.contains(".m3u8", ignoreCase = true)) {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }

        return mediaItemBuilder.build()
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun releasePlayer() {
        val mediaId = player.currentMediaItem?.mediaId
        val currentItem = items.firstOrNull { it.itemId.toString() == mediaId }
        val position = player.currentPosition
        val duration = player.duration
        GlobalScope.launch {
            delay(200L)
            try {
                if (mediaId != null && duration != C.TIME_UNSET) {
                    Timber.d("Sending playback stop")
                    repository.postPlaybackStop(
                        itemId = UUID.fromString(mediaId),
                        positionTicks = position.times(10000),
                        playedPercentage = position.div(duration.toFloat()).times(100).toInt(),
                        playSessionId = currentItem?.playSessionId,
                        mediaSourceId = currentItem?.mediaSourceId,
                    )
                }
            } catch (e: Exception) {
                Timber.e(e)
            }
        }

        initialSyncPlayFallbackJob?.cancel()
        scheduledUnpauseJob?.cancel()
        syncPlayManager.isPlayerActive = false
        sleepTimerJob?.cancel()
        sleepTimerJob = null

        _uiState.update {
            it.copy(currentTrickplay = null, sleepTimerState = SleepTimerState.Off)
        }
        playWhenReady = false
        playbackPosition = 0L
        currentMediaItemIndex = 0
        player.removeListener(this)
        player.release()
    }

    fun updatePlaybackProgress() {
        Timber.d("Updating playback progress")
        viewModelScope.launch(Dispatchers.Main) {
            savedStateHandle["position"] = player.currentPosition
            val mediaId = player.currentMediaItem?.mediaId
            if (!mediaId.isNullOrEmpty()) {
                val itemId = UUID.fromString(mediaId)
                val currentItem = items.firstOrNull { it.itemId == itemId }
                try {
                    repository.postPlaybackProgress(
                        itemId = itemId,
                        positionTicks = player.currentPosition.times(10000),
                        isPaused = !player.isPlaying,
                        playMethod =
                            currentItem?.playMethod?.toSdkPlayMethod() ?: PlayMethod.DIRECT_PLAY,
                        playSessionId = currentItem?.playSessionId,
                        mediaSourceId = currentItem?.mediaSourceId,
                    )
                    if (
                        currentItem?.playMethod == PlayerPlayMethod.TRANSCODE &&
                            !currentItem.playSessionId.isNullOrBlank()
                    ) {
                        repository.pingPlaybackSession(currentItem.playSessionId!!)
                    }
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
        }
    }

    fun updateCurrentSegment() {
        Timber.d("Updating current segment")
        viewModelScope.launch(Dispatchers.Main) {
            if (currentMediaItemSegments.isEmpty()) {
                return@launch
            }

            val milliSeconds = player.currentPosition

            // Get current segment, - 100 milliseconds to avoid showing button after segment ends
            val currentSegment = currentMediaItemSegments.find { segment ->
                milliSeconds in segment.startTicks..<(segment.endTicks - 100L)
            }

            if (currentSegment == null) {
                // Remove button if not pressed and there is no current segment
                if (_uiState.value.currentSegment != null) {
                    _uiState.update { it.copy(currentSegment = null) }
                }
                return@launch
            }

            Timber.tag("SegmentInfo").d("currentSegment: %s", currentSegment)

            if (
                segmentsAutoSkip &&
                    segmentsAutoSkipTypes.contains(currentSegment.type.toString()) &&
                    (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.ALWAYS ||
                        (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.PIP &&
                            isInPictureInPictureMode))
            ) {
                // Auto Skip segment
                skipSegment(currentSegment)
            } else if (segmentsSkipButtonTypes.contains(currentSegment.type.toString())) {
                // Skip Button segment
                _uiState.update {
                    it.copy(
                        currentSegment = currentSegment,
                        currentSkipButtonStringRes = getSkipButtonTextStringId(currentSegment),
                    )
                }
            } else {
                _uiState.update { it.copy(currentSegment = null) }
            }
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        Timber.d("Playing MediaItem: ${mediaItem?.mediaId}")
        if (isSwitchingQuality) {
            isSwitchingQuality = false
            viewModelScope.launch {
                try {
                    items
                        .firstOrNull { it.itemId.toString() == player.currentMediaItem?.mediaId }
                        ?.let { item ->
                            repository.postPlaybackStart(
                                itemId = item.itemId,
                                playMethod = item.playMethod.toSdkPlayMethod(),
                                playSessionId = item.playSessionId,
                                mediaSourceId = item.mediaSourceId,
                            )
                        }
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
            return
        }
        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            pendingSubtitleSelection = null
            currentMaxBitrate = 0
            currentMaxHeight = null
        }
        savedStateHandle["mediaItemIndex"] = player.currentMediaItemIndex
        viewModelScope.launch {
            try {
                items
                    .first { it.itemId.toString() == player.currentMediaItem?.mediaId }
                    .let { item ->
                        val itemTitle =
                            if (item.parentIndexNumber != null && item.indexNumber != null) {
                                if (item.indexNumberEnd == null) {
                                    "S${item.parentIndexNumber}:E${item.indexNumber} - ${item.name}"
                                } else {
                                    "S${item.parentIndexNumber}:E${item.indexNumber}-${item.indexNumberEnd} - ${item.name}"
                                }
                            } else {
                                item.name
                            }
                        _uiState.update {
                            it.copy(
                                currentItemTitle = itemTitle,
                                currentSegment = null,
                                currentChapters = item.chapters,
                                fileLoaded = false,
                                isRemoteStream =
                                    item.mediaSourceUri.startsWith("http://", ignoreCase = true) ||
                                        item.mediaSourceUri.startsWith(
                                            "https://",
                                            ignoreCase = true,
                                        ),
                            )
                        }

                        repository.postPlaybackStart(
                            itemId = item.itemId,
                            playMethod = item.playMethod.toSdkPlayMethod(),
                            playSessionId = item.playSessionId,
                            mediaSourceId = item.mediaSourceId,
                        )

                        if (segmentsSkipButton || segmentsAutoSkip) {
                            getSegments(item.itemId)
                        }

                        if (appPreferences.getValue(appPreferences.playerTrickplay)) {
                            getTrickplay(item)
                        }

                        playlistManager.setCurrentMediaItemIndex(item.itemId)

                        val previousItem = playlistManager.getPreviousPlayerItem()
                        if (previousItem != null) {
                            items.add(player.currentMediaItemIndex, previousItem)
                            player.addMediaItem(
                                player.currentMediaItemIndex,
                                previousItem.toMediaItem(),
                            )
                        }

                        val nextItem = playlistManager.getNextPlayerItem()
                        if (nextItem != null) {
                            items.add(player.currentMediaItemIndex + 1, nextItem)
                            player.addMediaItem(
                                player.currentMediaItemIndex + 1,
                                nextItem.toMediaItem(),
                            )
                        }

                        Timber.tag("PlayerItems").d(items.map { it.indexNumber }.toString())
                    }
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
            if (playWhenReady) {
                syncPlayManager.notifyPlay()
            } else {
                syncPlayManager.notifyPause()
            }
        }

        // Report playback stopped for current item and transition to the next one
        if (
            !playWhenReady &&
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                player.playbackState == ExoPlayer.STATE_READY
        ) {
            viewModelScope.launch {
                val mediaId = player.currentMediaItem?.mediaId
                val currentItem = items.firstOrNull { it.itemId.toString() == mediaId }
                val position = player.currentPosition
                val duration = player.duration
                try {
                    if (mediaId != null) {
                        repository.postPlaybackStop(
                            itemId = UUID.fromString(mediaId),
                            positionTicks = position.times(10000),
                            playedPercentage = position.div(duration.toFloat()).times(100).toInt(),
                            playSessionId = currentItem?.playSessionId,
                            mediaSourceId = currentItem?.mediaSourceId,
                        )
                    }
                } catch (e: Exception) {
                    Timber.e(e)
                }
                if (_uiState.value.sleepTimerState is SleepTimerState.EndOfMedia) {
                    cancelSleepTimer()
                    eventsChannel.trySend(PlayerEvents.NavigateBack)
                } else {
                    player.seekToNextMediaItem()
                    player.play()
                }
            }
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val isDecoderError =
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val itemIndex = items.indexOfFirst { it.itemId.toString() == mediaId }
        val currentItem = items.getOrNull(itemIndex) ?: return

        if (
            isDecoderError &&
                currentItem.playMethod == PlayerPlayMethod.DIRECT_PLAY &&
                fallbackAttemptedItemIds.add(currentItem.itemId)
        ) {
            Timber.w(error, "Direct play decode error; retrying with server transcoding fallback")
            val resumePosition = player.currentPosition.coerceAtLeast(0L)
            viewModelScope.launch {
                val fallbackItem =
                    playlistManager.resolveFallbackTranscodeItem(currentItem, resumePosition)
                        ?: return@launch
                items[itemIndex] = fallbackItem
                pendingSubtitleSelection = captureCurrentSubtitleSelection()
                player.trackSelectionParameters =
                    player.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .build()
                isSwitchingQuality = true
                player.setMediaItems(
                    items.map { it.toMediaItem() },
                    player.currentMediaItemIndex,
                    resumePosition,
                )
                player.prepare()
                player.play()
            }
        }
    }

    override fun onTracksChanged(tracks: Tracks) {
        val pending = pendingSubtitleSelection ?: return
        if (pending.disabled) {
            switchToTrack(C.TRACK_TYPE_TEXT, -1)
            pendingSubtitleSelection = null
            return
        }

        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        if (textGroups.isEmpty()) return

        val matchedIndex =
            textGroups
                .indexOfFirst { group ->
                    val fmt = group.mediaTrackGroup.getFormat(0)
                    !pending.language.isNullOrBlank() &&
                        fmt.language.equals(pending.language, ignoreCase = true) &&
                        !pending.label.isNullOrBlank() &&
                        fmt.label.equals(pending.label, ignoreCase = true)
                }
                .takeIf { it >= 0 }
                ?: textGroups
                    .indexOfFirst { group ->
                        val fmt = group.mediaTrackGroup.getFormat(0)
                        !pending.label.isNullOrBlank() &&
                            fmt.label.equals(pending.label, ignoreCase = true)
                    }
                    .takeIf { it >= 0 }
                ?: pending.index.takeIf { idx ->
                    idx in textGroups.indices &&
                        !pending.language.isNullOrBlank() &&
                        textGroups[idx]
                            .mediaTrackGroup
                            .getFormat(0)
                            .language
                            .equals(pending.language, ignoreCase = true)
                }
                ?: textGroups
                    .indexOfFirst { group ->
                        val fmt = group.mediaTrackGroup.getFormat(0)
                        !pending.language.isNullOrBlank() &&
                            fmt.language.equals(pending.language, ignoreCase = true)
                    }
                    .takeIf { it >= 0 }
                ?: pending.index.takeIf { it in textGroups.indices }

        if (matchedIndex != null) {
            switchToTrack(C.TRACK_TYPE_TEXT, matchedIndex)
        }
        pendingSubtitleSelection = null
    }

    private fun captureCurrentSubtitleSelection(): SubtitleSelection {
        val isDisabled =
            player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        if (isDisabled) {
            return SubtitleSelection(disabled = true, language = null, label = null, index = -1)
        }
        val textGroups =
            player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        val selectedIndex = textGroups.indexOfFirst { it.isSelected }
        if (selectedIndex < 0) {
            return SubtitleSelection(disabled = true, language = null, label = null, index = -1)
        }
        val format = textGroups[selectedIndex].mediaTrackGroup.getFormat(0)
        return SubtitleSelection(
            disabled = false,
            language = format.language,
            label = format.label,
            index = selectedIndex,
        )
    }

    override fun onPlaybackStateChanged(state: Int) {
        var stateString = "UNKNOWN_STATE             -"
        when (state) {
            ExoPlayer.STATE_IDLE -> {
                stateString = "ExoPlayer.STATE_IDLE      -"
            }
            ExoPlayer.STATE_BUFFERING -> {
                stateString = "ExoPlayer.STATE_BUFFERING -"
                syncPlayManager.notifyBuffering(
                    positionMs = player.currentPosition,
                    isPlaying = player.isPlaying,
                )
            }
            ExoPlayer.STATE_READY -> {
                stateString = "ExoPlayer.STATE_READY     -"
                _uiState.update { it.copy(fileLoaded = true) }
                if (syncPlayManager.state.value.isInGroup && !hasPerformedInitialSyncPlaySnap) {
                    hasPerformedInitialSyncPlaySnap = true
                    val expectedMs = syncPlayManager.getExpectedPositionMs()
                    if (
                        expectedMs != null &&
                            kotlin.math.abs(player.currentPosition - expectedMs) > 350L
                    ) {
                        syncPlayManager.isApplyingRemoteCommand = true
                        syncPlayManager.markRemoteCommandApplied()
                        try {
                            player.seekTo(expectedMs)
                        } finally {
                            syncPlayManager.isApplyingRemoteCommand = false
                        }
                    }
                    syncPlayManager.notifyReady(
                        positionMs = player.currentPosition,
                        isPlaying = player.isPlaying,
                    )
                    if (!player.playWhenReady) {
                        initialSyncPlayFallbackJob?.cancel()
                        initialSyncPlayFallbackJob = viewModelScope.launch {
                            delay(1500L)
                            if (syncPlayManager.state.value.isInGroup && !player.isPlaying) {
                                syncPlayManager.requestManualResync()
                                delay(500L)
                                if (!player.isPlaying) {
                                    syncPlayManager.markRemoteCommandApplied()
                                    player.play()
                                }
                            }
                        }
                    }
                } else {
                    syncPlayManager.notifyReady(
                        positionMs = player.currentPosition,
                        isPlaying = player.isPlaying,
                    )
                }
            }
            ExoPlayer.STATE_ENDED -> {
                stateString = "ExoPlayer.STATE_ENDED     -"
                eventsChannel.trySend(PlayerEvents.NavigateBack)
            }
        }
        Timber.d("Changed player state to $stateString")
    }

    override fun onCleared() {
        super.onCleared()
        Timber.d("Clearing Player ViewModel")
        releasePlayer()
    }

    fun switchToTrack(trackType: @C.TrackType Int, index: Int) {
        // Index -1 equals disable track
        if (index == -1) {
            player.trackSelectionParameters =
                player.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(trackType)
                    .setTrackTypeDisabled(trackType, true)
                    .build()
        } else {
            player.trackSelectionParameters =
                player.trackSelectionParameters
                    .buildUpon()
                    .setOverrideForType(
                        TrackSelectionOverride(
                            player.currentTracks.groups
                                .filter { it.type == trackType && it.isSupported }[index]
                                .mediaTrackGroup,
                            0,
                        ),
                    )
                    .setTrackTypeDisabled(trackType, false)
                    .build()
        }
    }

    fun selectSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
        playbackSpeed = speed
    }

    fun setSleepTimerMinutes(minutes: Int) {
        sleepTimerJob?.cancel()
        val durationMs = minutes * 60_000L
        _uiState.update {
            it.copy(
                sleepTimerState =
                    SleepTimerState.Countdown(selectedMinutes = minutes, remainingMs = durationMs),
            )
        }
        sleepTimerJob = viewModelScope.launch {
            val endTimeMs = System.currentTimeMillis() + durationMs
            while (isActive) {
                val remainingMs = (endTimeMs - System.currentTimeMillis()).coerceAtLeast(0L)
                if (remainingMs <= 0L) {
                    player.pause()
                    _uiState.update { it.copy(sleepTimerState = SleepTimerState.Off) }
                    eventsChannel.trySend(PlayerEvents.SleepTimerCountdownFinished)
                    break
                }
                _uiState.update {
                    it.copy(
                        sleepTimerState =
                            SleepTimerState.Countdown(
                                selectedMinutes = minutes,
                                remainingMs = remainingMs,
                            ),
                    )
                }
                delay(1000L)
            }
        }
    }

    fun setSleepTimerEndOfMedia() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _uiState.update { it.copy(sleepTimerState = SleepTimerState.EndOfMedia) }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _uiState.update { it.copy(sleepTimerState = SleepTimerState.Off) }
    }

    fun getCurrentAudioTrackLabel(defaultLabel: String): String {
        val selectedGroup =
            player.currentTracks.groups.firstOrNull {
                it.type == C.TRACK_TYPE_AUDIO && it.isSupported && it.isSelected
            } ?: return defaultLabel
        val format = selectedGroup.mediaTrackGroup.getFormat(0)
        return listOfNotNull(
                format.label?.takeIf { it.isNotBlank() },
                format.language
                    ?.takeIf { it.isNotBlank() && !it.equals(format.label, ignoreCase = true) }
                    ?.let { java.util.Locale.forLanguageTag(it).displayLanguage.ifBlank { it } },
            )
            .joinToString(" • ")
            .ifBlank { defaultLabel }
    }

    fun getAvailableQualityOptions(autoLabel: String): List<QualityOption> {
        val mediaId = player.currentMediaItem?.mediaId
        val currentItem = items.firstOrNull { it.itemId.toString() == mediaId }
        val sourceBitrate = currentItem?.sourceBitrate?.takeIf { it > 0 }
        val sourceHeight = currentItem?.sourceHeight?.takeIf { it > 0 }

        val sourceInfo =
            listOfNotNull(
                    sourceHeight?.let { height ->
                        when {
                            height >= 2000 -> "4K"
                            height >= 1000 -> "1080p"
                            height >= 700 -> "720p"
                            height >= 450 -> "480p"
                            else -> "${height}p"
                        }
                    },
                    sourceBitrate?.let { formatBitrate(it) },
                )
                .joinToString(" • ")

        val autoDisplay =
            if (sourceInfo.isNotEmpty()) {
                "$autoLabel ($sourceInfo)"
            } else {
                autoLabel
            }

        data class ResolutionTier(
            val label: String,
            val height: Int,
            val minBitrate: Int,
            val maxBitrate: Int,
            val defaultBitrate: Int,
        )

        val tiers =
            listOf(
                ResolutionTier("1080p", 1080, 3_000_000, 12_000_000, 8_000_000),
                ResolutionTier("720p", 720, 1_500_000, 6_000_000, 3_000_000),
                ResolutionTier("480p", 480, 700_000, 2_500_000, 1_200_000),
                ResolutionTier("360p", 360, 400_000, 1_200_000, 700_000),
                ResolutionTier("240p", 240, 250_000, 600_000, 400_000),
            )

        return buildList {
            add(QualityOption(label = autoDisplay, bitrate = 0, maxHeight = null))

            var previousBitrate = sourceBitrate ?: Int.MAX_VALUE
            for (tier in tiers) {
                if (sourceHeight != null && tier.height > sourceHeight) continue

                val isSameHeight = sourceHeight != null && tier.height == sourceHeight
                if (isSameHeight && (sourceBitrate == null || sourceBitrate < 8_000_000)) {
                    continue
                }

                val targetBitrate =
                    if (sourceBitrate != null && sourceHeight != null) {
                        val raw =
                            if (isSameHeight) {
                                sourceBitrate * 0.6
                            } else {
                                sourceBitrate *
                                    (tier.height.toDouble() / sourceHeight.toDouble()).pow(1.5)
                            }
                        val clamped = raw.roundToInt().coerceIn(tier.minBitrate, tier.maxBitrate)
                        val capped = minOf(clamped, (sourceBitrate * 0.85).roundToInt())
                        roundBitrate(capped)
                    } else {
                        tier.defaultBitrate
                    }

                if (targetBitrate <= 0 || targetBitrate >= previousBitrate) continue
                previousBitrate = targetBitrate

                add(
                    QualityOption(
                        label = "${tier.label} • ${formatBitrate(targetBitrate)}",
                        bitrate = targetBitrate,
                        maxHeight = tier.height,
                    ),
                )
            }
        }
    }

    private fun roundBitrate(bps: Int): Int {
        return when {
            bps >= 5_000_000 -> ((bps + 250_000) / 500_000) * 500_000
            bps >= 1_000_000 -> ((bps + 50_000) / 100_000) * 100_000
            else -> ((bps + 25_000) / 50_000) * 50_000
        }
    }

    private fun formatBitrate(bps: Int): String {
        return if (bps >= 1_000_000) {
            val mbps = bps / 1_000_000.0
            if (bps % 1_000_000 == 0) {
                "${bps / 1_000_000} Mbps"
            } else {
                String.format(java.util.Locale.US, "%.1f Mbps", mbps)
            }
        } else {
            "${bps / 1_000} Kbps"
        }
    }

    fun selectQuality(bitrate: Int, maxHeight: Int? = null) {
        if (bitrate == currentMaxBitrate && maxHeight == currentMaxHeight) return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val itemIndex = items.indexOfFirst { it.itemId.toString() == mediaId }
        val currentItem = items.getOrNull(itemIndex) ?: return

        currentMaxBitrate = bitrate
        currentMaxHeight = maxHeight
        val initialPosition = player.currentPosition.coerceAtLeast(0L)
        val duration = player.duration

        if (
            currentItem.playMethod == PlayerPlayMethod.TRANSCODE &&
                !currentItem.playSessionId.isNullOrBlank() &&
                duration != C.TIME_UNSET &&
                duration > 0L
        ) {
            viewModelScope.launch {
                try {
                    repository.postPlaybackStop(
                        itemId = currentItem.itemId,
                        positionTicks = initialPosition.times(10_000L),
                        playedPercentage =
                            initialPosition.div(duration.toFloat()).times(100).toInt(),
                        playSessionId = currentItem.playSessionId,
                        mediaSourceId = currentItem.mediaSourceId,
                    )
                } catch (e: Exception) {
                    Timber.w(e, "Failed to stop previous transcode session before bitrate switch")
                }
            }
        }

        viewModelScope.launch {
            val updatedItem =
                playlistManager.resolveItemWithBitrate(
                    item = currentItem,
                    maxBitrate = bitrate,
                    maxHeight = maxHeight,
                    playbackPosition = initialPosition,
                ) ?: return@launch

            val livePosition = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = player.playWhenReady
            val currentIdx = player.currentMediaItemIndex.coerceIn(items.indices)

            items[itemIndex] = updatedItem
            fallbackAttemptedItemIds.remove(updatedItem.itemId)
            pendingSubtitleSelection = captureCurrentSubtitleSelection()
            player.trackSelectionParameters =
                player.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .build()
            isSwitchingQuality = true
            player.setMediaItems(items.map { it.toMediaItem() }, currentIdx, livePosition)
            player.prepare()
            if (wasPlaying) {
                player.play()
            }
        }
    }

    private suspend fun getSegments(itemId: UUID) {
        try {
            currentMediaItemSegments = repository.getSegments(itemId)
        } catch (e: Exception) {
            currentMediaItemSegments = emptyList()
            Timber.e(e)
        }
    }

    private suspend fun getTrickplay(item: PlayerItem) {
        val trickplayInfo = item.trickplayInfo ?: return
        Timber.d("Trickplay Resolution: ${trickplayInfo.width}")

        withContext(Dispatchers.Default) {
            val maxIndex =
                ceil(
                        trickplayInfo.thumbnailCount
                            .toDouble()
                            .div(trickplayInfo.tileWidth * trickplayInfo.tileHeight),
                    )
                    .toInt()
            val bitmaps = mutableListOf<Bitmap>()

            for (i in 0..maxIndex) {
                repository.getTrickplayData(item.itemId, trickplayInfo.width, i)?.let { byteArray ->
                    val fullBitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                    for (offsetY in
                        0..<trickplayInfo.height * trickplayInfo.tileHeight step
                            trickplayInfo.height) {
                        for (offsetX in
                            0..<trickplayInfo.width * trickplayInfo.tileWidth step
                                trickplayInfo.width) {
                            val bitmap =
                                Bitmap.createBitmap(
                                    fullBitmap,
                                    offsetX,
                                    offsetY,
                                    trickplayInfo.width,
                                    trickplayInfo.height,
                                )
                            bitmaps.add(bitmap)
                        }
                    }
                }
            }
            _uiState.update {
                it.copy(currentTrickplay = Trickplay(trickplayInfo.interval, bitmaps))
            }
        }
    }

    fun skipSegment(segment: FindroidSegment) {
        if (shouldSkipToNextEpisode(segment)) {
            player.seekToNextMediaItem()
        } else {
            player.seekTo(segment.endTicks)
        }
        _uiState.update { it.copy(currentSegment = null) }
    }

    // Check if the outro segment's end time is within n milliseconds of the player's total duration
    private fun shouldSkipToNextEpisode(segment: FindroidSegment): Boolean {
        return if (segment.type == FindroidSegmentType.OUTRO && player.hasNextMediaItem()) {
            val segmentEndTimeMillis = segment.endTicks
            val playerDurationMillis = player.duration
            val thresholdMillis =
                playerDurationMillis -
                    appPreferences.getValue(appPreferences.playerMediaSegmentsNextEpisodeThreshold)

            segmentEndTimeMillis > thresholdMillis
        } else {
            false
        }
    }

    private fun getSkipButtonTextStringId(segment: FindroidSegment): Int {
        return when (shouldSkipToNextEpisode(segment)) {
            true -> R.string.player_controls_next_episode
            false ->
                when (segment.type) {
                    FindroidSegmentType.INTRO -> R.string.player_controls_skip_intro
                    FindroidSegmentType.OUTRO -> R.string.player_controls_skip_outro
                    FindroidSegmentType.RECAP -> R.string.player_controls_skip_recap
                    FindroidSegmentType.COMMERCIAL -> R.string.player_controls_skip_commercial
                    FindroidSegmentType.PREVIEW -> R.string.player_controls_skip_preview
                    else -> R.string.player_controls_skip_unknown
                }
        }
    }

    /**
     * Get chapters of current item
     *
     * @return list of [PlayerChapter]
     */
    private fun getChapters(): List<PlayerChapter> {
        return uiState.value.currentChapters
    }

    /**
     * Get the index of the current chapter
     *
     * @return the index of the current chapter
     */
    private fun getCurrentChapterIndex(): Int? {
        val chapters = getChapters()

        for (i in chapters.indices.reversed()) {
            if (chapters[i].startPosition < player.currentPosition) {
                return i
            }
        }

        return null
    }

    /**
     * Get the index of the next chapter
     *
     * @return the index of the next chapter
     */
    private fun getNextChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        return minOf(chapters.size - 1, currentChapterIndex + 1)
    }

    /**
     * Get the index of the previous chapter. Only use this for seeking as it will return the
     * current chapter when player position is more than 5 seconds past the start of the chapter
     *
     * @return the index of the previous chapter
     */
    private fun getPreviousChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        // Return current chapter when more than 5 seconds past chapter start
        if (player.currentPosition > chapters[currentChapterIndex].startPosition + 5000L) {
            return currentChapterIndex
        }

        return maxOf(0, currentChapterIndex - 1)
    }

    fun isLastChapter(): Boolean =
        getChapters().let { chapters -> getCurrentChapterIndex() == chapters.size - 1 }

    /**
     * Seek to chapter
     *
     * @param [chapterIndex] the index of the chapter to seek to
     * @return the [PlayerChapter] which has been sought to
     */
    private fun seekToChapter(chapterIndex: Int): PlayerChapter? {
        return getChapters().getOrNull(chapterIndex)?.also { chapter ->
            player.seekTo(chapter.startPosition)
        }
    }

    /**
     * Seek to the next chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToNextChapter(): PlayerChapter? {
        return getNextChapterIndex()?.let { seekToChapter(it) }
    }

    /**
     * Seek to the previous chapter Will seek to start of current chapter if player position is more
     * than 5 seconds past start of chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToPreviousChapter(): PlayerChapter? {
        return getPreviousChapterIndex()?.let { seekToChapter(it) }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        super.onPositionDiscontinuity(oldPosition, newPosition, reason)
        if (reason == Player.DISCONTINUITY_REASON_SEEK && syncPlayManager.state.value.isInGroup) {
            syncPlayManager.notifySeek(newPosition.positionMs)
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        eventsChannel.trySend(PlayerEvents.IsPlayingChanged(isPlaying))
    }
}

sealed interface PlayerEvents {
    data object NavigateBack : PlayerEvents

    data class IsPlayingChanged(val isPlaying: Boolean) : PlayerEvents

    data object SleepTimerCountdownFinished : PlayerEvents
}

sealed interface SleepTimerState {
    data object Off : SleepTimerState

    data class Countdown(val selectedMinutes: Int, val remainingMs: Long) : SleepTimerState

    data object EndOfMedia : SleepTimerState
}

data class QualityOption(val label: String, val bitrate: Int, val maxHeight: Int? = null)
