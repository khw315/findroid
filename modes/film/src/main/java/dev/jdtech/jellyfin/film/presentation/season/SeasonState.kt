package dev.jdtech.jellyfin.film.presentation.season

import android.app.DownloadManager
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidSeason
import dev.jdtech.jellyfin.models.UiText

data class SeasonDownloadState(
    val status: Int = 0,
    val progress: Float = 0f,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val isAllDownloaded: Boolean = false,
    val hasAnyDownloaded: Boolean = false,
    val canDownloadAny: Boolean = false,
    val errorText: UiText? = null,
) {
    val isDownloading: Boolean
        get() =
            status in
                listOf(
                    DownloadManager.STATUS_PENDING,
                    DownloadManager.STATUS_RUNNING,
                    DownloadManager.STATUS_PAUSED,
                    DownloadManager.STATUS_FAILED,
                )
}

data class SeasonState(
    val season: FindroidSeason? = null,
    val episodes: List<FindroidEpisode> = emptyList(),
    val downloadState: SeasonDownloadState = SeasonDownloadState(),
    val error: Exception? = null,
)
