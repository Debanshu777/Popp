package com.debanshu777.popp.ui.features.gallery

import com.debanshu777.popp.data.media.MediaDescriptor

data class GalleryUiState(
    val media: List<MediaDescriptor.Content> = emptyList(),
    val segmentedMedia: Map<String, List<MediaDescriptor.Content>> = emptyMap(),
    val viewMode: GalleryViewMode = GalleryViewMode.DAILY,
    val isLoading: Boolean = false,
    val error: String? = null
) {
    val isEmpty: Boolean
        get() = !isLoading && media.isEmpty()
}

enum class GalleryViewMode {
    DAILY, MONTHLY
}
