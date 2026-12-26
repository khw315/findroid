package dev.jdtech.jellyfin.repository

import androidx.paging.PagingData
import dev.jdtech.jellyfin.models.FindroidCollection
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidMovie
import dev.jdtech.jellyfin.models.FindroidPerson
import dev.jdtech.jellyfin.models.FindroidSeason
import dev.jdtech.jellyfin.models.FindroidSegment
import dev.jdtech.jellyfin.models.FindroidShow
import dev.jdtech.jellyfin.models.FindroidSource
import dev.jdtech.jellyfin.models.PlaybackResolution
import dev.jdtech.jellyfin.models.SortBy
import dev.jdtech.jellyfin.models.SortOrder
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.UserConfiguration

class SwitchingJellyfinRepository(
    private val online: JellyfinRepositoryImpl,
    private val offline: JellyfinRepositoryOfflineImpl,
    private val appPreferences: AppPreferences,
) : JellyfinRepository {
    private val active: JellyfinRepository
        get() =
            if (appPreferences.getValue(appPreferences.offlineMode)) {
                offline
            } else {
                online
            }

    override suspend fun getPublicSystemInfo(): PublicSystemInfo = active.getPublicSystemInfo()

    override suspend fun getUserViews(): List<BaseItemDto> = active.getUserViews()

    override suspend fun getEpisode(itemId: UUID): FindroidEpisode = active.getEpisode(itemId)

    override suspend fun getMovie(itemId: UUID): FindroidMovie = active.getMovie(itemId)

    override suspend fun getShow(itemId: UUID): FindroidShow = active.getShow(itemId)

    override suspend fun getSeason(itemId: UUID): FindroidSeason = active.getSeason(itemId)

    override suspend fun getLibraries(): List<FindroidCollection> = active.getLibraries()

    override suspend fun getItem(itemId: UUID): FindroidItem? = active.getItem(itemId)

    override suspend fun getItems(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
        startIndex: Int?,
        limit: Int?,
    ): List<FindroidItem> =
        active.getItems(
            parentId = parentId,
            includeTypes = includeTypes,
            recursive = recursive,
            sortBy = sortBy,
            sortOrder = sortOrder,
            startIndex = startIndex,
            limit = limit,
        )

    override suspend fun getItemsPaging(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
    ): Flow<PagingData<FindroidItem>> =
        active.getItemsPaging(
            parentId = parentId,
            includeTypes = includeTypes,
            recursive = recursive,
            sortBy = sortBy,
            sortOrder = sortOrder,
        )

    override suspend fun getPerson(personId: UUID): FindroidPerson = active.getPerson(personId)

    override suspend fun getPersonItems(
        personIds: List<UUID>,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
    ): List<FindroidItem> = active.getPersonItems(personIds, includeTypes, recursive)

    override suspend fun getFavoriteItems(): List<FindroidItem> = active.getFavoriteItems()

    override suspend fun getSearchItems(query: String): List<FindroidItem> =
        active.getSearchItems(query)

    override suspend fun getSuggestions(): List<FindroidItem> = active.getSuggestions()

    override suspend fun getResumeItems(): List<FindroidItem> = active.getResumeItems()

    override suspend fun getLatestMedia(parentId: UUID): List<FindroidItem> =
        active.getLatestMedia(parentId)

    override suspend fun getSeasons(seriesId: UUID, offline: Boolean): List<FindroidSeason> =
        active.getSeasons(seriesId, offline)

    override suspend fun getNextUp(seriesId: UUID?): List<FindroidEpisode> =
        active.getNextUp(seriesId)

    override suspend fun getEpisodes(
        seriesId: UUID,
        seasonId: UUID,
        fields: List<ItemFields>?,
        startItemId: UUID?,
        limit: Int?,
        offline: Boolean,
    ): List<FindroidEpisode> =
        active.getEpisodes(seriesId, seasonId, fields, startItemId, limit, offline)

    override suspend fun getMediaSources(itemId: UUID, includePath: Boolean): List<FindroidSource> =
        active.getMediaSources(itemId, includePath)

    override suspend fun getPlaybackResolution(
        itemId: UUID,
        mediaSourceId: String?,
        deviceProfile: DeviceProfile,
        maxStreamingBitrate: Int?,
        startTimeTicks: Long?,
    ): PlaybackResolution? =
        active.getPlaybackResolution(
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            deviceProfile = deviceProfile,
            maxStreamingBitrate = maxStreamingBitrate,
            startTimeTicks = startTimeTicks,
        )

    override suspend fun getStreamUrl(itemId: UUID, mediaSourceId: String): String =
        active.getStreamUrl(itemId, mediaSourceId)

    override suspend fun authorizeQuickConnect(code: String): Boolean =
        active.authorizeQuickConnect(code)

    override suspend fun getCurrentUserPrimaryImageTag(): String? =
        active.getCurrentUserPrimaryImageTag()

    override suspend fun getSegments(itemId: UUID): List<FindroidSegment> =
        active.getSegments(itemId)

    override suspend fun getTrickplayData(itemId: UUID, width: Int, index: Int): ByteArray? =
        active.getTrickplayData(itemId, width, index)

    override suspend fun postCapabilities() = active.postCapabilities()

    override suspend fun postPlaybackStart(
        itemId: UUID,
        playMethod: PlayMethod,
        playSessionId: String?,
        mediaSourceId: String?,
    ) = active.postPlaybackStart(itemId, playMethod, playSessionId, mediaSourceId)

    override suspend fun postPlaybackStop(
        itemId: UUID,
        positionTicks: Long,
        playedPercentage: Int,
        playSessionId: String?,
        mediaSourceId: String?,
    ) = active.postPlaybackStop(itemId, positionTicks, playedPercentage, playSessionId, mediaSourceId)

    override suspend fun postPlaybackProgress(
        itemId: UUID,
        positionTicks: Long,
        isPaused: Boolean,
        playMethod: PlayMethod,
        playSessionId: String?,
        mediaSourceId: String?,
    ) =
        active.postPlaybackProgress(
            itemId = itemId,
            positionTicks = positionTicks,
            isPaused = isPaused,
            playMethod = playMethod,
            playSessionId = playSessionId,
            mediaSourceId = mediaSourceId,
        )

    override suspend fun pingPlaybackSession(playSessionId: String) =
        active.pingPlaybackSession(playSessionId)

    override suspend fun markAsFavorite(itemId: UUID) = active.markAsFavorite(itemId)

    override suspend fun unmarkAsFavorite(itemId: UUID) = active.unmarkAsFavorite(itemId)

    override suspend fun markAsPlayed(itemId: UUID) = active.markAsPlayed(itemId)

    override suspend fun markAsUnplayed(itemId: UUID) = active.markAsUnplayed(itemId)

    override fun getBaseUrl(): String = active.getBaseUrl()

    override suspend fun updateDeviceName(name: String) = active.updateDeviceName(name)

    override suspend fun getUserConfiguration(): UserConfiguration? = active.getUserConfiguration()

    override suspend fun getDownloads(): List<FindroidItem> = active.getDownloads()

    override fun getUserId(): UUID = active.getUserId()
}
