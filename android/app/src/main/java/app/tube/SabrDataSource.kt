package app.tube

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.IOException
import uniffi.ffi.MediaPiece
import uniffi.ffi.Player as Session

/** Exposes one track of a session as a sequential byte stream. */
private class SabrDataSource(
    private val session: Session,
    private val video: Boolean,
) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var chunk = ByteArray(0)
    private var offset = 0
    private var received = false

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position != 0L) throw IOException("The stream cannot be reopened mid-way")
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (this.offset == chunk.size) {
            val piece = try {
                session.nextPiece(video)
            } catch (e: Exception) {
                throw IOException(e)
            }
            when (piece) {
                is MediaPiece.Data -> {
                    if (!received) {
                        received = true
                        val track = if (video) "video" else "audio"
                        Log.i("Tube", "first $track data: ${piece.bytes.size} bytes")
                    }
                    chunk = piece.bytes
                    this.offset = 0
                }
                MediaPiece.End -> return C.RESULT_END_OF_INPUT
                MediaPiece.Interrupted -> throw IOException("Cancelled")
            }
        }
        val count = minOf(length, chunk.size - this.offset)
        chunk.copyInto(buffer, offset, this.offset, this.offset + count)
        this.offset += count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (uri != null) transferEnded()
        uri = null
    }
}

fun sabrMediaSource(session: Session, title: String): MediaSource {
    fun track(video: Boolean): MediaSource {
        val item = MediaItem.Builder()
            .setUri("sabr://${if (video) "video" else "audio"}")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
            .build()
        val factory = DataSource.Factory { SabrDataSource(session, video) }
        return ProgressiveMediaSource.Factory(factory).createMediaSource(item)
    }
    return MergingMediaSource(track(true), track(false))
}
