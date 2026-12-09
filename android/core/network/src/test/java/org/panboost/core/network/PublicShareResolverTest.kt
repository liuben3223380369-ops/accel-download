package org.panboost.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 公开分享直链解析纯函数单测（v0.3：GDrive/Dropbox/OneDrive/Box/Yandex）。
 */
class PublicShareResolverTest {

    // ---- Google Drive ----

    @Test
    fun gdrive_filePathId() {
        assertEquals(
            "1AbC-dEf_1234567890",
            PublicShareResolver.gdriveFileId("https://drive.google.com/file/d/1AbC-dEf_1234567890/view"),
        )
    }

    @Test
    fun gdrive_queryId() {
        assertEquals(
            "1AbC-dEf_1234567890",
            PublicShareResolver.gdriveFileId("https://drive.google.com/uc?id=1AbC-dEf_1234567890"),
        )
    }

    @Test
    fun gdrive_directUrlHasConfirmBypass() {
        val url = PublicShareResolver.gdriveDirectUrl("abc1234567")
        assertEquals(
            "https://drive.usercontent.google.com/download?id=abc1234567&export=download&confirm=t",
            url,
        )
    }

    // ---- Dropbox ----

    @Test
    fun dropbox_forcesDl1() {
        assertEquals(
            "https://www.dropbox.com/s/abc123/photo.jpg?dl=1",
            PublicShareResolver.dropboxDirectUrl("https://www.dropbox.com/s/abc123/photo.jpg?dl=0"),
        )
    }

    @Test
    fun dropbox_fileName() {
        assertEquals("photo.jpg", PublicShareResolver.dropboxFileName("https://www.dropbox.com/s/abc/photo.jpg?dl=1"))
        assertNull(PublicShareResolver.dropboxFileName("https://dropbox.com/"))
    }

    // ---- Box ----

    @Test
    fun box_sharedName() {
        assertEquals("9s1d8f2k", PublicShareResolver.boxSharedName("https://app.box.com/s/9s1d8f2k"))
        assertNull(PublicShareResolver.boxSharedName("https://app.box.com/folder/0"))
    }

    @Test
    fun box_directUrl() {
        assertEquals(
            "https://app.box.com/index.php?rm=box_download_shared_file&shared_name=abc123",
            PublicShareResolver.boxDirectUrl("abc123"),
        )
    }

    // ---- OneDrive ----

    @Test
    fun onedrive_sharesEncoding_base64UrlNoPad() {
        // "u!" + base64url(link) 去 padding——OneDrive shares API 规格
        val encoded = PublicShareResolver.base64UrlNoPad("https://1drv.ms/x/sample")
        assertEquals(false, encoded.contains('='))
        assertEquals(false, encoded.contains('+'))
        assertEquals(false, encoded.contains('/'))
    }

    // ---- Yandex ----

    @Test
    fun yandex_fileName() {
        assertEquals("backup.zip", PublicShareResolver.yandexFileName("https://disk.yandex.com/d/abc123/backup.zip"))
        assertNull(PublicShareResolver.yandexFileName("https://disk.yandex.com/d/"))
    }
}
