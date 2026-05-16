package com.debanshu777.popp.di

import com.debanshu777.popp.data.camera.CameraProviderRepository
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.camera.DefaultCameraProviderRepository
import com.debanshu777.popp.data.camera.DefaultCameraSessionRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
interface CameraDataModule {

    @Binds
    @Singleton
    fun bindsCameraProviderRepository(
        impl: DefaultCameraProviderRepository
    ): CameraProviderRepository

    @Binds
    @Singleton
    fun bindsCameraSessionRepository(
        impl: DefaultCameraSessionRepository
    ): CameraSessionRepository
}
