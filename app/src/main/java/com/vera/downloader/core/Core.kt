package com.vera.downloader.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

enum class Platform(val label: String) {
    TIKTOK("TikTok"),
    YOUTUBE("YouTube"),
    INSTAGRAM("Instagram"),
    FACEBOOK("Facebook"),
    UNKNOWN("Link")
}

enum class MediaKind { VIDEO, AUDIO, IMAGE }

data class MediaItem(
    val kind: MediaKind,
    val url: String,
    val quality: String? = null,
    val extension: String,
    val mime: String,
    val sizeBytes: Long? = null,
    val headers: Map<String, String> = emptyMap(),
    val watermarkFree: Boolean = false,
    val muxAudioUrl: String? = null,
    val muxAudioMime: String? = null,
    val slideshowImages: List<String> = emptyList(),
    val extractAudio: Boolean = false
)

data class ParseResult(
    val platform: Platform,
    val sourceUrl: String,
    val title: String,
    val author: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long? = null,
    val items: List<MediaItem>,
    val provider: String,
    val note: String? = null
)

class ParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

object LinkDetector {
    private val urlRegex = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    fun extract(text: String): String? {
        val match = urlRegex.find(text) ?: return null
        return match.value.trimEnd('.', ',', ')', ']', '}', '"')
    }

    fun extractAll(text: String): List<String> = urlRegex.findAll(text)
        .map { it.value.trimEnd('.', ',', ')', ']', '}', '"') }
        .distinct()
        .toList()

    fun platformOf(url: String): Platform {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return Platform.UNKNOWN
        return when {
            matchesHost(host, "tiktok.com") -> Platform.TIKTOK
            host == "youtu.be" || matchesHost(host, "youtube.com") -> Platform.YOUTUBE
            matchesHost(host, "instagram.com") -> Platform.INSTAGRAM
            host == "fb.watch" || matchesHost(host, "facebook.com") -> Platform.FACEBOOK
            else -> Platform.UNKNOWN
        }
    }

    private fun matchesHost(host: String, domain: String): Boolean =
        UrlSafety.matchesDomain(host, domain)
}

object UrlSafety {
    private val ipv4LiteralRegex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val pureIntOrHexHostRegex = Regex("""^(?:\d+|0x[0-9a-f]+)$""", RegexOption.IGNORE_CASE)
    private val ipv6CharsRegex = Regex("""^[0-9a-f:.]+$""", RegexOption.IGNORE_CASE)

    fun matchesDomain(host: String, domain: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        val d = domain.lowercase().trimEnd('.')
        return h == d || h.endsWith(".$d")
    }

    fun matchesAnyDomain(host: String, domains: Collection<String>): Boolean =
        domains.any { matchesDomain(host, it) }

    fun sameHostFamily(firstHost: String, secondHost: String): Boolean {
        val a = firstHost.lowercase().trimEnd('.')
        val b = secondHost.lowercase().trimEnd('.')
        if (a == b) return true
        val aParts = a.split('.')
        val bParts = b.split('.')
        if (aParts.size < 2 || bParts.size < 2) return false
        return aParts.takeLast(2) == bParts.takeLast(2)
    }

