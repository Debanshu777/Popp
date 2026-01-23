package com.debanshu777.popp.di

import com.debanshu777.popp.data.media.LocalMediaRepository
import com.debanshu777.popp.data.media.MediaRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
interface MediaModule {
    @Binds
    @Singleton
    fun bindsMediaRepository(
        localMediaRepository: LocalMediaRepository
    ): MediaRepository
}
