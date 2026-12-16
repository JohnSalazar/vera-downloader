package com.vera.downloader.security

import com.vera.downloader.MainViewModel
import com.vera.downloader.core.HtmlUtil
import com.vera.downloader.core.Http
import com.vera.downloader.core.ParseException
import com.vera.downloader.core.UrlSafety
import com.vera.downloader.download.MediaGuards
import com.vera.downloader.parser.FacebookParser
import com.vera.downloader.parser.InstagramParser
import com.vera.downloader.parser.YouTubeParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SecurityGuardsTest {

    // --- Lead #1: Multi-URL intent auto-download guard ---

    @Test
    fun shouldAutoStartDownload_blocksExternalIntentWhenAutoDownloadIsDisabled() {
        assertFalse(
            MainViewModel.shouldAutoStartDownload(
                startDownload = false,
                allowAutoDownload = true,
                autoDownloadEnabled = false
            )
        )
        assertTrue(
            MainViewModel.shouldAutoStartDownload(
                startDownload = false,
                allowAutoDownload = true,
                autoDownloadEnabled = true
            )
        )
        assertTrue(
            MainViewModel.shouldAutoStartDownload(
                startDownload = true,
                allowAutoDownload = false,
                autoDownloadEnabled = false
            )
        )
    }

    // --- Lead #2 & #4: Outgoing ACTION_VIEW & extracted URL validation ---

    @Test
    fun sanitizeBrowserUrl_rejectsNonHttpSchemesAndMultiTokenPayloads() {
        assertEquals(
            "https://www.tiktok.com/@user/video/123",
            UrlSafety.sanitizeBrowserUrl("https://www.tiktok.com/@user/video/123")
        )
        assertEquals(
            "http://example.com/path",
            UrlSafety.sanitizeBrowserUrl("http://example.com/path")
        )
        assertNull(UrlSafety.sanitizeBrowserUrl("intent:#Intent;scheme=test;package=com.example;end"))
        assertNull(UrlSafety.sanitizeBrowserUrl("tel:123456 https://unsupported.invalid/v"))
        assertNull(UrlSafety.sanitizeBrowserUrl("file:///data/user/0/com.vera.downloader/databases/vera.db"))
        assertNull(UrlSafety.sanitizeBrowserUrl("content://com.android.contacts/data"))
        assertNull(UrlSafety.sanitizeBrowserUrl("javascript:alert(1)"))
        assertNull(UrlSafety.sanitizeBrowserUrl("https://127.0.0.1/admin"))
        assertNull(UrlSafety.sanitizeBrowserUrl("https://user:pass@example.com/"))
    }

    @Test
    fun sanitizeHttpsUrl_enforcesHttpsPublicHostAndDomainAllowlist() {
        assertEquals(
            "https://scontent.cdninstagram.com/v/video.mp4",
            UrlSafety.sanitizeHttpsUrl("https://scontent.cdninstagram.com/v/video.mp4")
        )
        assertNull(UrlSafety.sanitizeHttpsUrl("http://scontent.cdninstagram.com/v/video.mp4"))
        assertNull(UrlSafety.sanitizeHttpsUrl("file:///etc/hosts"))
        assertNull(UrlSafety.sanitizeHttpsUrl("content://media/external/images/1"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://localhost/secret"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://sub.localhost/secret"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://printer.local/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://127.0.0.1/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://10.0.0.1/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://172.16.0.1/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://192.168.1.10/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://169.254.169.254/latest/meta-data/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://100.64.0.1/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://0.0.0.0/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://[::1]/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://[fc00::1]/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://[fe80::1]/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://[::ffff:127.0.0.1]/"))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://2130706433/"))

        val fbDomains = setOf("facebook.com", "fb.watch", "fb.com")
        assertEquals(
            "https://m.facebook.com/watch/?v=123",
            UrlSafety.sanitizeHttpsUrl("https://m.facebook.com/watch/?v=123", fbDomains)
        )
        assertEquals(
            "https://fb.watch/abc/",
            UrlSafety.sanitizeHttpsUrl("https://fb.watch/abc/", fbDomains)
        )
        assertNull(UrlSafety.sanitizeHttpsUrl("https://evil.example/facebook.com", fbDomains))
        assertNull(UrlSafety.sanitizeHttpsUrl("https://fakefacebook.com/watch", fbDomains))
    }

    @Test
    fun isSafePublicAddress_blocksPrivateAndReservedRanges() {
        assertTrue(UrlSafety.isSafePublicAddress(InetAddress.getByName("8.8.8.8")))
        assertTrue(UrlSafety.isSafePublicAddress(InetAddress.getByName("2606:4700:4700::1111")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("10.1.2.3")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("172.31.0.1")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("192.168.0.1")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("169.254.169.254")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("100.100.100.100")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("::1")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("fd12:3456:789a::1")))
        assertFalse(UrlSafety.isSafePublicAddress(InetAddress.getByName("fe80::1")))
    }

    // --- Lead #5: Script-scoped JSON extraction immune to HTML-escaped caption injection ---

    @Test
    fun instagramParser_ignoresHtmlEscapedCaptionInjectionAndExtractsFromScriptOnly() {
        val html = """
            <html>
              <head><title>Post &amp; Caption</title></head>
              <body>
                <div class="Caption">
                  Check this &quot;video_url&quot;:&quot;https://evil.example/injected.mp4&quot;
                  and &#34;display_url&#34;:&#34;https://evil.example/injected.jpg&#34;
                  and &#x22;video_url&#x22;:&#x22;https://evil.example/hex.mp4&#x22;
                </div>
                <script>
                  window.__data = "{\"video_url\":\"https:\/\/scontent.cdninstagram.com\/v\/real.mp4?a=1\u0026b=2\",\"display_url\":\"https:\/\/scontent.cdninstagram.com\/v\/real.jpg\"}";
                </script>
                <script>
                  window.__bad = {"video_url":"http://insecure.example/a.mp4","display_url":"file:///etc/passwd"};
                </script>
              </body>
            </html>
        """.trimIndent()
        val parser = InstagramParser(Http())
        val videos = parser.embeddedUrlsFromScripts(html, "video_url")
        val images = parser.embeddedUrlsFromScripts(html, "display_url")
        assertEquals(listOf("https://scontent.cdninstagram.com/v/real.mp4?a=1&b=2"), videos)
        assertEquals(listOf("https://scontent.cdninstagram.com/v/real.jpg"), images)
        assertEquals("Post & Caption", HtmlUtil.titleText(html))
    }

    @Test
    fun facebookParser_ignoresHtmlEscapedCaptionInjectionAndExtractsFromScriptOnly() {
        val html = """
            <html>
              <body>
                <p>&quot;hd_src&quot;:&quot;https://evil.example/fake.mp4&quot;</p>
                <script>
                  var config = {"hd_src":"https:\/\/video.fbcdn.net\/v\/real_hd.mp4?x=1\u0026y=2","sd_src":"https://127.0.0.1/local.mp4"};
                </script>
              </body>
            </html>
        """.trimIndent()
        val parser = FacebookParser(Http())
        assertEquals("https://video.fbcdn.net/v/real_hd.mp4?x=1&y=2", parser.extractScriptUrl(html, "hd_src"))
        assertNull(parser.extractScriptUrl(html, "sd_src"))
    }

    @Test
    fun youtubeParser_extractVideoIdUsesParsedHttpUrl() {
        val parser = YouTubeParser(Http())
        assertEquals("dQw4w9WgXcQ", parser.extractVideoId("https://youtu.be/dQw4w9WgXcQ?si=123"))
        assertEquals("dQw4w9WgXcQ", parser.extractVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=10"))
        assertEquals("dQw4w9WgXcQ", parser.extractVideoId("https://m.youtube.com/shorts/dQw4w9WgXcQ"))
        assertNull(parser.extractVideoId("https://evil.example/?v=dQw4w9WgXcQ"))
        assertNull(parser.extractVideoId("https://www.youtube.com/watch?v=short"))
    }

    // --- Bounded HTTP text body reads ---

    @Test
    fun httpReadBoundedUtf8_enforcesMaximumByteLimit() {
        val small = "hello world".toResponseBody("text/plain".toMediaType())
        assertEquals("hello world", Http.readBoundedUtf8(small, 64))

        val oversized = ("A".repeat(200)).toResponseBody("text/plain".toMediaType())
        var failed = false
        try {
            Http.readBoundedUtf8(oversized, 100)
        } catch (_: ParseException) {
            failed = true
        }
        assertTrue("Expected ParseException when response exceeds cap", failed)
    }

    // --- Leads #6, #7, #8: MediaGuards bounds ---

    @Test
    fun mediaGuards_safeDirectBufferSizeClampsUntrustedHints() {
        assertEquals(MediaGuards.DEFAULT_DIRECT_BUFFER_BYTES, MediaGuards.safeDirectBufferSize(null))
        assertEquals(MediaGuards.DEFAULT_DIRECT_BUFFER_BYTES, MediaGuards.safeDirectBufferSize(0))
        assertEquals(MediaGuards.DEFAULT_DIRECT_BUFFER_BYTES, MediaGuards.safeDirectBufferSize(-42))
        assertEquals(MediaGuards.MIN_DIRECT_BUFFER_BYTES, MediaGuards.safeDirectBufferSize(128))
        assertEquals(512 * 1024, MediaGuards.safeDirectBufferSize(512 * 1024))
        assertEquals(MediaGuards.MAX_DIRECT_BUFFER_BYTES, MediaGuards.safeDirectBufferSize(Int.MAX_VALUE))
        assertEquals(MediaGuards.MAX_DIRECT_BUFFER_BYTES, MediaGuards.safeDirectBufferSize(500 * 1024 * 1024))
    }

    @Test
    fun mediaGuards_rejectsExtremeAspectRatioImages() {
        assertTrue(MediaGuards.isAcceptableImageDimensions(1080, 1920))
        assertTrue(MediaGuards.isAcceptableImageDimensions(2200, 1000))
        assertFalse(MediaGuards.isAcceptableImageDimensions(0, 100))
        assertFalse(MediaGuards.isAcceptableImageDimensions(-10, 100))
        assertFalse(MediaGuards.isAcceptableImageDimensions(2200, 1))
        assertFalse(MediaGuards.isAcceptableImageDimensions(1, 2200))
        assertFalse(MediaGuards.isAcceptableImageDimensions(2200, 100))
    }

    @Test
    fun mediaGuards_parseBoundedContentRangeTotalRejectsWildcardMalformedAndOversized() {
        assertEquals(10_485_760L, MediaGuards.parseBoundedContentRangeTotal("bytes 0-4194303/10485760"))
        assertNull(MediaGuards.parseBoundedContentRangeTotal("bytes 0-4194303/*"))
        assertNull(MediaGuards.parseBoundedContentRangeTotal("bytes 500-100/1000"))
        assertNull(MediaGuards.parseBoundedContentRangeTotal("bytes 0-1000/1000"))
        assertNull(MediaGuards.parseBoundedContentRangeTotal("bytes 0-4194303/999999999999"))
        assertNull(MediaGuards.parseBoundedContentRangeTotal("invalid"))
        assertNull(MediaGuards.parseBoundedContentRangeTotal(null))
    }

    @Test
    fun mediaGuards_sanitizeExtensionAllowlistsSafeMediaExtensionsOnly() {
        assertEquals("mp4", MediaGuards.sanitizeExtension("MP4"))
        assertEquals("m4a", MediaGuards.sanitizeExtension("m4a"))
        assertEquals("webp", MediaGuards.sanitizeExtension("webp"))
        assertEquals("mp4", MediaGuards.sanitizeExtension("../evil.sh"))
        assertEquals("mp4", MediaGuards.sanitizeExtension("apk"))
        assertEquals("mp4", MediaGuards.sanitizeExtension(""))
        assertEquals("mp4", MediaGuards.sanitizeExtension(null))
    }
}
