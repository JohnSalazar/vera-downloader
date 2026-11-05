package com.vera.downloader.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRecordTest {
    private val original = DownloadRecord(
        id = 1, sourceUrl = "content://provider/original", platform = "LOCAL",
        title = "Original", author = null, thumb = null, kind = "IMAGE", quality = null,
        mime = "image/png", fileName = "original.png", localUri = "content://provider/original",
        status = Status.DONE, bytes = 1, total = 1, error = null, createdAt = 0
    )

    @Test fun importedReferencesRemainProtectedAfterRollback() {
        assertTrue(original.isImported)
        assertTrue(original.copy(status = Status.ERROR).isImported)
    }

    @Test fun existingDownloadsKeepTheirDeletionBehavior() {
        listOf("YOUTUBE", "TIKTOK", "INSTAGRAM", "FACEBOOK", "UNKNOWN").forEach {
            assertFalse(original.copy(platform = it).isImported)
        }
    }
}
