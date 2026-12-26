package app.tube

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.File

/** Playback of a downloaded video; the files themselves are managed in Rust. */
fun offlineMediaSource(folder: File): MediaSource {
    val (video, audio) = listOf("video", "audio").map { name ->
        val item = MediaItem.fromUri(Uri.fromFile(File(folder, name)))
        ProgressiveMediaSource.Factory(FileDataSource.Factory()).createMediaSource(item)
    }
    return MergingMediaSource(video, audio)
}
