package com.tplayer.mediaplayer

import com.tplayer.mediaplayer.playback.PlaybackPolicy
import com.tplayer.mediaplayer.playback.QueueEntry
import org.junit.Assert.*
import org.junit.Test

class QueueWindowTest {
    private fun item(index: Int) = QueueEntry("content://media/video/$index", "Episode $index", "video/mp4")

    @Test fun tappingMiddleKeepsEarlierAndLaterItemsInListOrder() {
        val files = (1..10).map(::item)
        val queue = PlaybackPolicy.queueWindow(files, files[4])
        assertEquals(files, queue.items)
        assertEquals(4, queue.index)
        assertEquals(files[4], queue.items[queue.index])
    }
    @Test fun largeListRetainsSelectedFileAndForwardOrderWithinIpcLimits() {
        val files = (1..1800).map(::item)
        val queue = PlaybackPolicy.queueWindow(files, files[1200])
        assertEquals(files[1200], queue.items[queue.index])
        assertEquals(files[1201], queue.items[queue.index + 1])
        assertEquals(files[1199], queue.items[queue.index - 1])
        assertTrue(queue.items.size <= 1000)
        assertNull(PlaybackPolicy.queueError(queue.items.map { it.uri }, queue.items.map { it.title }, queue.items.map { it.mimeType }))
    }
    @Test fun longNamesRespectBinderLimitAndDeduplicate() {
        val files = (1..500).map { QueueEntry("content://media/video/$it", "x".repeat(1024), "video/mp4") }
        val queue = PlaybackPolicy.queueWindow(files + files, files[200])
        assertEquals(files[200], queue.items[queue.index])
        assertEquals(queue.items.size, queue.items.map { it.uri }.distinct().size)
        assertNull(PlaybackPolicy.queueError(queue.items.map { it.uri }, queue.items.map { it.title }, queue.items.map { it.mimeType }))
    }
    @Test fun singlePickedFileDoesNotAccidentallyQueueOtherFiles() {
        val selected = item(99)
        assertEquals(PlaybackPolicy.QueueWindow(listOf(selected), 0), PlaybackPolicy.queueWindow(listOf(item(1), item(2)), selected))
    }
    @Test fun uncommonLocalMediaExtensionsAreDiscoverableWithoutClaimingDecoderSupport() {
        listOf("Voice.opus", "Concert.mka", "Lossless.ape", "Recording.amr", "Disc.ac3", "Track.alac").forEach {
            assertEquals(PlaybackPolicy.MediaKind.AUDIO, PlaybackPolicy.mediaKind(it, "application/octet-stream"))
        }
        listOf("Film.mts", "Clip.vob", "Movie.rm", "Camera.mxf", "Clip.OGV").forEach {
            assertEquals(PlaybackPolicy.MediaKind.VIDEO, PlaybackPolicy.mediaKind(it, ""))
        }
        assertNull(PlaybackPolicy.mediaKind("notes.txt", "text/plain"))
    }
    @Test fun fileBrowserRecognizesPlayableMediaWithoutQueueingDocuments() {
        assertTrue(PlaybackPolicy.isPlayableFile("Episode.MKV", "application/octet-stream"))
        assertTrue(PlaybackPolicy.isPlayableFile("Track", "audio/opus"))
        assertFalse(PlaybackPolicy.isPlayableFile("Readme.pdf", "application/pdf"))
        assertFalse(PlaybackPolicy.isPlayableFile("Folder.mp4", "vnd.android.document/directory"))
    }
}
