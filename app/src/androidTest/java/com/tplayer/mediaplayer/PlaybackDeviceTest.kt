@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.tplayer.mediaplayer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import com.tplayer.mediaplayer.playback.*
import com.tplayer.mediaplayer.security.AndroidSecretCodec
import com.tplayer.mediaplayer.ui.PlayerActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

internal object DevicePlayback {
    val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val context get() = ApplicationProvider.getApplicationContext<Context>()
    fun <T> main(action: () -> T): T {
        var value: Any? = null; var failure: Throwable? = null
        instrumentation.runOnMainSync { try { value = action() } catch (e: Throwable) { failure = e } }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST") return value as T
    }
    fun await(message: String, seconds: Long = 45, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < end) { if (condition()) return; Thread.sleep(100) }
        fail(message)
    }
    fun fixture(name: String): android.net.Uri {
        val file = File(context.cacheDir, "exports/$name"); file.parentFile!!.mkdirs()
        instrumentation.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    }
    fun controller(): MediaController {
        val future = main { MediaController.Builder(context, SessionToken(context, ComponentName(context, MediaPlaybackService::class.java))).buildAsync() }
        return future.get(45, TimeUnit.SECONDS)
    }
    fun stop(controller: MediaController) = main { controller.stop(); controller.clearMediaItems(); controller.release() }
    fun launch(uri: android.net.Uri, mime: String, title: String = "Playback fixture"): ActivityScenario<PlayerActivity> = ActivityScenario.launch(
        Intent(context, PlayerActivity::class.java).setData(uri).putExtra("title", title).putExtra("mime", mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    fun descendants(view: View): Sequence<View> = sequence { yield(view); if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i))) }
}

