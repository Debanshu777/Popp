package com.debanshu777.popp.data.media

import android.graphics.Bitmap
import android.net.Uri

sealed interface MediaDescriptor {
    data object None : MediaDescriptor

    sealed interface Content : MediaDescriptor {
        val uri: Uri
        val thumbnail: Bitmap?
        val dateAdded: Long

        data class Image(
            override val uri: Uri,
            override val thumbnail: Bitmap?,
            override val dateAdded: Long
        ) : Content

        data class Video(
            override val uri: Uri,
            override val thumbnail: Bitmap?,
            override val dateAdded: Long
        ) : Content
    }
}
