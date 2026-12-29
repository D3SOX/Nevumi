package me.d3sox.nevumi.storage

import androidx.room.Room
import java.io.File

fun openMusicStore(path: String): MusicStore {
    File(path).absoluteFile.parentFile?.mkdirs()
    return Room.databaseBuilder<MusicDatabase>(name = path).openStore()
}
