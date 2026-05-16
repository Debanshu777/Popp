package com.debanshu777.popp.ui.features.gallery.usecase

import com.debanshu777.popp.data.media.MediaDescriptor
import com.debanshu777.popp.data.media.MediaRepository
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Deletes a single media item via the repository. Returns true on success, false on
 * provider-reported failure or on exception. ContentResolver.delete is blocking → IO
 * dispatcher.
 */
class DeleteMediaUseCase @Inject constructor(
    private val mediaRepository: MediaRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    suspend operator fun invoke(media: MediaDescriptor.Content): Boolean =
        withContext(ioDispatcher) {
            runCatching { mediaRepository.deleteMedia(media) }.getOrDefault(false)
        }
}
