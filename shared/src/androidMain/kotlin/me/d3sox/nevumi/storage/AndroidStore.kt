package me.d3sox.nevumi.storage

import android.content.Context
import androidx.room.Room

fun openMusicStore(context: Context, name: String = "music-player.db"): MusicStore =
    Room.databaseBuilder<MusicDatabase>(context.applicationContext, context.getDatabasePath(name).absolutePath).openStore()
