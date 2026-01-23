package com.debanshu777.popp.data.media

interface MediaRepository {
    suspend fun getAllMedia(): List<MediaDescriptor.Content>

    suspend fun getImages(): List<MediaDescriptor.Content.Image>

    suspend fun getVideos(): List<MediaDescriptor.Content.Video>

    suspend fun deleteMedia(mediaDescriptor: MediaDescriptor.Content): Boolean
}
