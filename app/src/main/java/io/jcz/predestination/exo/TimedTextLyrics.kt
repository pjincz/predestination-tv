package io.jcz.predestination.exo

import android.content.Context
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ExtractorsFactory
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer

internal object TimedTextLyrics {
    fun read(context: Context, uri: Uri, ordinal: Int): EmbeddedLyrics {
        val extractor = MediaExtractorCompat(
            ExtractorsFactory { arrayOf(Mp4Extractor(Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA)) },
            DefaultDataSource.Factory(context)
        )
        try {
            extractor.setDataSource(uri, 0L)
            val tracks = (0 until extractor.trackCount).filter {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "application/x-quicktime-tx3g" ||
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "text/3gpp"
            }
            extractor.selectTrack(tracks[ordinal])
            val sample = ByteBuffer.allocate(256 * 1024)
            val lines = mutableListOf<LyricLine>()
            while (extractor.sampleTime >= 0 && !Thread.currentThread().isInterrupted) {
                sample.clear()
                val size = extractor.readSampleData(sample, 0)
                if (size < 0) break
                if (size >= 2) {
                    val length = sample.getShort(0).toInt() and 0xffff
                    if (length in 1..(size - 2)) {
                        val bytes = ByteArray(length)
                        sample.position(2)
                        sample.get(bytes)
                        val bom = length >= 2 && ((bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()) ||
                            (bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()))
                        val text = String(bytes, if (bom) Charsets.UTF_16 else Charsets.UTF_8).trim()
                        if (text.isNotEmpty()) lines.add(LyricLine(extractor.sampleTime / 1000, text))
                    }
                }
                if (!extractor.advance()) break
            }
            return EmbeddedLyrics(lines)
        } finally {
            extractor.release()
        }
    }
}
