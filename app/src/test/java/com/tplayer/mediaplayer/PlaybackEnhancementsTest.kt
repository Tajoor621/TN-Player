package com.tplayer.mediaplayer

import com.tplayer.mediaplayer.playback.EqualizerPresets
import org.junit.Assert.*
import org.junit.Test

class PlaybackEnhancementsTest {
    @Test fun presetsUseFrequencyAndRespectDeviceLimits() {
        assertEquals(0, EqualizerPresets.level(0, 80, -1000, 1000))
        assertEquals(200, EqualizerPresets.level(1, 80, -200, 200))
        assertEquals(0, EqualizerPresets.level(1, 8000, -1000, 1000))
        assertTrue(EqualizerPresets.level(2, 8000, -1000, 1000) > EqualizerPresets.level(2, 100, -1000, 1000))
        assertTrue(EqualizerPresets.level(3, 1200, -1000, 1000) > EqualizerPresets.level(3, 100, -1000, 1000))
    }
}
