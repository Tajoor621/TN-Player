package com.tplayer.mediaplayer

import android.Manifest
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.tplayer.mediaplayer.data.LibraryDisplay
import com.tplayer.mediaplayer.data.MediaCatalog
import com.tplayer.mediaplayer.data.MediaViewMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioCatalogDeviceTest {
    @SdkSuppress(minSdkVersion = 29)
    @Test fun audioRecordingsAndVideoAppearTogetherWithoutDurationFilter() = runBlocking {
        val context = DevicePlayback.context
        val permissions = if (Build.VERSION.SDK_INT >= 33)
            listOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_VIDEO)
            else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        permissions.forEach { DevicePlayback.instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it) }
        val token = "TN-Audio-${System.currentTimeMillis()}"
        val inserted = mutableListOf<android.net.Uri>()
        fun insert(video: Boolean, title: String, asset: String): android.net.Uri {
            val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val uri = checkNotNull(context.contentResolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, title)
                put(MediaStore.MediaColumns.MIME_TYPE, if (video) "video/mp4" else "audio/wav")
                put(MediaStore.MediaColumns.RELATIVE_PATH, if (video) "Movies/$token/" else "Music/$token/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            inserted += uri
            context.contentResolver.openOutputStream(uri)!!.use { output -> DevicePlayback.instrumentation.context.assets.open(asset).use { it.copyTo(output) } }
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        }
        try {
            val first = insert(false, "$token-01.wav", "audio-fixture.wav")
            val second = insert(false, "$token-02.wav", "audio-fixture.wav")
            val third = insert(true, "$token-03.mp4", "video-fixture.mp4")
            val display = LibraryDisplay(mode = MediaViewMode.FILES)
            val catalogue = MediaCatalog(context)
            val audio = catalogue.page(false, display, null, token, true, emptyList())
            assertEquals(setOf(first.toString(), second.toString()), audio.entries.map { it.uri }.toSet())
            val all = catalogue.page(null, display, null, token, true, emptyList())
            assertEquals(setOf(first.toString(), second.toString(), third.toString()), all.entries.map { it.uri }.toSet())
            assertEquals(listOf("$token-01.wav", "$token-02.wav", "$token-03.mp4"), all.entries.map { it.title })
        } finally { inserted.forEach { context.contentResolver.delete(it, null, null) } }
    }
}