@RunWith(AndroidJUnit4::class)
class PlaybackDeviceTest {
    @Test fun audioContinuesAfterActivityClosesAndPauseClearsScreenAwake() {
        val scenario = DevicePlayback.launch(DevicePlayback.fixture("audio-fixture.wav"), "audio/wav")
        val controller = DevicePlayback.controller()
        try {
            DevicePlayback.await("Audio never started") { DevicePlayback.main { controller.isPlaying && controller.currentPosition > 250 } }
            var awake = false
            scenario.onActivity { awake = it.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0 }
            assertTrue("Playing audio did not enable screen awake", awake)
            DevicePlayback.main { controller.pause() }
            DevicePlayback.await("Pause did not clear screen awake") {
                scenario.onActivity { awake = it.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0 }
                !awake
            }
            DevicePlayback.main { controller.play() }
            scenario.close()
            val before = DevicePlayback.main { controller.currentPosition }
            DevicePlayback.await("Audio stopped when the Activity closed") { DevicePlayback.main { controller.isPlaying && controller.currentPosition > before + 300 } }
        } finally { DevicePlayback.stop(controller); scenario.close() }
    }
    @androidx.test.filters.SdkSuppress(minSdkVersion = 26)
    @Test fun videoEntersPipAndPlaybackSurvivesTheTransition() {
        assumeTrue(DevicePlayback.context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
        val scenario = DevicePlayback.launch(DevicePlayback.fixture("video-fixture.mp4"), "video/mp4")
        val controller = DevicePlayback.controller()
        try {
            DevicePlayback.main { controller.repeatMode = Player.REPEAT_MODE_ONE; if (controller.playbackState == Player.STATE_ENDED) { controller.seekToDefaultPosition(); controller.play() } }
            DevicePlayback.await("Video never started", 90) { DevicePlayback.main { controller.isPlaying && controller.videoSize.width > 0 } }
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                DevicePlayback.descendants(root).filterIsInstance<TextView>().first { it.text.toString() == "PiP" }.performClick()
            }
            var pip = false
            DevicePlayback.await("PiP transition failed") { scenario.onActivity { pip = it.isInPictureInPictureMode }; pip }
            assertTrue(DevicePlayback.main { controller.isPlaying })
        } finally { DevicePlayback.stop(controller); scenario.close() }
    }
    @Test fun sharedMediaCreatesAQueueAndHomeScreenActionPausesPlayback() {
        val audio = DevicePlayback.fixture("audio-fixture.wav")
        val video = DevicePlayback.fixture("video-fixture.mp4")
        val intent = Intent(DevicePlayback.context, PlayerActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE)
            .setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(audio, video))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val scenario = ActivityScenario.launch<PlayerActivity>(intent)
        val controller = DevicePlayback.controller()
        try {
            DevicePlayback.await("Shared media queue was not prepared") { DevicePlayback.main { controller.mediaItemCount == 2 && controller.isPlaying } }
            assertEquals(audio.toString(), DevicePlayback.main { controller.getMediaItemAt(0).mediaId })
            assertEquals(video.toString(), DevicePlayback.main { controller.getMediaItemAt(1).mediaId })
            DevicePlayback.context.sendBroadcast(Intent(DevicePlayback.context, com.tplayer.mediaplayer.widget.PlaybackActionReceiver::class.java).setAction("com.tplayer.TOGGLE_PLAYBACK"))
            DevicePlayback.await("Home-screen playback action did not pause") { DevicePlayback.main { !controller.isPlaying } }
        } finally { DevicePlayback.stop(controller); scenario.close() }
    }
    @Test fun indexedQueueStartsAtSelectedFileAndContinuesInBackground() {
        val settings = com.tplayer.mediaplayer.data.Settings(DevicePlayback.context)
        val oldBackground = settings.backgroundPlayback
        val oldPip = settings.autoPip
        settings.backgroundPlayback = true; settings.autoPip = false
        val audio = DevicePlayback.fixture("audio-fixture.wav")
        val video = DevicePlayback.fixture("video-fixture.mp4")
        val intent = Intent(DevicePlayback.context, PlayerActivity::class.java)
            .putStringArrayListExtra("queue", arrayListOf(audio.toString(), video.toString(), audio.toString()))
            .putStringArrayListExtra("titles", arrayListOf("First", "Selected", "Last"))
            .putStringArrayListExtra("mimes", arrayListOf("audio/wav", "video/mp4", "audio/wav"))
            .putExtra("queueIndex", 1).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val scenario = ActivityScenario.launch<PlayerActivity>(intent)
        val controller = DevicePlayback.controller()
        try {
            DevicePlayback.await("Selected file was not opened") {
                DevicePlayback.main { controller.mediaItemCount == 3 && controller.currentMediaItemIndex == 1 && controller.isPlaying }
            }
            DevicePlayback.main { controller.pause(); controller.repeatMode = Player.REPEAT_MODE_OFF; controller.shuffleModeEnabled = false }
            DevicePlayback.await("Foreground previous control never enabled") {
                var enabled = false
                scenario.onActivity { enabled = it.findViewById<View>(android.R.id.content).findViewWithTag<View>("queue-prev").isEnabled }
                enabled
            }
            scenario.onActivity { activity ->
                DevicePlayback.descendants(activity.findViewById<View>(android.R.id.content)).filterIsInstance<androidx.media3.ui.PlayerView>().first().showController()
                val previous = activity.findViewById<View>(android.R.id.content).findViewWithTag<View>("queue-prev")
                assertTrue("Previous file control disabled", previous.isEnabled)
                assertTrue(previous.performClick())
            }
            DevicePlayback.await("Previous did not select the previous file") { DevicePlayback.main { controller.currentMediaItemIndex == 0 } }
            DevicePlayback.await("Foreground next control never enabled") {
                var enabled = false
                scenario.onActivity { enabled = it.findViewById<View>(android.R.id.content).findViewWithTag<View>("queue-next").isEnabled }
                enabled
            }
            scenario.onActivity { activity ->
                val next = activity.findViewById<View>(android.R.id.content).findViewWithTag<View>("queue-next")
                assertTrue("Next file control disabled", next.isEnabled)
                assertTrue(next.performClick())
            }
            DevicePlayback.await("Next did not select the next file") { DevicePlayback.main { controller.currentMediaItemIndex == 1 } }
            scenario.close()
            DevicePlayback.context.sendBroadcast(Intent(DevicePlayback.context, com.tplayer.mediaplayer.widget.PlaybackActionReceiver::class.java).setAction("com.tplayer.NEXT"))
            DevicePlayback.await("Background next did not select the final file") { DevicePlayback.main { controller.currentMediaItemIndex == 2 } }
            DevicePlayback.context.sendBroadcast(Intent(DevicePlayback.context, com.tplayer.mediaplayer.widget.PlaybackActionReceiver::class.java).setAction("com.tplayer.PREVIOUS"))
            DevicePlayback.await("Background previous did not select the selected file") { DevicePlayback.main { controller.currentMediaItemIndex == 1 } }
            DevicePlayback.await("Selected item cannot seek") { DevicePlayback.main { controller.duration > 500 && controller.isCurrentMediaItemSeekable } }
            DevicePlayback.main { controller.seekTo((controller.duration - 250).coerceAtLeast(0)); controller.play() }
            DevicePlayback.await("Playback did not automatically continue to the next item") { DevicePlayback.main { controller.currentMediaItemIndex == 2 } }
        } finally {
            DevicePlayback.stop(controller); scenario.close(); settings.backgroundPlayback = oldBackground; settings.autoPip = oldPip
        }
    }
    @Test fun archiveRoundTripPreservesUnknownExtensionsAndRejectsTraversal() = runBlocking {
        val root = File(DevicePlayback.context.cacheDir, "archive-fixture-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        val source = File(root, "Source").apply { mkdir() }
        val payload = ByteArray(10000) { (it % 251).toByte() }
        File(source, "sample.custom-extension").writeBytes(payload)
        val parent = androidx.documentfile.provider.DocumentFile.fromFile(root)
        try {
            com.tplayer.mediaplayer.data.ArchiveOperations.run(DevicePlayback.context,
                androidx.documentfile.provider.DocumentFile.fromFile(source), parent, false) {}
            val zip = File(root, "Source.zip"); assertTrue(zip.isFile)
            com.tplayer.mediaplayer.data.ArchiveOperations.run(DevicePlayback.context,
                androidx.documentfile.provider.DocumentFile.fromFile(zip), parent, true) {}
            assertArrayEquals(payload, File(root, "Source-extracted/Source/sample.custom-extension").readBytes())
            val outside = File(root, "outside.txt").apply { writeText("keep") }
            val bad = File(root, "malicious.zip")
            java.util.zip.ZipOutputStream(bad.outputStream()).use { output -> output.putNextEntry(java.util.zip.ZipEntry("../outside.txt")); output.write("changed".toByteArray()); output.closeEntry() }
            try {
                com.tplayer.mediaplayer.data.ArchiveOperations.run(DevicePlayback.context,
                    androidx.documentfile.provider.DocumentFile.fromFile(bad), parent, true) {}
                fail("Traversal archive accepted")
            } catch (_: Exception) { }
            assertEquals("keep", outside.readText())
            assertFalse(File(root, "malicious-extracted").exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun realAndroidKeystoreRoundTripsAndRejectsWrongPurpose() {
        val codec = AndroidSecretCodec(DevicePlayback.context)
        val encrypted = codec.encrypt("https://example.com/live?token=device-secret", "device-test")
        assertFalse(encrypted.contains("device-secret"))
        assertEquals("https://example.com/live?token=device-secret", AndroidSecretCodec(DevicePlayback.context).decrypt(encrypted, "device-test"))
        try { codec.decrypt(encrypted, "wrong-purpose"); fail("Wrong-purpose decryption succeeded") } catch (_: javax.crypto.AEADBadTagException) { }
    }
    @Test fun localFileMoveVerifiesItsBytesBeforeRemovingSource() = runBlocking {
        val root = File(DevicePlayback.context.cacheDir, "transfer-fixture").apply { mkdirs() }
        val source = File(root, "source.bin").apply { writeBytes(ByteArray(180000) { (it % 251).toByte() }) }
        val expected = source.readBytes(); val target = File(root, "target").apply { mkdir() }
        try {
            val result = com.tplayer.mediaplayer.data.DocumentOperations.copy(DevicePlayback.context,
                androidx.documentfile.provider.DocumentFile.fromFile(source), androidx.documentfile.provider.DocumentFile.fromFile(target), true)
            assertTrue(result.sourceRemoved); assertFalse(source.exists()); assertArrayEquals(expected, File(target, "source.bin").readBytes())
        } finally { root.deleteRecursively() }
    }
}

@RunWith(AndroidJUnit4::class)
class PrepareRecoveryTest {
    @Test fun persistAQueueForTheExternalProcessDeathCheck() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("prepare") == "true")
        val uri = DevicePlayback.fixture("audio-fixture.wav")
        val scenario = DevicePlayback.launch(uri, "audio/wav", "Recovery audio")
        val controller = DevicePlayback.controller()
        try {
            DevicePlayback.await("Recovery fixture did not start") { DevicePlayback.main { controller.isPlaying && controller.isCurrentMediaItemSeekable } }
            DevicePlayback.main { controller.seekTo(12000) }
            DevicePlayback.await("Recovery position was not checkpointed") { runBlocking { PlaybackPersistence.get(DevicePlayback.context).read()?.position ?: 0 } >= 12000 }
            runBlocking { PlaybackPersistence.get(DevicePlayback.context).flush() }
            com.tplayer.mediaplayer.subtitle.CaptionRepository.get(DevicePlayback.context).save(com.tplayer.mediaplayer.subtitle.ExternalCaptions(
                uri.toString(), "Recovery subtitles", com.tplayer.mediaplayer.subtitle.SubtitleDocument(listOf(com.tplayer.mediaplayer.subtitle.SubtitleCue(10000, 80000, "Saved caption"))), 250, 1250))
        } finally { scenario.close(); DevicePlayback.main { controller.release() } }
    }
}
@RunWith(AndroidJUnit4::class)
class ColdRestoreTest {
    @Test fun aNewProcessRestoresTheEncryptedQueueAndPosition() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coldRestore") == "true")
        val saved = checkNotNull(runBlocking { PlaybackPersistence.get(DevicePlayback.context).read() }) { "No checkpoint survived process death" }
        assertTrue("Checkpoint position was lost", saved.position >= 12000)
        val scenario = ActivityScenario.launch<PlayerActivity>(Intent(DevicePlayback.context, PlayerActivity::class.java).putExtra("resume", true))
        val controller = DevicePlayback.controller()
        try {
            DevicePlayback.await("Cold playback did not resume") { DevicePlayback.main { controller.isPlaying && controller.mediaMetadata.title?.toString() == "Recovery audio" && controller.currentPosition >= 12000 } }
            DevicePlayback.await("Captions did not survive force-stop") {
                var text = ""; scenario.onActivity { activity -> val caption = activity.findViewById<View>(android.R.id.content).findViewWithTag<TextView>("external-subtitles"); if (caption.isShown) text = caption.text.toString() }; text == "Saved caption"
            }
            val captions = com.tplayer.mediaplayer.subtitle.CaptionRepository.get(DevicePlayback.context).read(saved.items[saved.index].uri)!!
            assertEquals(250L, captions.delayMs); assertEquals(1250, captions.ratePermille)
        } finally { DevicePlayback.stop(controller); scenario.close(); com.tplayer.mediaplayer.subtitle.CaptionRepository.get(DevicePlayback.context).remove(saved.items[saved.index].uri) }
    }
}
