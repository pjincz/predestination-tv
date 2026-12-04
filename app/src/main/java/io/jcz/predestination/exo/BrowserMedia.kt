package io.jcz.predestination.exo

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The reserved host lets the normal cast pipeline carry an ephemeral, seekable browser file. */
internal object BrowserMedia {
    const val HOST = "browser-file.invalid"
    const val BLOCK = 256 * 1024
    class File(val name: String, val size: Long, val fetch: (Long, Int) -> ByteArray)
    private val files = ConcurrentHashMap<String, File>()

    fun factory(context: android.content.Context): DataSource.Factory {
        val fallback = androidx.media3.datasource.DefaultDataSource.Factory(context)
        return DataSource.Factory { Source(fallback.createDataSource()) }
    }

    fun fileName(uri: String?) = uri?.let { files[it]?.name }

    fun register(file: File): String {
        val uri = Uri.Builder().scheme("https").authority(HOST)
            .appendPath(UUID.randomUUID().toString()).appendPath(file.name).build().toString()
        files[uri] = file
        return uri
    }

    fun forget(uri: String) { files.remove(uri) }

    /** Each loader has its own cursor. Seek/reopen never consumes another reader's bytes. */
    class Source(private val fallback: DataSource) : DataSource {
        private var local: File? = null
        private var uri: Uri? = null
        private var cursor = 0L
        private var end = 0L
        private var block = ByteArray(0)
        private var index = 0

        override fun open(spec: DataSpec): Long {
            if (spec.uri.host != HOST) return fallback.open(spec)
            val file = files[spec.uri.toString()] ?: throw IOException("Browser file is disconnected")
            if (spec.position > file.size) throw IOException("Position exceeds browser file size")
            uri = spec.uri
            local = file
            cursor = spec.position
            val available = file.size - cursor
            val length = if (spec.length == C.LENGTH_UNSET.toLong()) available else minOf(spec.length, available)
            end = cursor + length
            return length
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val file = local ?: return fallback.read(buffer, offset, length)
            if (length == 0) return 0
            if (cursor == end) return C.RESULT_END_OF_INPUT
            if (index == block.size) {
                val count = minOf(BLOCK.toLong(), end - cursor).toInt()
                block = file.fetch(cursor, count)
                if (block.size != count) throw IOException("Incomplete browser file block")
                index = 0
            }
            val count = minOf(length, block.size - index)
            block.copyInto(buffer, offset, index, index + count)
            index += count
            cursor += count
            return count
        }

        override fun getUri(): Uri? = uri ?: fallback.uri
        override fun getResponseHeaders() = if (local == null) fallback.responseHeaders else emptyMap()
        override fun addTransferListener(listener: TransferListener) = fallback.addTransferListener(listener)
        override fun close() {
            if (local == null) fallback.close()
            local = null
            uri = null
            block = ByteArray(0)
            index = 0
        }
    }
}
