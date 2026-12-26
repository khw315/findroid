package dev.jdtech.jellyfin.syncplay

import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BufferRequestDto
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.JoinGroupRequestDto
import org.jellyfin.sdk.model.api.NewGroupRequestDto
import org.jellyfin.sdk.model.api.PingRequestDto
import org.jellyfin.sdk.model.api.PlayRequestDto
import org.jellyfin.sdk.model.api.ReadyRequestDto
import org.jellyfin.sdk.model.api.SeekRequestDto
import org.jellyfin.sdk.model.api.SyncPlayUserAccessType

class SyncPlayRepository(
    private val jellyfinApi: JellyfinApi,
    private val appPreferences: AppPreferences,
) {
    private fun isOffline(): Boolean = appPreferences.getValue(appPreferences.offlineMode)

    suspend fun getSyncPlayAccess(): SyncPlayUserAccessType =
        withContext(Dispatchers.IO) {
            if (isOffline()) return@withContext SyncPlayUserAccessType.NONE
            try {
                jellyfinApi.userApi.getCurrentUser().content.policy?.syncPlayAccess
                    ?: SyncPlayUserAccessType.NONE
            } catch (_: Exception) {
                SyncPlayUserAccessType.NONE
            }
        }

    suspend fun getSyncPlayGroups(): List<GroupInfoDto> =
        withContext(Dispatchers.IO) {
            if (isOffline()) return@withContext emptyList()
            jellyfinApi.syncPlayApi.syncPlayGetGroups().content
        }

    suspend fun createSyncPlayGroup(groupName: String = ""): GroupInfoDto? =
        withContext(Dispatchers.IO) {
            if (isOffline()) return@withContext null
            val resolvedName =
                groupName.ifBlank {
                    val userName =
                        try {
                            jellyfinApi.userApi.getCurrentUser().content.name
                        } catch (_: Exception) {
                            null
                        }
                    if (!userName.isNullOrBlank()) "$userName's group" else "SyncPlay group"
                }
            jellyfinApi.syncPlayApi
                .syncPlayCreateGroup(NewGroupRequestDto(groupName = resolvedName))
                .content
        }

    suspend fun joinSyncPlayGroup(groupId: UUID) {
        if (isOffline()) return
        withContext(Dispatchers.IO) {
            jellyfinApi.syncPlayApi.syncPlayJoinGroup(JoinGroupRequestDto(groupId = groupId))
        }
    }

    suspend fun leaveSyncPlayGroup() {
        if (isOffline()) return
        withContext(Dispatchers.IO) { jellyfinApi.syncPlayApi.syncPlayLeaveGroup() }
    }

    suspend fun syncPlayPause() {
        if (isOffline()) return
        withContext(Dispatchers.IO) { jellyfinApi.syncPlayApi.syncPlayPause() }
    }

    suspend fun syncPlayUnpause() {
        if (isOffline()) return
        withContext(Dispatchers.IO) { jellyfinApi.syncPlayApi.syncPlayUnpause() }
    }

    suspend fun syncPlaySeek(positionTicks: Long) {
        if (isOffline()) return
        withContext(Dispatchers.IO) {
            jellyfinApi.syncPlayApi.syncPlaySeek(SeekRequestDto(positionTicks = positionTicks))
        }
    }

    suspend fun syncPlayStop() {
        if (isOffline()) return
        withContext(Dispatchers.IO) { jellyfinApi.syncPlayApi.syncPlayStop() }
    }

    suspend fun syncPlayReady(
        `when`: LocalDateTime,
        positionTicks: Long,
        isPlaying: Boolean,
        playlistItemId: UUID,
    ) {
        if (isOffline()) return
        withContext(Dispatchers.IO) {
            jellyfinApi.syncPlayApi.syncPlayReady(
                ReadyRequestDto(
                    `when` = `when`,
                    positionTicks = positionTicks,
                    isPlaying = isPlaying,
                    playlistItemId = playlistItemId,
                ),
            )
        }
    }

    suspend fun syncPlayBuffering(
        `when`: LocalDateTime,
        positionTicks: Long,
        isPlaying: Boolean,
        playlistItemId: UUID,
    ) {
        if (isOffline()) return
        withContext(Dispatchers.IO) {
            jellyfinApi.syncPlayApi.syncPlayBuffering(
                BufferRequestDto(
                    `when` = `when`,
                    positionTicks = positionTicks,
                    isPlaying = isPlaying,
                    playlistItemId = playlistItemId,
                ),
            )
        }
    }

    suspend fun syncPlayPing(pingMs: Long) {
        if (isOffline()) return
        withContext(Dispatchers.IO) {
            jellyfinApi.syncPlayApi.syncPlayPing(PingRequestDto(ping = pingMs))
        }
    }

    suspend fun syncPlaySetNewQueue(
        playingQueue: List<UUID>,
        playingItemPosition: Int = 0,
        startPositionTicks: Long = 0L,
    ) {
        if (isOffline()) return
        withContext(Dispatchers.IO) {
            jellyfinApi.syncPlayApi.syncPlaySetNewQueue(
                PlayRequestDto(
                    playingQueue = playingQueue,
                    playingItemPosition = playingItemPosition,
                    startPositionTicks = startPositionTicks,
                ),
            )
        }
    }
}
