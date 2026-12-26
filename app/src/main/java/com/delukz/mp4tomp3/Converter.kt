package com.delukz.mp4tomp3

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

data class VideoInfo(
    val name: String,
    val sizeBytes: Long,
    val durationUs: Long,
    val audioMime: String?,
    val sampleRate: Int,
    val channels: Int
)

data class ConvertResult(val uri: Uri, val name: String, val sizeBytes: Long)

class ConvertException(message: String) : Exception(message)
class ConvertCancelled : Exception("Cancelled")

object Converter {

    fun probe(context: Context, uri: Uri): VideoInfo {
        var name = "video"
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (ni >= 0) c.getString(ni)?.let { name = it }
                if (si >= 0) size = c.getLong(si)
            }
        }
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            var mime: String? = null; var rate = 0; var ch = 0; var dur = 0L
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    dur = maxOf(dur, f.getLong(MediaFormat.KEY_DURATION))
                }
                if (m.startsWith("audio/") && mime == null) {
                    mime = m
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
            return VideoInfo(name, size, dur, mime, rate, ch)
        } finally {
            ex.release()
        }
    }

    /**
     * Streams: MediaExtractor -> MediaCodec decode to PCM16 -> jump3r/LAME MP3
     * -> MediaStore Music/MP4toMP3. Never loads the whole file into RAM.
     */
    fun convert(
        context: Context,
        uri: Uri,
        info: VideoInfo,
        bitrateKbps: Int,
        cancelled: AtomicBoolean,
        onProgress: (Float) -> Unit
    ): ConvertResult {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var outUri: Uri? = null
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) { track = i; format = f; break }
            }
            if (track < 0 || format == null) {
                throw ConvertException("No audio track in this file — nothing to convert.")
            }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            extractor.selectTrack(track)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else info.durationUs

            // Ask decoder for 16-bit PCM.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
            codec = try {
                MediaCodec.createDecoderByType(mime).apply { configure(format, null, null, 0); start() }
            } catch (e: Exception) {
                throw ConvertException("Unsupported audio codec ($mime): ${e.message}")
            }

            val outName = Names.mp3Name(info.name)
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, outName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/MP4toMP3")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            outUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw ConvertException("Could not create output file in Music.")
            val out: OutputStream = resolver.openOutputStream(outUri)
                ?: throw ConvertException("Could not open output file.")

            var written = 0L
            out.use { stream ->
                written = decodeEncode(extractor, codec, bitrateKbps, durationUs, cancelled, onProgress) { bytes ->
                    stream.write(bytes)
                }
            }
            if (cancelled.get()) throw ConvertCancelled()

            val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            resolver.update(outUri, done, null, null)
            onProgress(1f)
            return ConvertResult(outUri, outName, written)
        } catch (e: Exception) {
            outUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            throw e
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun decodeEncode(
        extractor: MediaExtractor,
        codec: MediaCodec,
        bitrateKbps: Int,
        durationUs: Long,
        cancelled: AtomicBoolean,
        onProgress: (Float) -> Unit,
        sink: (ByteArray) -> Unit
    ): Long {
        var encoder: Mp3Encoder? = null
        var inRate = 0; var inChannels = 2; var pcmFloat = false
        var resampler: Resampler? = null
        var written = 0L
        var inputDone = false
        var outputDone = false
        val info = MediaCodec.BufferInfo()

        fun ensureEncoder(rate: Int, channels: Int) {
            if (encoder != null && rate == inRate && channels == inChannels) return
            // Format changed mid-stream: finish old encoder first.
            encoder?.let { val tail = it.finish(); if (tail.isNotEmpty()) { sink(tail); written += tail.size } }
            inRate = rate; inChannels = channels
            val outRate = if (Mp3Encoder.isSupportedRate(rate)) rate else 44100
            resampler = if (outRate != rate) Resampler(rate, outRate, minOf(channels, 2)) else null
            encoder = Mp3Encoder(outRate, minOf(channels, 2), bitrateKbps)
        }

        while (!outputDone) {
            if (cancelled.get()) throw ConvertCancelled()
            if (!inputDone) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val buf = codec.getInputBuffer(idx)!!
                    val n = extractor.readSampleData(buf, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
                        if (durationUs > 0) {
                            onProgress((extractor.sampleTime.toFloat() / durationUs).coerceIn(0f, 0.99f))
                        }
                        extractor.advance()
                    }
                }
            }
            var outIdx = codec.dequeueOutputBuffer(info, 10_000)
            while (outIdx >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                if (info.size > 0) {
                    val buf = codec.getOutputBuffer(outIdx)!!
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    val fmt = codec.outputFormat
                    val rate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                    val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                    pcmFloat = fmt.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) ==
                        android.media.AudioFormat.ENCODING_PCM_FLOAT
                    ensureEncoder(rate, ch)
                    val shorts = toStereoShorts(buf, ch, pcmFloat)
                    val frames = shorts.size / minOf(ch, 2)
                    val rs = resampler
                    val enc = encoder!!
                    if (rs != null) {
                        val r = rs.process(shorts, frames)
                        if (r.isNotEmpty()) {
                            val mp3 = enc.encode(r, r.size / minOf(ch, 2))
                            if (mp3.isNotEmpty()) { sink(mp3); written += mp3.size }
                        }
                    } else {
                        val mp3 = enc.encode(shorts, frames)
                        if (mp3.isNotEmpty()) { sink(mp3); written += mp3.size }
                    }
                }
                codec.releaseOutputBuffer(outIdx, false)
                if (outputDone) break
                outIdx = codec.dequeueOutputBuffer(info, 0)
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // handled on next output buffer via codec.outputFormat
            }
        }
        resampler?.let { rs ->
            val r = rs.flush()
            if (r.isNotEmpty()) {
                val mp3 = encoder!!.encode(r, r.size / minOf(inChannels, 2))
                if (mp3.isNotEmpty()) { sink(mp3); written += mp3.size }
            }
        }
        encoder?.let { val tail = it.finish(); if (tail.isNotEmpty()) { sink(tail); written += tail.size } }
            ?: throw ConvertException("No audio was decoded from this file.")
        if (written == 0L) throw ConvertException("No audio was decoded from this file.")
        return written
    }

    /** Convert decoded PCM (16-bit or float, any channel count) to mono/stereo shorts. */
    private fun toStereoShorts(buf: ByteBuffer, channels: Int, isFloat: Boolean): ShortArray {
        val le = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val bytesPerSample = if (isFloat) 4 else 2
        val totalSamples = le.remaining() / bytesPerSample
        val frames = if (channels > 0) totalSamples / channels else 0
        val outCh = minOf(maxOf(channels, 1), 2)
        val out = ShortArray(frames * outCh)
        for (f in 0 until frames) {
            var l = 0f; var r = 0f
            for (c in 0 until channels) {
                val v = if (isFloat) le.float else le.short / 32768f
                if (c == 0) l = v else if (c == 1) r = v else { l += v * 0.5f; r += v * 0.5f }
            }
            out[f * outCh] = (l.coerceIn(-1f, 1f) * 32767).toInt().toShort()
            if (outCh == 2) out[f * outCh + 1] = (r.coerceIn(-1f, 1f) * 32767).toInt().toShort()
        }
        return out
    }
}

