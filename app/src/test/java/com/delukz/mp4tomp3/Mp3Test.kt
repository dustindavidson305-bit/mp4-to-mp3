package com.delukz.mp4tomp3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class Mp3Test {

    private fun sinePcm(seconds: Double, rate: Int, channels: Int, freq: Double = 440.0): ShortArray {
        val frames = (seconds * rate).toInt()
        val out = ShortArray(frames * channels)
        for (f in 0 until frames) {
            val v = (sin(2 * PI * freq * f / rate) * 20000).toInt().toShort()
            for (c in 0 until channels) out[f * channels + c] = v
        }
        return out
    }

    @Test
    fun encodesRealMp3Frames() {
        val enc = Mp3Encoder(44100, 2, 192)
        val pcm = sinePcm(1.0, 44100, 2)
        var bytes = enc.encode(pcm, 44100)
        bytes += enc.finish()
        // ~192 kbps * 1 s / 8 = 24000 bytes, allow encoder delay/padding slack.
        assertTrue("size ${bytes.size}", bytes.size in 15000..32000)
        // Find an MPEG audio frame sync: 0xFF, top 3 bits of next byte set,
        // Layer III bits (01) and a sane bitrate index.
        var found = false
        for (i in 0 until bytes.size - 4) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0 && (b1 and 0x06) == 0x02) {
                val brIdx = (bytes[i + 2].toInt() shr 4) and 0x0F
                if (brIdx in 1..14) { found = true; break }
            }
        }
        assertTrue("no MP3 frame sync found", found)
    }

    @Test
    fun monoAndLowRateEncode() {
        val enc = Mp3Encoder(22050, 1, 320)
        assertEquals(160, enc.effectiveBitrate) // clamped for MPEG-2 + mono
        val pcm = sinePcm(0.5, 22050, 1)
        var bytes = enc.encode(pcm, pcm.size)
        bytes += enc.finish()
        assertTrue(bytes.isNotEmpty())
    }

    @Test
    fun bitrateClamping() {
        assertEquals(320, Mp3Encoder.clampBitrate(320, 44100, 2))
        assertEquals(128, Mp3Encoder.clampBitrate(128, 48000, 2))
        assertEquals(160, Mp3Encoder.clampBitrate(256, 22050, 2))
        assertEquals(160, Mp3Encoder.clampBitrate(256, 44100, 1))
        assertEquals(32, Mp3Encoder.clampBitrate(8, 44100, 2))
    }

    @Test
    fun filenameSanitizing() {
        assertEquals("My Video.mp3", Names.mp3Name("My Video!.MP4".replace("!", "")))
        assertEquals("clip.mp3", Names.mp3Name("clip.mkv"))
        assertEquals("b_c.mp3", Names.mp3Name("a/b:c.mp4"))
        assertEquals("a_b.mp3", Names.mp3Name("a:b.mp4"))
        assertEquals("audio.mp3", Names.mp3Name(".mp4"))
        assertEquals("noext.mp3", Names.mp3Name("noext"))
        assertEquals("song.mp3", Names.mp3Name("/storage/emulated/0/Download/song.webm"))
    }

    @Test
    fun resamplerChangesRate() {
        val rs = Resampler(96000, 44100, 2)
        val input = sinePcm(1.0, 96000, 2)
        var out = rs.process(input, 96000)
        out += rs.flush()
        val frames = out.size / 2
        assertTrue("frames $frames", frames in 43000..45200)
    }

    @Test
    fun humanFormatting() {
        assertEquals("1.0 MB", Names.humanSize(1024 * 1024))
        assertEquals("2:05", Names.humanDuration(125_000_000))
        assertEquals("1:00:00", Names.humanDuration(3_600_000_000))
    }
}