    fun isSafePublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        return when (address) {
            is Inet4Address -> isPublicIpv4(address.address)
            is Inet6Address -> isPublicIpv6(address.address)
            else -> false
        }
    }

    private fun isPublicIpv4(raw: ByteArray): Boolean {
        if (raw.size != 4) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val b2 = raw[2].toInt() and 0xFF
        return when {
            b0 == 0 -> false // 0.0.0.0/8
            b0 == 10 -> false // 10.0.0.0/8
            b0 == 100 && b1 in 64..127 -> false // 100.64.0.0/10 (CGNAT)
            b0 == 127 -> false // 127.0.0.0/8
            b0 == 169 && b1 == 254 -> false // 169.254.0.0/16
            b0 == 172 && b1 in 16..31 -> false // 172.16.0.0/12
            b0 == 192 && b1 == 168 -> false // 192.168.0.0/16
            b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2) -> false // 192.0.0.0/24, TEST-NET-1
            b0 == 198 && (b1 == 18 || b1 == 19) -> false // 198.18.0.0/15
            b0 == 198 && b1 == 51 && b2 == 100 -> false // TEST-NET-2
            b0 == 203 && b1 == 0 && b2 == 113 -> false // TEST-NET-3
            b0 >= 224 -> false // multicast & reserved
            else -> true
        }
    }

    private fun isPublicIpv6(raw: ByteArray): Boolean {
        if (raw.size != 16) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        // :: (unspecified) and ::1 (loopback)
        if (raw.take(15).all { it == 0.toByte() } && (raw[15] == 0.toByte() || raw[15] == 1.toByte())) {
            return false
        }
        // fc00::/7 Unique Local Address
        if ((b0 and 0xFE) == 0xFC) return false
        // fe80::/10 Link-Local
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        // ff00::/8 Multicast
        if (b0 == 0xFF) return false
        // ::ffff:0:0/96 IPv4-mapped IPv6
        val isIpv4Mapped = (0 until 10).all { raw[it] == 0.toByte() } &&
            (raw[10].toInt() and 0xFF) == 0xFF &&
            (raw[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
            return isPublicIpv4(raw.copyOfRange(12, 16))
        }
        return true
    }

    fun isLiteralNonPublicHost(rawHost: String): Boolean {
        val host = rawHost.trim().removePrefix("[").removeSuffix("]").lowercase().trimEnd('.')
        if (host.isBlank()) return true
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".home.arpa")
        ) {
            return true
        }
        if (pureIntOrHexHostRegex.matches(host)) return true
        if (ipv4LiteralRegex.matches(host)) {
            val parts = host.split('.')
            if (parts.any { it.length > 1 && it.startsWith('0') }) return true
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val n = parts[i].toIntOrNull() ?: return true
                if (n !in 0..255) return true
                bytes[i] = n.toByte()
            }
            return !isPublicIpv4(bytes)
        }
        if (host.contains(':')) {
            if (!ipv6CharsRegex.matches(host)) return true
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
            return !isSafePublicAddress(addr)
        }
        return false
    }

    fun sanitizeHttpsUrl(raw: String?, allowedDomains: Collection<String> = emptyList()): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.scheme.equals("https", ignoreCase = true)) return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (isLiteralNonPublicHost(parsed.host)) return null
        if (allowedDomains.isNotEmpty() && !matchesAnyDomain(parsed.host, allowedDomains)) return null
        return parsed.toString()
    }

    fun isSafeHttpsUrl(raw: String?, allowedDomains: Collection<String> = emptyList()): Boolean =
        sanitizeHttpsUrl(raw, allowedDomains) != null

    fun sanitizeBrowserUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.scheme.equals("https", ignoreCase = true) &&
            !parsed.scheme.equals("http", ignoreCase = true)
        ) {
            return null
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (isLiteralNonPublicHost(parsed.host)) return null
        return parsed.toString()
    }
}

