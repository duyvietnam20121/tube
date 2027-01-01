package app.tube

import android.net.Uri
import android.os.SystemClock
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
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import java.util.concurrent.atomic.AtomicInteger
import java.io.IOException
import uniffi.ffi.MediaPiece
import uniffi.ffi.Player as Session

/** Exposes one track of a session as a sequential byte stream. */
private class SabrDataSource(
    private val session: Session,
    private val video: Boolean,
    private val isCurrent: () -> Boolean,
) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var chunk = ByteArray(0)
    private var offset = 0
    private var received = false

    override fun open(dataSpec: DataSpec): Long {
        if (!isCurrent()) throw IOException("Replaced by a newer source")
        // TimeSeekMap encodes a seek target as position = milliseconds + 1.
        if (dataSpec.position > 0) session.seekTrack(video, dataSpec.position - 1)
        chunk = ByteArray(0)
        offset = 0
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (this.offset == chunk.size) {
            if (!isCurrent()) throw IOException("Replaced by a newer source")
            val piece = try {
                val asked = SystemClock.elapsedRealtime()
                session.nextPiece(video).also {
                    val waited = SystemClock.elapsedRealtime() - asked
                    // Shows which track starves the player, and for how long.
                    if (waited > 2_000) {
                        Log.w("Tube", "${if (video) "video" else "audio"} data took $waited ms")
                    }
                }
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

private class TimeSeekMap(private val durationUs: Long) : SeekMap {
    override fun isSeekable() = true
    override fun getDurationUs() = durationUs
    override fun getSeekPoints(timeUs: Long) =
        SeekMap.SeekPoints(SeekPoint(timeUs, timeUs / 1000 + 1))
}

/** Makes a stream seekable by time, parsing from scratch after each jump. */
private class SeekableExtractor(
    private var inner: Extractor,
    private val durationUs: Long,
) : Extractor {
    private lateinit var output: ExtractorOutput

    override fun sniff(input: ExtractorInput) = inner.sniff(input)

    override fun init(output: ExtractorOutput) {
        this.output = object : ExtractorOutput by output {
            override fun seekMap(seekMap: SeekMap) = output.seekMap(TimeSeekMap(durationUs))
        }
        inner.init(this.output)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder) =
        inner.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) {
        if (position == 0L) return inner.seek(position, timeUs)
        // The new data starts with its init segment, so it is parsed like a new file.
        val type = inner.javaClass
        inner.release()
        inner = DefaultExtractorsFactory().createExtractors().first { it.javaClass == type }
        inner.init(output)
    }

    override fun release() = inner.release()
}

/** Builds media sources over one session; only the newest one may read from it. */
class SabrStream(val session: Session) {
    private val generation = AtomicInteger()

    fun mediaSource(title: String): MediaSource {
        val mine = generation.incrementAndGet()
        val durationUs = session.durationMs() * 1000
        val extractors = ExtractorsFactory {
            DefaultExtractorsFactory().createExtractors()
                .map { SeekableExtractor(it, durationUs) as Extractor }
                .toTypedArray()
        }
        fun track(video: Boolean): MediaSource {
            val item = MediaItem.Builder()
                .setUri("sabr://${if (video) "video" else "audio"}")
                .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
                .build()
            val factory = DataSource.Factory {
                SabrDataSource(session, video) { generation.get() == mine }
            }
            return ProgressiveMediaSource.Factory(factory, extractors).createMediaSource(item)
        }
        return MergingMediaSource(track(true), track(false))
    }

    /** Stops the current source and moves the session; follow with a new [mediaSource]. */
    fun seek(ms: Long) {
        generation.incrementAndGet()
        session.seek(ms)
    }
}
