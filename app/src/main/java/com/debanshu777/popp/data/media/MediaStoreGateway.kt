package com.debanshu777.popp.data.media

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.camera.core.ImageCapture
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central seam for all MediaStore *writes* (photos, videos, dual-recorded MP4). Holds the
 * `@ApplicationContext` so use cases / encoders don't have to. Bundles together the three
 * recurring needs:
 *  - ContentValues + RELATIVE_PATH + MIME scaffolding for image/video inserts
 *  - The CameraX `prepareRecording(context, ...)` Context dependency (hidden here)
 *  - Pending-video lifecycle for the dual-camera MediaMuxer path (Q-only IS_PENDING flag)
 *
 * Reads (gallery queries) stay in [LocalMediaRepository] — different role.
 */
@Singleton
class MediaStoreGateway @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    val contentResolver: ContentResolver get() = context.contentResolver
    val mainExecutor: Executor get() = ContextCompat.getMainExecutor(context)

    fun imageOutputOptions(
        name: String,
        orientationDegrees: Int,
    ): ImageCapture.OutputFileOptions {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            put(MediaStore.Images.Media.ORIENTATION, orientationDegrees)
        }
        return ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values,
        ).build()
    }

    fun videoOutputOptions(name: String): MediaStoreOutputOptions {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
        }
        return MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ).setContentValues(values).build()
    }

    /**
     * CameraX `VideoCapture.output.prepareRecording(context, ...)` needs an Android Context.
     * Hidden here so the use case stays Context-free.
     */
    fun prepareVideoRecording(
        capture: VideoCapture<Recorder>,
        options: MediaStoreOutputOptions,
    ): PendingRecording = capture.output.prepareRecording(context, options)

    /**
     * Insert a pending video row + open the MediaStore file descriptor for the dual-recording
     * MediaMuxer path. On Q+ the row is marked IS_PENDING=1 until [finalizePendingVideo] flips
     * it back. Pre-Q has no pending bit; the row is visible immediately and finalize is a no-op.
     *
     * Returns null on insert/openFd failure.
     */
    fun insertPendingVideo(name: String): PendingVideo? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            values,
        ) ?: return null
        val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: run {
            contentResolver.delete(uri, null, null)
            return null
        }
        return PendingVideo(uri, pfd)
    }

    /** Flip IS_PENDING=0 on Q+ so the row becomes visible. Pre-Q: no-op. */
    fun finalizePendingVideo(uri: Uri) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        contentResolver.update(uri, values, null, null)
    }

    data class PendingVideo(val uri: Uri, val fd: ParcelFileDescriptor)

    companion object {
        const val RELATIVE_PATH = "DCIM/Popp"
    }
}
