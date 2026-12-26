package dev.jdtech.jellyfin.film.presentation.season

import android.app.DownloadManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.models.isDownloading
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.Downloader
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.ItemFields

@HiltViewModel
class SeasonViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    private val downloader: Downloader,
    private val appPreferences: AppPreferences,
) : ViewModel() {
    fun getDefaultStorageLocation(): String =
        appPreferences.getValue(appPreferences.downloadStorageLocation) ?: "ask"

    fun setDefaultStorageLocation(location: String) {
        appPreferences.setValue(appPreferences.downloadStorageLocation, location)
    }

    private val _state = MutableStateFlow(SeasonState())
    val state = _state.asStateFlow()

    private val eventsChannel = Channel<SeasonEvent>()
    val events = eventsChannel.receiveAsFlow()

    lateinit var seasonId: UUID

    private var pollProgressJob: Job? = null
    private val activeDownloads = mutableMapOf<UUID, Long>()

    fun loadSeason(seasonId: UUID) {
        this.seasonId = seasonId
        viewModelScope.launch {
            try {
                val season = repository.getSeason(seasonId)
                val episodes =
                    repository.getEpisodes(
                        seriesId = season.seriesId,
                        seasonId = seasonId,
                        fields =
                            listOf(
                                ItemFields.OVERVIEW,
                                ItemFields.CAN_DOWNLOAD,
                                ItemFields.MEDIA_SOURCES,
                            ),
                    )
                val downloadState = buildBaseDownloadState(episodes)
                _state.emit(
                    _state.value.copy(
                        season = season,
                        episodes = episodes,
                        downloadState = downloadState,
                    ),
                )

                val downloading = episodes.filter { it.isDownloading() }
                if (downloading.isNotEmpty()) {
                    downloading.forEach { episode ->
                        val downloadId =
                            episode.sources
                                .firstOrNull { it.type == FindroidSourceType.LOCAL }
                                ?.downloadId
                        if (downloadId != null) {
                            activeDownloads[episode.id] = downloadId
                        }
                    }
                    if (activeDownloads.isNotEmpty()) {
                        startPollingProgress(totalCount = activeDownloads.size)
                    }
                }
            } catch (e: Exception) {
                _state.emit(_state.value.copy(error = e))
            }
        }
    }

    private fun buildBaseDownloadState(episodes: List<FindroidEpisode>): SeasonDownloadState {
        val downloadedCount = episodes.count { it.isDownloaded() }
        val canDownloadAny = episodes.any {
            it.canDownload && !it.isDownloaded() && !it.isDownloading()
        }
        return SeasonDownloadState(
            isAllDownloaded = episodes.isNotEmpty() && downloadedCount == episodes.size,
            hasAnyDownloaded = downloadedCount > 0,
            canDownloadAny = canDownloadAny,
        )
    }

    private fun downloadSeason(storageIndex: Int) {
        viewModelScope.launch {
            val targets =
                _state.value.episodes.filter {
                    it.canDownload && !it.isDownloaded() && !it.isDownloading()
                }
            if (targets.isEmpty()) return@launch

            pollProgressJob?.cancel()
            activeDownloads.clear()

            _state.update { current ->
                current.copy(
                    downloadState =
                        current.downloadState.copy(
                            status = DownloadManager.STATUS_PENDING,
                            progress = 0f,
                            completedCount = 0,
                            totalCount = targets.size,
                            errorText = null,
                        ),
                )
            }

            for (episode in targets) {
                val sourceId =
                    episode.sources.firstOrNull()?.id
                        ?: repository.getMediaSources(episode.id).firstOrNull()?.id
                        ?: continue
                val (downloadId, errorText) =
                    downloader.downloadItem(
                        item = episode,
                        sourceId = sourceId,
                        storageIndex = storageIndex,
                    )
                if (downloadId != -1L) {
                    activeDownloads[episode.id] = downloadId
                } else {
                    _state.update { current ->
                        current.copy(
                            downloadState =
                                current.downloadState.copy(
                                    status = DownloadManager.STATUS_FAILED,
                                    errorText = errorText,
                                ),
                        )
                    }
                    if (activeDownloads.isNotEmpty()) {
                        startPollingProgress(totalCount = activeDownloads.size)
                    }
                    return@launch
                }
            }

            if (activeDownloads.isNotEmpty()) {
                startPollingProgress(totalCount = activeDownloads.size)
            } else {
                loadSeason(seasonId)
            }
        }
    }

    private fun startPollingProgress(totalCount: Int) {
        pollProgressJob?.cancel()
        pollProgressJob = viewModelScope.launch {
            while (isActive && activeDownloads.isNotEmpty()) {
                var completed = 0
                var progressSum = 0f
                var hasRunning = false
                var hasPending = false
                var hasPaused = false
                var hasFailed = false

                for ((_, downloadId) in activeDownloads.toMap()) {
                    val (status, progress) = downloader.getProgress(downloadId)
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            completed++
                            progressSum += 1f
                        }
                        DownloadManager.STATUS_RUNNING -> {
                            hasRunning = true
                            progressSum += progress.coerceIn(0, 100) / 100f
                        }
                        DownloadManager.STATUS_PENDING -> {
                            hasPending = true
                        }
                        DownloadManager.STATUS_PAUSED -> {
                            hasPaused = true
                            progressSum += progress.coerceIn(0, 100) / 100f
                        }
                        DownloadManager.STATUS_FAILED -> {
                            hasFailed = true
                        }
                    }
                }

                val aggregateStatus =
                    when {
                        completed == activeDownloads.size -> DownloadManager.STATUS_SUCCESSFUL
                        hasRunning -> DownloadManager.STATUS_RUNNING
                        hasPending -> DownloadManager.STATUS_PENDING
                        hasPaused -> DownloadManager.STATUS_PAUSED
                        hasFailed -> DownloadManager.STATUS_FAILED
                        else -> 0
                    }

                val total = totalCount.coerceAtLeast(activeDownloads.size)
                val aggregateProgress = (progressSum / total.toFloat()).coerceIn(0f, 1f)

                _state.update { current ->
                    current.copy(
                        downloadState =
                            current.downloadState.copy(
                                status = aggregateStatus,
                                progress = aggregateProgress,
                                completedCount = completed,
                                totalCount = total,
                            ),
                    )
                }

                if (
                    aggregateStatus == DownloadManager.STATUS_SUCCESSFUL ||
                        aggregateStatus == DownloadManager.STATUS_FAILED ||
                        aggregateStatus == 0
                ) {
                    activeDownloads.clear()
                    loadSeason(seasonId)
                    break
                }

                delay(1000L)
            }
        }
    }

    private fun cancelSeasonDownload() {
        viewModelScope.launch {
            pollProgressJob?.cancel()
            val episodesById = _state.value.episodes.associateBy { it.id }
            for ((episodeId, downloadId) in activeDownloads.toMap()) {
                val episode = episodesById[episodeId] ?: continue
                downloader.cancelDownload(item = episode, downloadId = downloadId)
            }
            for (episode in _state.value.episodes.filter { it.isDownloading() }) {
                val downloadId =
                    episode.sources.firstOrNull { it.type == FindroidSourceType.LOCAL }?.downloadId
                if (downloadId != null && !activeDownloads.containsKey(episode.id)) {
                    downloader.cancelDownload(item = episode, downloadId = downloadId)
                }
            }
            activeDownloads.clear()
            loadSeason(seasonId)
        }
    }

    private fun deleteSeasonDownload() {
        viewModelScope.launch {
            pollProgressJob?.cancel()
            activeDownloads.clear()
            downloader.deleteSeasonDownloads(seasonId)
            eventsChannel.send(SeasonEvent.SeasonDownloadsDeleted)
            loadSeason(seasonId)
        }
    }

    fun onAction(action: SeasonAction) {
        when (action) {
            is SeasonAction.MarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsPlayed(seasonId)
                    loadSeason(seasonId)
                }
            }
            is SeasonAction.UnmarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsUnplayed(seasonId)
                    loadSeason(seasonId)
                }
            }
            is SeasonAction.MarkAsFavorite -> {
                viewModelScope.launch {
                    repository.markAsFavorite(seasonId)
                    loadSeason(seasonId)
                }
            }
            is SeasonAction.UnmarkAsFavorite -> {
                viewModelScope.launch {
                    repository.unmarkAsFavorite(seasonId)
                    loadSeason(seasonId)
                }
            }
            is SeasonAction.DownloadSeason -> downloadSeason(action.storageIndex)
            is SeasonAction.CancelSeasonDownload -> cancelSeasonDownload()
            is SeasonAction.DeleteSeasonDownload -> deleteSeasonDownload()
            else -> Unit
        }
    }

    override fun onCleared() {
        super.onCleared()
        pollProgressJob?.cancel()
    }
}
