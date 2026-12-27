package com.vsluh.app.tts

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Parses standard RIFF/WAVE PCM files produced by Android TextToSpeech.synthesizeToFile
 * and stitches multiple line clips together with exact digital silence pauses.
 */
object WavStitcher {

    data class WavChunk(
        val audioFormat: Int,
        val numChannels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val pcmData: ByteArray,
    )

    data class Segment(
        val file: File,
        val trailingSilenceMs: Int,
    )

    fun readWav(file: File): WavChunk? {
        if (!file.exists() || file.length() < 44L) return null
        val bytes = file.readBytes()
        if (bytes.size < 44) return null
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return null
        if (String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null

        var audioFormat = -1
        var numChannels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var pcmData: ByteArray? = null

        var offset = 12
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(offset + 4)
            val dataStart = offset + 8
            if (chunkSize < 0 || dataStart + chunkSize > bytes.size) {
                // Some engines write an oversized data chunk size; clamp safely for "data"
                if (chunkId == "data" && dataStart < bytes.size) {
                    pcmData = bytes.copyOfRange(dataStart, bytes.size)
                }
                break
            }
            when (chunkId) {
                "fmt " -> {
                    if (chunkSize >= 16) {
                        audioFormat = buf.getShort(dataStart).toInt() and 0xFFFF
                        numChannels = buf.getShort(dataStart + 2).toInt() and 0xFFFF
                        sampleRate = buf.getInt(dataStart + 4)
                        bitsPerSample = buf.getShort(dataStart + 14).toInt() and 0xFFFF
                    }
                }
                "data" -> {
                    pcmData = bytes.copyOfRange(dataStart, dataStart + chunkSize)
                }
            }
            // Chunks are word-aligned (padded to even byte boundary)
            offset = dataStart + chunkSize + (chunkSize and 1)
        }

        val data = pcmData ?: return null
        if (audioFormat != 1 || numChannels <= 0 || sampleRate <= 0 || (bitsPerSample != 8 && bitsPerSample != 16)) {
            return null
        }
        return WavChunk(audioFormat, numChannels, sampleRate, bitsPerSample, data)
    }

    fun stitchToStream(segments: List<Segment>, output: OutputStream): Boolean {
        val parsed = mutableListOf<Pair<WavChunk, Int>>()
        var refFormat: WavChunk? = null

        for (seg in segments) {
            val chunk = readWav(seg.file) ?: return false
            val ref = refFormat
            if (ref == null) {
                refFormat = chunk
            } else if (
                chunk.sampleRate != ref.sampleRate ||
                chunk.numChannels != ref.numChannels ||
                chunk.bitsPerSample != ref.bitsPerSample
            ) {
                return false
            }
            parsed.add(chunk to seg.trailingSilenceMs)
        }

        val fmt = refFormat ?: return false
        val bytesPerSample = fmt.bitsPerSample / 8
        val blockAlign = fmt.numChannels * bytesPerSample
        val byteRate = fmt.sampleRate * blockAlign

        val combined = ByteArrayOutputStream()
        for ((index, pair) in parsed.withIndex()) {
            val (chunk, silenceMs) = pair
            combined.write(chunk.pcmData)
            if (index < parsed.lastIndex && silenceMs > 0) {
                val silenceFrames = ((fmt.sampleRate.toLong() * silenceMs) / 1000L).toInt()
                val silenceBytes = silenceFrames * blockAlign
                if (silenceBytes > 0) {
                    val silenceBuf = ByteArray(silenceBytes)
                    if (fmt.bitsPerSample == 8) {
                        silenceBuf.fill(0x80.toByte())
                    }
                    combined.write(silenceBuf)
                }
            }
        }

        val pcmAll = combined.toByteArray()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcmAll.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // PCM format
        header.putShort(fmt.numChannels.toShort())
        header.putInt(fmt.sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(fmt.bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmAll.size)

        output.write(header.array())
        output.write(pcmAll)
        output.flush()
        return true
    }
}
