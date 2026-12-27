package com.vsluh.app

import android.content.Context
import com.vsluh.app.tts.StitchResult
import com.vsluh.app.tts.TrackLineTiming
import org.json.JSONObject
import java.util.Locale

data class RustMasterSegment(
    val path: String,
    val trailingSilenceMs: Int,
    val lineIndex: Int,
    val stanzaIndex: Int,
    val gain: Float,
)

/**
 * Native Rust bridge (`libvsluh_core.so`):
 * - 900,000+ wordform Russian stress & ё dictionary (~2–3 µs lookup, zero GC pressure)
 * - Studio audio DSP masterer (silence trim, biquad warmth EQ, compressor, subtle room ambience)
 */
class RustCore(context: Context) {

    @Volatile
    private var nativePtr: Long = 0L

    var dictionaryEntryCount: Int = 0
        private set

    val isNativeActive: Boolean
        get() = nativeLoaded && nativePtr != 0L

    init {
        if (nativeLoaded) {
            val bytes = runCatching {
                context.assets.open("vsluh_stress.bin").use { it.readBytes() }
            }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                nativePtr = nativeCreate(bytes)
                dictionaryEntryCount = if (nativePtr != 0L) nativeDictEntryCount(nativePtr) else 0
            }
        }
    }

    /**
     * Looks up a single Russian word in the 900k binary dictionary.
     * Returns Pair(vowelIndex1Based, isYo) or null if not found.
     */
    fun lookupWord(word: String): Pair<Int, Boolean>? {
        val ptr = nativePtr
        if (!nativeLoaded || ptr == 0L || word.isBlank()) return null
        val packed = nativeLookupWord(ptr, word)
        if (packed < 0) return null
        val vowelIdx = packed and 0x3F
        val isYo = (packed and 0x80) != 0
        return if (vowelIdx > 0) vowelIdx to isYo else null
    }

    /**
     * Annotates Cyrillic words in [text] using the native Rust dictionary.
     * mode: 0 = YoOnly, 1 = UnicodeAcute, 2 = PlusBefore, 3 = PhoneticBoost
     */
    fun annotateText(text: String, mode: Int, applyYo: Boolean): String {
        val ptr = nativePtr
        if (!nativeLoaded || ptr == 0L || text.isEmpty()) return text
        return runCatching { nativeAnnotateText(ptr, text, mode, applyYo) }.getOrDefault(text)
    }

    /**
     * Stitches & masters WAV clips through the native Rust studio DSP pipeline.
     * preset: 0 = Off, 1 = Clear, 2 = WarmPoetic, 3 = TheatricalStage, 4 = LyricIntimate
     */
    fun masterTrack(
        segments: List<RustMasterSegment>,
        outputPath: String,
        preset: Int,
        reverbMix: Float,
        trimSilence: Boolean,
    ): StitchResult? {
        if (!nativeLoaded || segments.isEmpty()) return null
        val spec = buildString(segments.size * 64) {
            for (seg in segments) {
                append(seg.path).append('\t')
                append(seg.trailingSilenceMs).append('\t')
                append(seg.lineIndex).append('\t')
                append(seg.stanzaIndex).append('\t')
                append(String.format(Locale.US, "%.3f", seg.gain)).append('\n')
            }
        }
        val json = runCatching {
            nativeMasterTrack(spec, outputPath, preset, reverbMix, trimSilence)
        }.getOrNull().orEmpty()
        if (json.isBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            val durationMs = root.getInt("durationMs")
            val arr = root.getJSONArray("timings")
            val timings = List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                TrackLineTiming(
                    lineIndex = o.getInt("l"),
                    stanzaIndex = o.getInt("s"),
                    startMs = o.getInt("a"),
                    speechEndMs = o.getInt("p"),
                    endMs = o.getInt("e"),
                )
            }
            StitchResult(durationMs = durationMs, lineTimings = timings)
        }.getOrNull()
    }

    fun close() {
        val ptr = nativePtr
        nativePtr = 0L
        if (nativeLoaded && ptr != 0L) {
            nativeDestroy(ptr)
        }
    }

    private external fun nativeCreate(dictBytes: ByteArray): Long
    private external fun nativeDestroy(ptr: Long)
    private external fun nativeDictEntryCount(ptr: Long): Int
    private external fun nativeLookupWord(ptr: Long, word: String): Int
    private external fun nativeAnnotateText(ptr: Long, text: String, mode: Int, applyYo: Boolean): String
    private external fun nativeMasterTrack(
        segmentsSpec: String,
        outputPath: String,
        preset: Int,
        reverbMix: Float,
        trimSilence: Boolean,
    ): String

    companion object {
        const val MODE_YO_ONLY = 0
        const val MODE_UNICODE_ACUTE = 1
        const val MODE_PLUS_BEFORE = 2
        const val MODE_PHONETIC_BOOST = 3

        const val DSP_OFF = 0
        const val DSP_CLEAR = 1
        const val DSP_WARM_POETIC = 2
        const val DSP_THEATRICAL_STAGE = 3
        const val DSP_LYRIC_INTIMATE = 4

        val nativeLoaded: Boolean = try {
            System.loadLibrary("vsluh_core")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }
}
