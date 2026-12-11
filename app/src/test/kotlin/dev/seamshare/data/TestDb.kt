package dev.seamshare.data

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider

/** A fresh in-memory [SeamDb] with the same driver the app uses. */
fun inMemoryDb(): SeamDb =
    Room.inMemoryDatabaseBuilder<SeamDb>(ApplicationProvider.getApplicationContext<Context>())
        .setDriver(AndroidSQLiteDriver())
        .build()
