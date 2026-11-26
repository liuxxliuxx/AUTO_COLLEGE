package com.upcpocket.app.recording

internal object WhisperNative {
    init {
        System.loadLibrary("classroom_transcription")
    }

    external fun open(model: String): Long

    external fun decode(handle: Long, samples: ShortArray): ByteArray?

    external fun close(handle: Long)
}
