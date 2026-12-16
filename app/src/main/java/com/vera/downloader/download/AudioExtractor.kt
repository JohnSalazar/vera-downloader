package com.vera.downloader.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** Extrai a faixa de áudio de um MP4/M4A para um arquivo M4A, sem recodificar. */
object AudioExtractor {
    fun extract(
        video: File,
        output: File,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var started = false
        return try {
            extractor = MediaExtractor().apply { setDataSource(video.absolutePath) }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: return false
            val format = extractor.getTrackFormat(track)
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(format)
            muxer.start()
            started = true
            extractor.selectTrack(track)
            val hinted = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else null
            val buffer = ByteBuffer.allocateDirect(MediaGuards.safeDirectBufferSize(hinted))
            val info = MediaCodec.BufferInfo()
            val deadlineNs = System.nanoTime() + MediaGuards.MAX_MEDIA_PROCESS_MS * 1_000_000L
            var samples = 0
            while (true) {
                if (isCancelled() || System.nanoTime() > deadlineNs || samples >= MediaGuards.MAX_MEDIA_SAMPLES) {
                    output.delete()
                    return false
                }
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = sampleBufferFlags(extractor.sampleFlags)
                muxer.writeSampleData(outTrack, buffer, info)
                samples++
                if (!extractor.advance()) break
            }
            muxer.stop()
            output.length() > 0
        } catch (_: Throwable) {
            output.delete()
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
        }
    }
}
