package app.handy.core

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val SAMPLE_RATE = 16_000

/** 16 kHz mono 16-bit WAV, the only format the app stores. */
object Wav {
    fun write(file: File, samples: ShortArray) {
        val bytes = samples.size * 2
        val buffer = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes)
        buffer.asShortBuffer().put(samples)
        file.writeBytes(buffer.array())
    }

    fun read(input: InputStream): ShortArray = DataInputStream(input.buffered()).use { stream ->
        val header = ByteArray(12).also(stream::readFully)
        require(String(header, 0, 4) == "RIFF" && String(header, 8, 4) == "WAVE") { "Not a WAV file" }
        while (true) {
            val chunk = ByteBuffer.wrap(ByteArray(8).also(stream::readFully)).order(ByteOrder.LITTLE_ENDIAN)
            val id = String(chunk.array(), 0, 4)
            val body = ByteArray(chunk.getInt(4)).also(stream::readFully)
            val data = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            when (id) {
                "fmt " -> require(data.getShort(2).toInt() == 1 && data.getInt(4) == SAMPLE_RATE && data.getShort(14).toInt() == 16) {
                    "Expected 16 kHz mono 16-bit audio"
                }
                "data" -> return ShortArray(body.size / 2).also { data.asShortBuffer().get(it) }
            }
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }
}
