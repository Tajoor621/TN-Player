package com.tplayer.mediaplayer.playback

/** Portable EQ curves, evaluated at the actual Android effect's band frequencies. */
object EqualizerPresets {
    fun level(preset: Int, hz: Int, minimum: Int, maximum: Int): Int {
        val gain = when (preset) {
            1 -> when { hz < 180 -> 450; hz < 500 -> 200; else -> 0 }
            2 -> when { hz >= 6000 -> 450; hz >= 2000 -> 200; else -> 0 }
            3 -> when { hz < 180 -> -250; hz in 500..4000 -> 300; hz > 8000 -> -100; else -> 0 }
            4 -> when { hz < 180 -> 300; hz in 500..4000 -> 200; hz > 6000 -> 150; else -> 0 }
            else -> 0
        }
        return gain.coerceIn(minimum, maximum)
    }
}
