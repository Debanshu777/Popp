package com.debanshu777.popp.ui.features.gallery

import com.debanshu777.popp.data.media.MediaDescriptor

data class GalleryUiState(
    val media: List<MediaDescriptor.Content> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null
) {
    val isEmpty: Boolean
        get() = !isLoading && media.isEmpty()
}