/** Simple linear-interpolation resampler for rates LAME can't take (e.g. 96 kHz). */
class Resampler(private val inRate: Int, private val outRate: Int, private val channels: Int) {
    private var carry = ShortArray(0)
    private var pos = 0.0

    fun process(input: ShortArray, frames: Int): ShortArray {
        val all = carry + input.copyOf(frames * channels)
        val totalFrames = all.size / channels
        val step = inRate.toDouble() / outRate
        val out = ArrayList<Short>(1024)
        var p = pos
        while (p + 1 < totalFrames) {
            val i = p.toInt(); val frac = (p - i).toFloat()
            for (c in 0 until channels) {
                val a = all[i * channels + c].toFloat()
                val b = all[(i + 1) * channels + c].toFloat()
                out.add((a + (b - a) * frac).toInt().toShort())
            }
            p += step
        }
        val consumed = p.toInt().coerceAtMost(totalFrames)
        carry = all.copyOfRange(consumed * channels, totalFrames * channels)
        pos = p - consumed
        return ShortArray(out.size) { out[it] }
    }

    fun flush(): ShortArray {
        val r = carry; carry = ShortArray(0); pos = 0.0
        return r
    }
}

object Names {
    /** "My Video!.MP4" -> "My Video.mp3"; strips path separators and illegal chars. */
    fun mp3Name(sourceName: String): String {
        var base = sourceName.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        if (dot >= 0) base = base.substring(0, dot)
        base = base.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trim('.')
        if (base.isEmpty()) base = "audio"
        if (base.length > 100) base = base.substring(0, 100).trim()
        return "$base.mp3"
    }

    fun humanSize(bytes: Long): String = when {
        bytes < 0 -> "?"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024))
    }

    fun humanDuration(us: Long): String {
        if (us <= 0) return "?"
        val s = us / 1_000_000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }
}
