package com.debanshu777.popp.ui.features.gallery.usecase

import com.debanshu777.popp.data.media.MediaDescriptor
import com.debanshu777.popp.data.media.MediaRepository
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Loads all media tagged with Popp's filename prefixes. MediaStore query is blocking →
 * injected IO dispatcher (so tests can substitute a TestDispatcher).
 */
class LoadMediaUseCase @Inject constructor(
    private val mediaRepository: MediaRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    suspend operator fun invoke(): Result<List<MediaDescriptor.Content>> =
        runCatching {
            withContext(ioDispatcher) { mediaRepository.getAllMedia() }
        }
}
