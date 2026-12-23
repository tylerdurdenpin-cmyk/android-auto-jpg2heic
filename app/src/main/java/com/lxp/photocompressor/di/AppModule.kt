package com.lxp.photocompressor.di

import android.content.Context
import androidx.room.Room
import com.lxp.photocompressor.data.db.AppDatabase
import com.lxp.photocompressor.data.db.CompressionStatDao
import com.lxp.photocompressor.data.db.LogEntryDao
import com.lxp.photocompressor.data.db.ProcessedFileDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "photocompressor.db").build()

    @Provides
    fun provideProcessedFileDao(db: AppDatabase): ProcessedFileDao = db.processedFileDao()

    @Provides
    fun provideStatDao(db: AppDatabase): CompressionStatDao = db.compressionStatDao()

    @Provides
    fun provideLogDao(db: AppDatabase): LogEntryDao = db.logEntryDao()
}