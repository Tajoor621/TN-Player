@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.tplayer.mediaplayer.playback

import android.os.Handler
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ExoPlaybackException

/** Changes renderer capabilities and selection on the owning player's thread; never creates a second player. */
class PlaybackRecovery(private val player: ExoPlayer, private val selector: RecoveryTrackSelector,
    private val renderers: TnRenderersFactory, private val diagnostics: PlaybackDiagnostics,
    private val softwareSupports: (Format) -> Boolean = SoftwareDecoders::supports,
    private val tunnelingRequested: () -> Boolean = { false },
    private val skipUnreadable: () -> Boolean = { false },
    private val notify: (String) -> Unit) : Player.Listener {
    private val policy = DecoderFallbackPolicy()
    private val handler = Handler(player.applicationLooper)
    private var activeId: String? = null
    private var recovering = false
    private var generation = 0
    private var tunnelRetried = false
    private val notices = linkedSetOf<String>()
    private fun notice(text: String) { diagnostics.message(text); if (notices.size < 16 && notices.add(text)) notify(text) }
    fun reset() {
        generation++; recovering = false; policy.reset(activeId); notices.clear()
        renderers.clearSoftwareOverrides(); renderers.clearTunnelingFailure(); tunnelRetried = false
        selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(PlaybackPowerPolicy.allowTunneling(tunnelingRequested(), false)))
        selector.refreshRendererChoices()
    }
    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
        if (item?.mediaId != activeId) { activeId = item?.mediaId; reset(); diagnostics.reset(item?.localConfiguration?.uri?.toString() ?: item?.mediaId) }
    }
    override fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_READY) recovering = false
        if (state == Player.STATE_ENDED && !diagnostics.audioAdvanced && player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
            diagnostics.audioFormat?.let { notice("${CodecLabels.name(it.sampleMimeType, it.codecs)} audio produced no playable output.") }
        }
    }
    override fun onTracksChanged(tracks: Tracks) {
        diagnostics.tracks(tracks)
        if (recovering) return
        for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO)) {
            if (selector.parameters.disabledTrackTypes.contains(type)) continue
            val groups = tracks.groups.filter { it.type == type }
            if (groups.isNotEmpty() && groups.none { it.isSelected || it.isSupported }) {
                val format = groups.first().getTrackFormat(0)
                notice(CodecLabels.unsupported(format.sampleMimeType, format.codecs))
            }
        }
    }
    override fun onPlayerError(error: PlaybackException) {
        recovering = false
        val failure = error as? ExoPlaybackException
        val format = failure?.rendererFormat
        val type = when {
            format?.sampleMimeType?.startsWith("audio/") == true -> C.TRACK_TYPE_AUDIO
            format?.sampleMimeType?.startsWith("video/") == true -> C.TRACK_TYPE_VIDEO
            else -> C.TRACK_TYPE_UNKNOWN
        }
        val decoderFailure = error.errorCode in setOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES)
        val id = player.currentMediaItem?.mediaId
        val index = renderers.platformRenderers[type]
        val isPlatform = failure?.type == ExoPlaybackException.TYPE_RENDERER && index != null && failure.rendererIndex == index && format != null && !renderers.usesSoftwareFor(format)
        // A failed tunnel first gets one normal hardware attempt for this file. Selection already
        // excludes unsupported tunnel pairs; runtime failures are device/codec specific.
        val tunnelFailure = decoderFailure || error.errorCode in setOf(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
        if (id != null && tunnelFailure && isPlatform && !tunnelRetried && selector.parameters.tunnelingEnabled &&
            (renderers.tunnelingActive || renderers.tunnelingFailed)) {
            tunnelRetried = true; recovering = true
            val position = player.currentPosition; val playing = player.playWhenReady; val version = generation
            notice("Tunneled playback unavailable for this file; retrying normal playback.")
            handler.post {
                if (generation != version || player.currentMediaItem?.mediaId != id) return@post
                selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(false))
                if (player.isCurrentMediaItemSeekable) player.seekTo(position)
                player.prepare(); player.playWhenReady = playing
            }
            return
        }
        val key = "$type:${format?.id}:${format?.sampleMimeType}:${format?.codecs}:${format?.sampleRate}:${format?.channelCount}:${format?.width}:${format?.height}"
        if (id != null && format != null && policy.claim(id, key, decoderFailure, isPlatform, softwareSupports(format), format.drmInitData != null)) {
            val formats = player.currentTracks.groups.filter { it.type == type && it.isSelected }
                .flatMap { group -> (0 until group.length).map(group::getTrackFormat) }.ifEmpty { listOf(format) }
            val position = player.currentPosition.coerceAtLeast(0); val itemIndex = player.currentMediaItemIndex
            val playing = player.playWhenReady; val seekable = player.isCurrentMediaItemSeekable; val version = generation
            recovering = true
            notice("Retrying ${CodecLabels.name(format.sampleMimeType, format.codecs)} with software decoding.")
            handler.post {
                if (version != generation || id != player.currentMediaItem?.mediaId) return@post
                // Disabling a renderer alone does not remap a TrackGroup in Media3.
                // Gate its failed group's capabilities, then invalidate selection so the
                // matching software renderer actually receives that group.
                renderers.forceSoftware(formats)
                selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(PlaybackPowerPolicy.allowTunneling(tunnelingRequested(), true)))
                selector.refreshRendererChoices()
                if (seekable) player.seekTo(itemIndex, position)
                player.prepare(); player.playWhenReady = playing
            }
            return
        } else if (format != null && decoderFailure) {
            notice("${CodecLabels.name(format.sampleMimeType, format.codecs)} ${if (type == C.TRACK_TYPE_VIDEO) "video" else "audio"} could not be decoded on this device.")
        } else {
            notice("Unable to play this media (${error.errorCodeName}). Check file access, network availability or DRM requirements.")
        }
        val local = player.currentMediaItem?.localConfiguration?.uri?.scheme in setOf("content", "file")
        val skippable = decoderFailure || error.errorCode in setOf(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
        // Do not loop forever through a broken list, interrupt paused playback, or skip network/DRM failures.
        if (skipUnreadable() && local && skippable && format?.drmInitData == null && player.playWhenReady &&
            player.repeatMode == Player.REPEAT_MODE_OFF && player.hasNextMediaItem()) {
            val version = generation; val index = player.currentMediaItemIndex
            handler.post {
                if (version != generation || player.currentMediaItemIndex != index || !player.playWhenReady ||
                    player.playerError == null || !player.hasNextMediaItem()) return@post
                notice("Skipping unreadable local file; continuing the queue.")
                player.seekToNextMediaItem(); player.prepare(); player.play()
            }
        }
    }
    fun release() { generation++; handler.removeCallbacksAndMessages(null); player.removeListener(this) }
}
