package com.debanshu777.popp.ui.features.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.debanshu777.popp.data.media.MediaDescriptor
import com.debanshu777.popp.data.media.MediaRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class GalleryViewModel @Inject constructor(
    private val mediaRepository: MediaRepository
) : ViewModel() {
    private val _uiState = MutableStateFlow(GalleryUiState())
    val uiState: StateFlow<GalleryUiState> = _uiState.asStateFlow()

    init {
        loadMedia()
    }

    fun loadMedia() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                val media = mediaRepository.getAllMedia()
                _uiState.update {
                    it.copy(
                        media = media,
                        isLoading = false,
                        error = null
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        error = e.message ?: "Failed to load media"
                    )
                }
            }
        }
    }

    fun deleteMedia(mediaDescriptor: MediaDescriptor.Content) {
        viewModelScope.launch {
            val success = mediaRepository.deleteMedia(mediaDescriptor)
            if (success) {
                loadMedia()
            } else {
                _uiState.update {
                    it.copy(error = "Failed to delete media")
                }
            }
        }
    }
}
