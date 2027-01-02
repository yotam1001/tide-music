package tide.cast

import okio.Buffer

/**
 * One message of the Cast protocol (CASTV2): who says what to whom, as JSON text. On the wire it is a small protocol
 * buffer behind its length in four bytes. The format follows the field numbers Chromium publishes in
 * `cast_channel.proto`; the code is Tide's own.
 */
internal data class CastMessage(val from: String, val to: String, val namespace: String, val text: String) {
    fun encode(): ByteArray {
        val body = Buffer()
        body.writeByte(VERSION shl 3); body.varint(0)
        body.string(SOURCE, from); body.string(DESTINATION, to); body.string(NAMESPACE, namespace)
        // 0 stands for text. Tide never sends the other kind, bytes.
        body.writeByte(PAYLOAD_TYPE shl 3); body.varint(0)
        body.string(TEXT, text)
        return body.readByteArray()
    }

    /** With its length in front, ready to be sent. */
    fun framed(): ByteArray = encode().let { Buffer().writeInt(it.size).write(it).readByteArray() }

    companion object {
        private const val VERSION = 1
        private const val SOURCE = 2
        private const val DESTINATION = 3
        private const val NAMESPACE = 4
        private const val PAYLOAD_TYPE = 5
        private const val TEXT = 6
        /** What a receiver may send at most. Anything longer is not this protocol. */
        const val LONGEST = 64 * 1024

        /** Null for something that isn't a whole message, or that carries bytes instead of text. */
        fun decode(bytes: ByteArray): CastMessage? = try {
            val body = Buffer().write(bytes)
            var from = ""; var to = ""; var namespace = ""; var text: String? = null
            while (!body.exhausted()) {
                val key = body.varint()
                val field = (key ushr 3).toInt()
                when ((key and 7).toInt()) {
                    0 -> body.varint()
                    1 -> body.skip(8)
                    2 -> {
                        val length = body.varint()
                        require(length in 0..body.size)
                        when (field) {
                            SOURCE -> from = body.readUtf8(length)
                            DESTINATION -> to = body.readUtf8(length)
                            NAMESPACE -> namespace = body.readUtf8(length)
                            TEXT -> text = body.readUtf8(length)
                            else -> body.skip(length)
                        }
                    }
                    5 -> body.skip(4)
                    else -> throw IllegalArgumentException()
                }
            }
            text?.let { CastMessage(from, to, namespace, it) }
        } catch (_: Exception) {
            null
        }

        private fun Buffer.string(field: Int, value: String) {
            val bytes = value.encodeToByteArray()
            writeByte(field shl 3 or 2)
            varint(bytes.size.toLong())
            write(bytes)
        }

        private fun Buffer.varint(value: Long) {
            var left = value
            while (left and 0x7f.inv() != 0L) { writeByte((left and 0x7f or 0x80).toInt()); left = left ushr 7 }
            writeByte(left.toInt())
        }

        private fun Buffer.varint(): Long {
            var value = 0L
            for (shift in 0..63 step 7) {
                val next = readByte().toLong()
                value = value or (next and 0x7f shl shift)
                if (next >= 0) return value
            }
            throw IllegalArgumentException()
        }
    }
}

/** Puts the pieces a connection delivers together into messages again. */
internal class CastFrames {
    private val waiting = Buffer()

    /** The messages that are complete with [bytes]. Throws when the other side doesn't speak the protocol. */
    fun add(bytes: ByteArray, count: Int = bytes.size): List<CastMessage> {
        waiting.write(bytes, 0, count)
        val whole = mutableListOf<CastMessage>()
        while (waiting.size >= 4) {
            val length = waiting.copy().readInt()
            if (length !in 0..CastMessage.LONGEST) throw CastTrouble("Not a Cast device")
            if (waiting.size < 4L + length) break
            waiting.skip(4)
            CastMessage.decode(waiting.readByteArray(length.toLong()))?.let(whole::add)
        }
        return whole
    }
}
