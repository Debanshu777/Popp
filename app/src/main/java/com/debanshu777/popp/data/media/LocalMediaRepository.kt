package com.debanshu777.popp.data.media

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "LocalMediaRepository"

class LocalMediaRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : MediaRepository {
    private val contentResolver: ContentResolver = context.contentResolver

    override suspend fun getAllMedia(): List<MediaDescriptor.Content> = withContext(Dispatchers.IO) {
        val images = getImages()
        val videos = getVideos()
        (images + videos).sortedByDescending { it.dateAdded }
    }

    override suspend fun getImages(): List<MediaDescriptor.Content.Image> = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED
        )

        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("${MediaConstants.IMAGE_PREFIX}%")

        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

        val images = mutableListOf<MediaDescriptor.Content.Image>()

        runCatching {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dateAddedColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    val dateAdded = cursor.getLong(dateAddedColumn)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id
                    )

                    val thumbnail = getThumbnail(uri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                    images.add(MediaDescriptor.Content.Image(uri, thumbnail, dateAdded))
                }
            } ?: Log.e(TAG, "Failed to query images")
        }.onFailure { Log.e(TAG, "Error querying images", it) }

        images
    }

    override suspend fun getVideos(): List<MediaDescriptor.Content.Video> = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED
        )

        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("${MediaConstants.VIDEO_PREFIX}%")

        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

        val videos = mutableListOf<MediaDescriptor.Content.Video>()

        runCatching {
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dateAddedColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    val dateAdded = cursor.getLong(dateAddedColumn)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    )

                    val thumbnail = getThumbnail(uri, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                    videos.add(MediaDescriptor.Content.Video(uri, thumbnail, dateAdded))
                }
            } ?: Log.e(TAG, "Failed to query videos")
        }.onFailure { Log.e(TAG, "Error querying videos", it) }

        videos
    }

    override suspend fun deleteMedia(mediaDescriptor: MediaDescriptor.Content): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val deleted = contentResolver.delete(mediaDescriptor.uri, null, null) >= 1
                if (deleted) {
                    Log.d(TAG, "Deleted media: ${mediaDescriptor.uri}")
                } else {
                    Log.w(TAG, "Failed to delete media: ${mediaDescriptor.uri}")
                }
                deleted
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting media: ${mediaDescriptor.uri}", e)
                false
            }
        }

    private suspend fun getThumbnail(uri: Uri, collectionUri: Uri): Bitmap? =
        withContext(Dispatchers.IO) {
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
                Log.e(TAG, "URI is not managed by a content provider")
                return@withContext null
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentResolver.loadThumbnail(uri, Size(640, 480), null)
                } else {
                    if (collectionUri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                        MediaStore.Images.Thumbnails.getThumbnail(
                            contentResolver,
                            ContentUris.parseId(uri),
                            MediaStore.Images.Thumbnails.MINI_KIND,
                            null
                        )
                    } else { // Video
                        MediaStore.Video.Thumbnails.getThumbnail(
                            contentResolver,
                            ContentUris.parseId(uri),
                            MediaStore.Video.Thumbnails.MINI_KIND,
                            null
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error retrieving thumbnail: ${e.message}", e)
                null
            }
        }
}
