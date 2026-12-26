package dev.jdtech.jellyfin.film.presentation.syncplay

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidMovie
import dev.jdtech.jellyfin.models.FindroidSeason
import dev.jdtech.jellyfin.models.FindroidShow
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.syncplay.SyncPlayEvent
import dev.jdtech.jellyfin.syncplay.SyncPlayManager
import dev.jdtech.jellyfin.syncplay.SyncPlayRepository
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupStateType
import org.jellyfin.sdk.model.api.SyncPlayUserAccessType
import timber.log.Timber

data class SyncPlayUiState(
    val syncPlayAccess: SyncPlayUserAccessType = SyncPlayUserAccessType.NONE,
    val syncPlayGroups: List<GroupInfoDto> = emptyList(),
    val activeSyncPlayGroupId: UUID? = null,
    val isLoading: Boolean = false,
    val isCreatingGroup: Boolean = false,
    val joiningGroupId: UUID? = null,
    val error: String? = null,
) {
    val canUseSyncPlay: Boolean
        get() = syncPlayAccess != SyncPlayUserAccessType.NONE

    val canCreateGroup: Boolean
        get() = syncPlayAccess == SyncPlayUserAccessType.CREATE_AND_JOIN_GROUPS
}

sealed interface SyncPlayUiEvent {
    data class OpenPlayer(
        val itemId: UUID,
        val itemKind: BaseItemKind,
        val startPositionMs: Long? = null,
    ) : SyncPlayUiEvent
}

