package dev.jdtech.jellyfin.film.presentation.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.core.Constants
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.models.CollectionSection
import dev.jdtech.jellyfin.models.FindroidMovie
import dev.jdtech.jellyfin.models.FindroidShow
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.utils.Downloader
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DownloadsState(
    val sections: List<CollectionSection> = emptyList(),
    val selectedIds: Set<UUID> = emptySet(),
    val isLoading: Boolean = false,
    val isDeleting: Boolean = false,
    val error: Exception? = null,
) {
    val isSelectionMode: Boolean
        get() = selectedIds.isNotEmpty()
}

@HiltViewModel
class DownloadsViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    private val downloader: Downloader,
) : ViewModel() {
    private val _state = MutableStateFlow(DownloadsState())
    val state = _state.asStateFlow()

    fun loadItems() {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }

            try {
                val items = repository.getDownloads()

                val sections = mutableListOf<CollectionSection>()

                withContext(Dispatchers.Default) {
                    CollectionSection(
                            Constants.FAVORITE_TYPE_MOVIES,
                            UiText.StringResource(CoreR.string.movies_label),
                            items.filterIsInstance<FindroidMovie>(),
                        )
                        .let {
                            if (it.items.isNotEmpty()) {
                                sections.add(it)
                            }
                        }
                    CollectionSection(
                            Constants.FAVORITE_TYPE_SHOWS,
                            UiText.StringResource(CoreR.string.shows_label),
                            items.filterIsInstance<FindroidShow>(),
                        )
                        .let {
                            if (it.items.isNotEmpty()) {
                                sections.add(it)
                            }
                        }
                }

                val validIds = sections.flatMap { section -> section.items.map { it.id } }.toSet()
                _state.update { current ->
                    current.copy(
                        isLoading = false,
                        sections = sections,
                        selectedIds = current.selectedIds.intersect(validIds),
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(isLoading = false, error = e) }
            }
        }
    }

    fun toggleSelection(itemId: UUID) {
        _state.update { current ->
            val updated =
                if (itemId in current.selectedIds) {
                    current.selectedIds - itemId
                } else {
                    current.selectedIds + itemId
                }
            current.copy(selectedIds = updated)
        }
    }

    fun selectAll() {
        _state.update { current ->
            val allIds = current.sections.flatMap { section -> section.items.map { it.id } }.toSet()
            current.copy(selectedIds = allIds)
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selectedIds = emptySet()) }
    }

    fun deleteSelected() {
        val selected = _state.value.selectedIds
        if (selected.isEmpty() || _state.value.isDeleting) return

        viewModelScope.launch {
            _state.update { it.copy(isDeleting = true) }
            try {
                val allItems = _state.value.sections.flatMap { it.items }
                val itemsToDelete = allItems.filter { it.id in selected }
                for (item in itemsToDelete) {
                    when (item) {
                        is FindroidMovie -> {
                            item.sources
                                .filter { it.type == FindroidSourceType.LOCAL }
                                .forEach { source -> downloader.deleteItem(item, source) }
                        }
                        is FindroidShow -> {
                            downloader.deleteShowDownloads(item.id)
                        }
                    }
                }
            } finally {
                _state.update { it.copy(selectedIds = emptySet(), isDeleting = false) }
                loadItems()
            }
        }
    }
}
