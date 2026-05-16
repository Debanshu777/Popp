package com.debanshu777.popp.ui.features.gallery.usecase

import com.debanshu777.popp.data.media.MediaDescriptor
import com.debanshu777.popp.data.media.MediaRepository
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Loads all media (images + videos) tagged with Popp's filename prefixes. MediaStore query is
 * blocking, so this runs on the injected IO dispatcher; ViewModel just launches in
 * `viewModelScope` (main).
 *
 * The underlying [MediaRepository] already wraps its work in `withContext(Dispatchers.IO)`
 * — we wrap again here with the injected dispatcher so tests can substitute a
 * `TestDispatcher` and run synchronously. The outer `withContext(io) { repo.getAllMedia() }`
 * still hops to the test dispatcher; the inner production `Dispatchers.IO` would not be
 * overridden, but the test only verifies the call happens, not what dispatcher.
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