@HiltViewModel
class SyncPlayViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    private val syncPlayRepository: SyncPlayRepository,
    private val syncPlayManager: SyncPlayManager,
) : ViewModel() {
    private val _state =
        MutableStateFlow(
            SyncPlayUiState(activeSyncPlayGroupId = syncPlayManager.state.value.groupId),
        )
    val state = _state.asStateFlow()

    private val _events = MutableSharedFlow<SyncPlayUiEvent>(extraBufferCapacity = 0)
    val events = _events.asSharedFlow()

    private var isJoiningGroup: Boolean = false
    private var hasLoadedGroupsOnce: Boolean = false

    init {
        viewModelScope.launch {
            loadSyncPlayAccess()
            refresh(silent = true)
        }
        viewModelScope.launch {
            syncPlayManager.state.collect { syncState ->
                _state.value =
                    _state.value.copy(
                        activeSyncPlayGroupId = syncState.groupId,
                        syncPlayGroups = sortGroups(_state.value.syncPlayGroups, syncState.groupId),
                    )
                if (!syncState.isInGroup) {
                    syncPlayManager.lastOpenedPlaylistItemId = null
                    syncPlayManager.lastOpenedItemId = null
                }
            }
        }
        viewModelScope.launch {
            syncPlayManager.events.filterIsInstance<SyncPlayEvent.PlayQueue>().collect { event ->
                if (
                    isJoiningGroup ||
                        syncPlayManager.isPlayerActive ||
                        event.playlistItemId == syncPlayManager.lastOpenedPlaylistItemId ||
                        event.itemId == syncPlayManager.lastOpenedItemId
                ) {
                    syncPlayManager.lastOpenedPlaylistItemId = event.playlistItemId
                    syncPlayManager.lastOpenedItemId = event.itemId
                    return@collect
                }
                syncPlayManager.lastOpenedPlaylistItemId = event.playlistItemId
                syncPlayManager.lastOpenedItemId = event.itemId
                if (_events.subscriptionCount.value > 0) {
                    val itemKind = resolveItemKind(event.itemId)
                    _events.emit(
                        SyncPlayUiEvent.OpenPlayer(
                            itemId = event.itemId,
                            itemKind = itemKind,
                            startPositionMs = event.startPositionMs,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun loadSyncPlayAccess() {
        val access = syncPlayRepository.getSyncPlayAccess()
        _state.value = _state.value.copy(syncPlayAccess = access)
    }

    fun refresh(silent: Boolean = false) {
        viewModelScope.launch {
            if (!silent && !hasLoadedGroupsOnce) {
                _state.value = _state.value.copy(isLoading = true, error = null)
            } else {
                _state.value = _state.value.copy(error = null)
            }
            try {
                if (!silent) {
                    loadSyncPlayAccess()
                }
                val activeId = syncPlayManager.state.value.groupId
                val groups = sortGroups(syncPlayRepository.getSyncPlayGroups(), activeId)
                hasLoadedGroupsOnce = true
                _state.value =
                    _state.value.copy(
                        syncPlayGroups = groups,
                        activeSyncPlayGroupId = activeId,
                        isLoading = false,
                    )
            } catch (e: Exception) {
                Timber.e(e)
                _state.value = _state.value.copy(isLoading = false, error = e.localizedMessage)
            }
        }
    }

    fun createSyncPlayGroup() {
        if (!_state.value.canCreateGroup || _state.value.isCreatingGroup) return
        viewModelScope.launch {
            _state.value = _state.value.copy(isCreatingGroup = true, error = null)
            try {
                syncPlayManager.syncServerClock(samples = 2)
                syncPlayManager.startListening()
                val createdGroup = syncPlayRepository.createSyncPlayGroup()
                val activeId = createdGroup?.groupId
                val groups = sortGroups(syncPlayRepository.getSyncPlayGroups(), activeId)
                if (activeId != null) {
                    syncPlayManager.onJoinedGroup(activeId)
                }
                _state.value =
                    _state.value.copy(
                        syncPlayGroups = groups,
                        activeSyncPlayGroupId = activeId,
                        isCreatingGroup = false,
                    )
            } catch (e: Exception) {
                Timber.e(e)
                _state.value =
                    _state.value.copy(isCreatingGroup = false, error = e.localizedMessage)
            }
        }
    }

    fun joinSyncPlayGroup(
        groupId: UUID,
        fallbackItemId: UUID? = null,
        fallbackItemKind: BaseItemKind? = null,
    ) {
        if (!_state.value.canUseSyncPlay || _state.value.joiningGroupId != null) return
        viewModelScope.launch {
            isJoiningGroup = true
            _state.value = _state.value.copy(joiningGroupId = groupId, error = null)
            try {
                syncPlayManager.syncServerClock(samples = 2)
                syncPlayManager.startListening()
                val queueDeferred = async {
                    withTimeoutOrNull(1500L) {
                        syncPlayManager.events
                            .filterIsInstance<SyncPlayEvent.PlayQueue>()
                            .firstOrNull()
                    }
                }

                syncPlayRepository.joinSyncPlayGroup(groupId)
                syncPlayManager.onJoinedGroup(groupId)

                val queueEvent = queueDeferred.await()
                val groups = sortGroups(syncPlayRepository.getSyncPlayGroups(), groupId)
                val joinedGroup = groups.firstOrNull { it.groupId == groupId }
                val isGroupIdle = joinedGroup?.state == GroupStateType.IDLE

                _state.value =
                    _state.value.copy(
                        syncPlayGroups = groups,
                        activeSyncPlayGroupId = groupId,
                        joiningGroupId = null,
                    )

                if (queueEvent != null && !isGroupIdle) {
                    syncPlayManager.lastOpenedPlaylistItemId = queueEvent.playlistItemId
                    syncPlayManager.lastOpenedItemId = queueEvent.itemId
                    val targetKind =
                        if (queueEvent.itemId != fallbackItemId) {
                            resolveItemKind(queueEvent.itemId)
                        } else {
                            fallbackItemKind ?: resolveItemKind(queueEvent.itemId)
                        }
                    if (_events.subscriptionCount.value > 0) {
                        _events.emit(
                            SyncPlayUiEvent.OpenPlayer(
                                itemId = queueEvent.itemId,
                                itemKind = targetKind,
                                startPositionMs = queueEvent.startPositionMs,
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                Timber.e(e)
                _state.value = _state.value.copy(joiningGroupId = null, error = e.localizedMessage)
            } finally {
                isJoiningGroup = false
            }
        }
    }

    fun leaveSyncPlayGroup() {
        viewModelScope.launch {
            syncPlayManager.onLeftGroup()
            _state.value =
                _state.value.copy(
                    activeSyncPlayGroupId = null,
                    syncPlayGroups = sortGroups(_state.value.syncPlayGroups, null),
                )
            try {
                syncPlayRepository.leaveSyncPlayGroup()
                refresh(silent = true)
            } catch (e: Exception) {
                Timber.e(e)
                _state.value = _state.value.copy(error = e.localizedMessage)
            }
        }
    }

    private fun sortGroups(groups: List<GroupInfoDto>, activeId: UUID?): List<GroupInfoDto> =
        groups.sortedWith(
            compareByDescending<GroupInfoDto> { it.groupId == activeId }
                .thenBy { it.groupName.lowercase() },
        )

    private suspend fun resolveItemKind(itemId: UUID): BaseItemKind {
        return try {
            when (repository.getItem(itemId)) {
                is FindroidMovie -> BaseItemKind.MOVIE
                is FindroidEpisode -> BaseItemKind.EPISODE
                is FindroidSeason -> BaseItemKind.SEASON
                is FindroidShow -> BaseItemKind.SERIES
                else -> BaseItemKind.MOVIE
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to resolve BaseItemKind for SyncPlay item $itemId")
            BaseItemKind.MOVIE
        }
    }
}
