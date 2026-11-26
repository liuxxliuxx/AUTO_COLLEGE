package com.upcpocket.app.recording

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The live ADTS stream has self-contained frames, so even an interrupted capture can be recovered.
 */
internal object RecordedAudio {
    fun seal(raw: File, output: File) {
        if (output.isFile) return
        val extractor = MediaExtractor()
        val pending = File(output.parentFile, "saving.m4a")
        try {
            extractor.setDataSource(raw.absolutePath)
            val track =
                (0 until extractor.trackCount).first {
                    extractor
                        .getTrackFormat(it)
                        .getString(MediaFormat.KEY_MIME)
                        ?.startsWith("audio/") == true
                }
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val muxer =
                MediaMuxer(pending.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val target = muxer.addTrack(format)
                muxer.start()
                val buffer = ByteBuffer.allocateDirect(65536)
                val info = MediaCodec.BufferInfo()
                var frames = 0
                while (true) {
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    info.set(0, size, extractor.sampleTime, 0)
                    muxer.writeSampleData(target, buffer, info)
                    frames++
                    extractor.advance()
                }
                check(frames > 0)
                muxer.stop()
            } finally {
                muxer.release()
            }
            check(pending.renameTo(output))
        } finally {
            extractor.release()
            pending.delete()
        }
    }

    /**
     * Streams mono PCM to the recognizer in 24-second windows, bounded independently of class
     * length.
     */
    suspend fun windows(
        audio: File,
        accept: suspend (offsetMs: Long, samples: ShortArray) -> Unit,
    ) {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(audio.absolutePath)
            val track =
                (0 until ex.trackCount).first {
                    ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") ==
                        true
                }
            val format = ex.getTrackFormat(track)
            ex.selectTrack(track)
            val decoder =
                MediaCodec.createDecoderByType(
                    requireNotNull(format.getString(MediaFormat.KEY_MIME))
                )
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                val window = ShortArray(24 * 16000)
                var used = 0
                var consumed = 0L
                var ended = false
                var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var phase = 0
                val info = MediaCodec.BufferInfo()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (!ended) {
                        val slot = decoder.dequeueInputBuffer(10_000)
                        if (slot >= 0) {
                            val buffer = requireNotNull(decoder.getInputBuffer(slot))
                            val size = ex.readSampleData(buffer, 0)
                            ended = size < 0
                            decoder.queueInputBuffer(
                                slot,
                                0,
                                size.coerceAtLeast(0),
                                if (ended) 0 else ex.sampleTime,
                                if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                            )
                            if (!ended) ex.advance()
                        }
                    }
                    val out = decoder.dequeueOutputBuffer(info, 10_000)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val actual = decoder.outputFormat
                        rate = actual.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        check(
                            !actual.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                                actual.getInteger(MediaFormat.KEY_PCM_ENCODING) ==
                                    AudioFormat.ENCODING_PCM_16BIT
                        )
                    }
                    if (out < 0) continue
                    val bytes = requireNotNull(decoder.getOutputBuffer(out))
                    bytes.position(info.offset)
                    bytes.limit(info.offset + info.size)
                    val pcm = bytes.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    while (pcm.remaining() >= channels) {
                        val value = pcm.get()
                        pcm.position(pcm.position() + channels - 1)
                        phase += 16000
                        while (phase >= rate) {
                            phase -= rate
                            window[used++] = value
                            if (used == window.size) {
                                accept(consumed / 16, window.copyOf())
                                consumed += used
                                used = 0
                            }
                        }
                    }
                    decoder.releaseOutputBuffer(out, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                if (used > 0) accept(consumed / 16, window.copyOf(used))
            } finally {
                decoder.release()
            }
        } finally {
            ex.release()
        }
    }
}
