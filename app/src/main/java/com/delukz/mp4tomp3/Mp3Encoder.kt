package com.delukz.mp4tomp3

import de.sciss.jump3r.mp3.BRHist
import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.Enc
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.GetAudio
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.LameGlobalFlags
import de.sciss.jump3r.mp3.Parse
import de.sciss.jump3r.mp3.Presets
import de.sciss.jump3r.mp3.Quantize
import de.sciss.jump3r.mp3.QuantizePVT
import de.sciss.jump3r.mp3.Reservoir
import de.sciss.jump3r.mp3.Takehiro
import de.sciss.jump3r.mp3.Util
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mp3.Version
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib

/**
 * Thin wrapper around jump3r (pure-Java port of LAME 3.98.4, LGPL-2.1 —
 * see LICENSE-jump3r.txt and NOTICE). Encodes interleaved 16-bit PCM to MP3.
 */
class Mp3Encoder(sampleRate: Int, channels: Int, bitrateKbps: Int) {

    private val lame = Lame()
    private val gfp: LameGlobalFlags
    private val channels = if (channels >= 2) 2 else 1
    val effectiveBitrate: Int

    init {
        require(sampleRate in SUPPORTED_RATES) { "Unsupported sample rate $sampleRate" }
        val gaud = GetAudio(); val ga = GainAnalysis(); val bs = BitStream()
        val p = Presets(); val qupvt = QuantizePVT(); val qu = Quantize()
        val vbr = VBRTag(); val ver = Version(); val id3 = ID3Tag()
        val rv = Reservoir(); val tak = Takehiro(); val parse = Parse()
        val hist = BRHist(); val mpg = MPGLib(); val intf = Interface(); val common = Common()
        lame.setModules(ga, bs, p, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        p.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, lame.enc.psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        gaud.setModules(parse, mpg)
        parse.setModules(ver, id3, p)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)

        effectiveBitrate = clampBitrate(bitrateKbps, sampleRate, this.channels)
        gfp = lame.lame_init()
        gfp.num_channels = this.channels
        gfp.in_samplerate = sampleRate
        gfp.brate = effectiveBitrate
        gfp.quality = 2 // QUALITY_HIGH
        id3.id3tag_init(gfp)
        gfp.write_id3tag_automatic = false
        gfp.findReplayGain = false
        val rc = lame.lame_init_params(gfp)
        require(rc >= 0) { "LAME rejected parameters (rc=$rc)" }
    }

    /** Encode interleaved 16-bit PCM; returns MP3 bytes (may be empty while buffering). */
    fun encode(pcm: ShortArray, frames: Int): ByteArray {
        if (frames <= 0) return ByteArray(0)
        val left = IntArray(frames)
        val right = IntArray(frames)
        if (channels == 2) {
            for (i in 0 until frames) {
                left[i] = pcm[i * 2].toInt() shl 16
                right[i] = pcm[i * 2 + 1].toInt() shl 16
            }
        } else {
            for (i in 0 until frames) {
                val v = pcm[i].toInt() shl 16
                left[i] = v; right[i] = v
            }
        }
        val out = ByteArray((frames * 5) / 4 + 7200)
        val n = lame.lame_encode_buffer_int(gfp, left, right, frames, out, 0, out.size)
        check(n >= 0) { "MP3 encode failed ($n)" }
        return out.copyOf(n)
    }

    fun finish(): ByteArray {
        val out = ByteArray(7200)
        val n = lame.lame_encode_flush(gfp, out, 0, out.size)
        lame.lame_close(gfp)
        return if (n > 0) out.copyOf(n) else ByteArray(0)
    }

    companion object {
        val SUPPORTED_RATES = intArrayOf(
            8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000
        )
        val BITRATES = intArrayOf(128, 192, 256, 320)

        fun isSupportedRate(rate: Int) = rate in SUPPORTED_RATES

        /** MPEG-2/2.5 (rate < 32000) caps at 160 kbps; mono caps at 160 too. */
        fun clampBitrate(bitrateKbps: Int, sampleRate: Int, channels: Int): Int {
            var b = bitrateKbps.coerceIn(32, 320)
            if (sampleRate < 32000) b = minOf(b, 160)
            if (channels < 2) b = minOf(b, 160)
            return b
        }
    }
}
