package com.vera.downloader.download

import java.io.File
import java.io.IOException

/**
 * Limites defensivos compartilhados entre DownloadWorker e o pipeline nativo de mídia
 * (SlideshowBuilder, AudioExtractor, AudioTranscoder, Mp4Remuxer).
 */
object MediaGuards {
    const val MAX_DOWNLOAD_BYTES: Long = 512L * 1024 * 1024 // 512 MiB por arquivo de mídia
    const val MAX_SLIDESHOW_IMAGE_BYTES: Long = 25L * 1024 * 1024 // 25 MiB por imagem de slideshow
    const val MIN_FREE_CACHE_BYTES: Long = 32L * 1024 * 1024 // reserva mínima de 32 MiB no cacheDir
    const val MAX_RANGED_DURATION_MS: Long = 10L * 60 * 1000 // teto global de 10 min no download por faixa
    const val MAX_RANGED_CHUNKS: Int = 129 // 512 MiB / 4 MiB + 1

    const val MIN_DIRECT_BUFFER_BYTES: Int = 64 * 1024 // 64 KiB
    const val DEFAULT_DIRECT_BUFFER_BYTES: Int = 1 shl 20 // 1 MiB
    const val MAX_DIRECT_BUFFER_BYTES: Int = 4 * 1024 * 1024 // 4 MiB teto para KEY_MAX_INPUT_SIZE

    const val MAX_IMAGE_ASPECT_RATIO: Float = 10f
    const val MAX_MEDIA_PROCESS_MS: Long = 180_000L // 3 min por etapa nativa
    const val MAX_MEDIA_SAMPLES: Int = 500_000
    const val MAX_CODEC_STALL_ITERATIONS: Int = 10_000

    private val allowedExtensions = setOf("mp4", "m4a", "mp3", "jpg", "jpeg", "png", "webp")
    private val contentRangeRegex = Regex("""^bytes\s+(\d+)-(\d+)/(\d+)$""", RegexOption.IGNORE_CASE)

    fun safeDirectBufferSize(hinted: Int?): Int {
        if (hinted == null || hinted <= 0) return DEFAULT_DIRECT_BUFFER_BYTES
        return hinted.coerceIn(MIN_DIRECT_BUFFER_BYTES, MAX_DIRECT_BUFFER_BYTES)
    }

    fun isAcceptableImageDimensions(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val larger = maxOf(width, height).toFloat()
        val smaller = minOf(width, height).toFloat()
        return (larger / smaller) <= MAX_IMAGE_ASPECT_RATIO
    }

    /**
     * Valida cabeçalho RFC 9110 `Content-Range: bytes start-end/total`.
     * Retorna `total` somente quando o intervalo é coerente e `total <= maxBytes`.
     */
    fun parseBoundedContentRangeTotal(
        header: String?,
        maxBytes: Long = MAX_DOWNLOAD_BYTES
    ): Long? {
        val trimmed = header?.trim() ?: return null
        val match = contentRangeRegex.matchEntire(trimmed) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].toLongOrNull() ?: return null
        if (start < 0L || end < start || total <= end || total > maxBytes) return null
        return total
    }

    fun sanitizeExtension(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in allowedExtensions) candidate else "mp4"
    }

    fun ensureCacheSpace(dir: File?, requiredBytes: Long = 0L) {
        if (dir == null) return
        val usable = dir.usableSpace
        if (usable <= 0L) return // em alguns sistemas virtuais/testes sem quota reportada
        if (usable < MIN_FREE_CACHE_BYTES + requiredBytes.coerceAtLeast(0L)) {
            throw IOException("Espaço insuficiente em armazenamento temporário")
        }
    }
}