object HtmlUtil {
    private val hexEntityRegex = Regex("&#x([0-9a-fA-F]{1,6});")
    private val decEntityRegex = Regex("&#(\\d{1,7});")
    private val htmlTagRegex = Regex("<[^>]*>")
    private val metaTagRegex = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val metaAttrRegex = Regex("""(property|name|content)\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val jsonUnicodeRegex = Regex("""\\+u([0-9a-fA-F]{4})""")
    private val jsonSlashRegex = Regex("""\\+/""")

    fun unescape(raw: String): String {
        var value = raw
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u003D", "=")
            .replace("\\u003f", "?")
            .replace("\\u003F", "?")
            .replace("\\u0025", "%")
        value = value
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#x27;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        value = value.replace(hexEntityRegex) {
            runCatching { String(Character.toChars(it.groupValues[1].toInt(16))) }
                .getOrDefault(it.value)
        }
        value = value.replace(decEntityRegex) {
            runCatching { String(Character.toChars(it.groupValues[1].toInt())) }
                .getOrDefault(it.value)
        }
        return value
    }

    /** Decodes JSON string escapes only — does NOT decode HTML entities such as &quot; or &#34;. */
    fun unescapeJsonValue(raw: String): String {
        var result = jsonUnicodeRegex.replace(raw) {
            runCatching { it.groupValues[1].toInt(16).toChar().toString() }
                .getOrDefault(it.value)
        }
        result = jsonSlashRegex.replace(result, "/")
        result = result.replace("\\\"", "\"")
        result = result.replace("\\\\", "\\")
        return result
    }

    /** Linear O(n) extraction of <script>...</script> body contents without regex backtracking. */
    fun scriptContents(html: String): List<String> {
        val lower = html.lowercase()
        val scripts = mutableListOf<String>()
        var cursor = 0
        while (cursor < lower.length) {
            val open = lower.indexOf("<script", cursor)
            if (open < 0) break
            val tagEnd = lower.indexOf('>', open + 7)
            if (tagEnd < 0) break
            val close = lower.indexOf("</script", tagEnd + 1)
            if (close < 0) break
            scripts += html.substring(tagEnd + 1, close)
            val closeEnd = lower.indexOf('>', close + 8)
            cursor = if (closeEnd >= 0) closeEnd + 1 else close + 8
        }
        return scripts
    }

    fun stripTags(value: String): String = value.replace(htmlTagRegex, "").trim()

    fun meta(html: String, key: String): String? {
        for (match in metaTagRegex.findAll(html)) {
            var matchedKey = false
            var content: String? = null
            for (attr in metaAttrRegex.findAll(match.value)) {
                val attrName = attr.groupValues[1].lowercase()
                val attrValue = attr.groupValues[2].ifEmpty { attr.groupValues[3] }
                if ((attrName == "property" || attrName == "name") && attrValue.equals(key, ignoreCase = true)) {
                    matchedKey = true
                } else if (attrName == "content") {
                    content = attrValue
                }
            }
            if (matchedKey && content != null) {
                return unescape(content)
            }
        }
        return null
    }

    fun titleText(html: String): String? {
        val lower = html.lowercase()
        val open = lower.indexOf("<title")
        if (open < 0) return null
        val tagEnd = lower.indexOf('>', open + 6)
        if (tagEnd < 0) return null
        val close = lower.indexOf("</title>", tagEnd + 1)
        if (close < 0) return null
        return unescape(html.substring(tagEnd + 1, close)).trim().takeIf { it.isNotBlank() }
    }

    fun firstMatch(html: String, pattern: String): String? =
        Regex(pattern, setOf(RegexOption.DOT_MATCHES_ALL)).find(html)?.groupValues?.getOrNull(1)
}

object PublicOnlyDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (UrlSafety.isLiteralNonPublicHost(hostname)) {
            throw IOException("Endereço de rede não permitido: $hostname")
        }
        val resolved = Dns.SYSTEM.lookup(hostname)
        if (resolved.isEmpty() || resolved.any { !UrlSafety.isSafePublicAddress(it) }) {
            throw IOException("Endereço de rede privado ou reservado bloqueado: $hostname")
        }
        return resolved
    }
}

private class SafeRedirectInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var current = chain.request()
        if (!UrlSafety.isSafeHttpsUrl(current.url.toString())) {
            throw IOException("URL bloqueada pela política HTTPS pública: ${current.url.host}")
        }
        var redirects = 0
        while (true) {
            val response = chain.proceed(current)
            if (response.code !in REDIRECT_CODES) return response
            val location = response.header("Location") ?: return response
            if (redirects >= MAX_REDIRECTS) {
                response.close()
                throw IOException("Limite de redirecionamentos excedido")
            }
            val nextUrl: HttpUrl = current.url.resolve(location)
                ?: run {
                    response.close()
                    throw IOException("Redirecionamento inválido")
                }
            if (!UrlSafety.isSafeHttpsUrl(nextUrl.toString())) {
                response.close()
                throw IOException("Redirecionamento bloqueado para destino não permitido: ${nextUrl.host}")
            }
            val crossHost = !UrlSafety.sameHostFamily(current.url.host, nextUrl.host)
            val nextBuilder = current.newBuilder().url(nextUrl)
            if (response.code == 303 || ((response.code == 301 || response.code == 302) && current.method == "POST")) {
                nextBuilder.method("GET", null)
                nextBuilder.removeHeader("Content-Length")
                nextBuilder.removeHeader("Content-Type")
                nextBuilder.removeHeader("Transfer-Encoding")
            }
            if (crossHost) {
                nextBuilder.removeHeader("Referer")
                nextBuilder.removeHeader("Authorization")
                nextBuilder.removeHeader("Cookie")
            }
            response.close()
            current = nextBuilder.build()
            redirects++
        }
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}

class Http(
    dns: Dns = PublicOnlyDns
) {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(dns)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(SafeRedirectInterceptor())
        .retryOnConnectionFailure(true)
        .build()

    val okHttp: OkHttpClient get() = client

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val safeUrl = UrlSafety.sanitizeHttpsUrl(url)
            ?: throw ParseException("URL não permitida")
        return request(
            Request.Builder()
                .url(safeUrl)
                .get()
                .apply { headers.forEach { (key, value) -> header(key, value) } }
                .build()
        )
    }

    suspend fun getResolved(
        url: String,
        headers: Map<String, String> = emptyMap(),
        allowedHostDomains: Set<String> = emptySet()
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val safeUrl = UrlSafety.sanitizeHttpsUrl(url, allowedHostDomains)
            ?: throw ParseException("URL fora dos domínios permitidos")
        val request = Request.Builder()
            .url(safeUrl)
            .get()
            .apply { headers.forEach { (key, value) -> header(key, value) } }
            .build()
        client.newCall(request).execute().use { response ->
            val finalUrl = response.request.url
            if (allowedHostDomains.isNotEmpty() && !UrlSafety.matchesAnyDomain(finalUrl.host, allowedHostDomains)) {
                throw ParseException("Redirecionamento fora do domínio permitido (${finalUrl.host})")
            }
            if (!response.isSuccessful) {
                throw ParseException("HTTP ${response.code} (${finalUrl.host})")
            }
            val body = readBoundedUtf8(response.body, MAX_TEXT_RESPONSE_BYTES)
            finalUrl.toString() to body
        }
    }

    suspend fun postJson(url: String, json: String, headers: Map<String, String> = emptyMap()): String {
        val safeUrl = UrlSafety.sanitizeHttpsUrl(url)
            ?: throw ParseException("URL não permitida")
        return request(
            Request.Builder()
                .url(safeUrl)
                .post(json.toRequestBody(jsonMedia))
                .apply { headers.forEach { (key, value) -> header(key, value) } }
                .build()
        )
    }

    private suspend fun request(request: Request): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ParseException("HTTP ${response.code} (${request.url.host})")
            }
            readBoundedUtf8(response.body, MAX_TEXT_RESPONSE_BYTES)
        }
    }

    companion object {
        const val UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        const val MAX_TEXT_RESPONSE_BYTES = 4 * 1024 * 1024 // 4 MB cap for HTML/JSON API responses
        private val jsonMedia = "application/json; charset=utf-8".toMediaType()

        internal fun readBoundedUtf8(body: ResponseBody?, maxBytes: Int): String {
            if (body == null) return ""
            val declared = body.contentLength()
            if (declared > maxBytes) {
                throw ParseException("Resposta remota excedeu o limite permitido")
            }
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        throw ParseException("Resposta remota excedeu o limite permitido")
                    }
                    out.write(buffer, 0, read)
                }
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }
    }
}
