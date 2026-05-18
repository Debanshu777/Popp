package com.debanshu777.popp.di

import com.debanshu777.popp.di.qualifiers.DefaultDispatcher
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Singleton-scoped dispatchers. Inject `@IoDispatcher` / `@DefaultDispatcher` instead of
 * referencing `Dispatchers.IO` directly so tests can substitute a test dispatcher.
 */
@Module
@InstallIn(SingletonComponent::class)
object DispatcherModule {
    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default
}
