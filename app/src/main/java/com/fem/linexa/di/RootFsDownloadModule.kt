package com.fem.linexa.di

import android.content.Context
import com.fem.linexa.service.distro.RootFsDownloadStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

/**
 * Persistent RootFS archive storage lives in internal app storage, not in
 * `cacheDir`: a completed download is a re-installable artifact and the OS may
 * evict cache files at any time.
 */
@Module
@InstallIn(SingletonComponent::class)
object RootFsDownloadModule {

    @Provides
    @Singleton
    fun provideRootFsDownloadStore(
        @ApplicationContext context: Context
    ): RootFsDownloadStore =
        RootFsDownloadStore(File(context.filesDir, RootFsDownloadStore.ROOT_DIR_NAME))
}
