package com.delukz.tabplayer

import org.junit.Assert.assertEquals
import org.junit.Test

class FullBandTest {

    @Test
    fun fullBandPlaysEveryTrackWithItsOwnSound() {
        val song = DemoSong.create() // guitar (30 notes) + drums (112 notes)
        val engine = PlayerEngine()
        engine.fullBand = true
        engine.configure(song, 0, SoundFamily.GUITAR, 2)
        val lanes = engine.laneInfo()
        assertEquals(2, lanes.size)
        // Selected track keeps the sound the user picked.
        assertEquals(Triple(SoundFamily.GUITAR, 2, 30), lanes[0])
        // The drum track gets its own drum-kit sound, variant 0.
        assertEquals(Triple(SoundFamily.DRUMS, 0, 112), lanes[1])
    }

    @Test
    fun fullBandSelectedTrackKeepsChosenSound() {
        val song = DemoSong.create()
        val engine = PlayerEngine()
        engine.fullBand = true
        engine.configure(song, 1, SoundFamily.DRUMS, 3)
        val lanes = engine.laneInfo()
        // Selected drum track keeps the chosen kit; guitar falls back to its default.
        assertEquals(Triple(SoundFamily.GUITAR, 0, 30), lanes[0])
        assertEquals(Triple(SoundFamily.DRUMS, 3, 112), lanes[1])
    }

    @Test
    fun singleTrackModePlaysOnlyTheSelectedTrack() {
        val song = DemoSong.create()
        val engine = PlayerEngine()
        engine.fullBand = false
        engine.configure(song, 1, SoundFamily.DRUMS, 1)
        assertEquals(listOf(Triple(SoundFamily.DRUMS, 1, 112)), engine.laneInfo())
    }

    @Test
    fun fullBandWithOneTrackSongIsJustThatTrack() {
        val song = SongLoader.load(
            "fixture.gp5",
            javaClass.getResourceAsStream("/fixture.gp5")!!.readBytes(),
        )
        assertEquals(1, song.tracks.size)
        val engine = PlayerEngine()
        engine.fullBand = true
        engine.configure(song, 0, SoundFamily.KEYS, 4)
        assertEquals(listOf(Triple(SoundFamily.KEYS, 4, 6)), engine.laneInfo())
    }

    @Test
    fun setSoundRevoicesOnlyTheSelectedLane() {
        val song = DemoSong.create()
        val engine = PlayerEngine()
        engine.fullBand = true
        engine.configure(song, 0, SoundFamily.GUITAR, 0)
        engine.setSound(SoundFamily.BASS, 3)
        val lanes = engine.laneInfo()
        assertEquals(Triple(SoundFamily.BASS, 3, 30), lanes[0])
        assertEquals(Triple(SoundFamily.DRUMS, 0, 112), lanes[1])
    }

    @Test
    fun fullBandBassTrackGetsBassSound() {
        val song = GpParser.parse(javaClass.getResourceAsStream("/clef.gp5")!!.readBytes())
        assertEquals(2, song.tracks.size)
        assertEquals(TrackKind.BASS, song.tracks[1].kind)
        val engine = PlayerEngine()
        engine.fullBand = true
        engine.configure(song, 0, SoundFamily.GUITAR, 0)
        val lanes = engine.laneInfo()
        assertEquals(2, lanes.size)
        assertEquals(SoundFamily.GUITAR, lanes[0].first)
        assertEquals(SoundFamily.BASS, lanes[1].first)
        assertEquals(0, lanes[1].second)
    }
}
