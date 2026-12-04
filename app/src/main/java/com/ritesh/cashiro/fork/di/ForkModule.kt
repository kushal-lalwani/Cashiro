package com.ritesh.cashiro.fork.di

import android.content.Context
import androidx.room.Room
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ForkMigrations
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object ForkModule {
    @Provides
    @Singleton
    fun provideForkDatabase(@ApplicationContext context: Context): ForkDatabase =
        Room.databaseBuilder(context, ForkDatabase::class.java, ForkDatabase.NAME)
            .addMigrations(*ForkMigrations.ALL)
            .build()
}
