package com.skygoto

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** One uncompressed 16-bit strip; no rescaling, black subtraction or demosaicing. */
internal object FoldDng {
    private const val W = 8160
    private const val H = 6120
    private const val HEADER = 4096
    const val SIZE = HEADER + W * H * 2

    fun write(out: OutputStream, raw: ByteBuffer, stride: Int, iso: Int?, ns: Long?,
              black: FloatArray?, neutral: DoubleArray?) {
        require(stride >= W / 4 * 5 && raw.remaining() == H * stride)
        val buf = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x4949).putShort(42).putInt(8)
        var extra = 1024
        fun entry(tag: Int, type: Int, count: Int, bytes: ByteArray) {
            buf.putShort(tag.toShort()).putShort(type.toShort()).putInt(count)
            if (bytes.size <= 4) buf.put(bytes.copyOf(4))
            else {
                buf.putInt(extra)
                val pos = buf.position()
                buf.position(extra)
                buf.put(bytes)
                extra = (buf.position() + 3) and -4
                buf.position(pos)
            }
        }
        fun ints(vararg values: Int): ByteArray {
            val b = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in values) b.putInt(v)
            return b.array()
        }
        fun short(tag: Int, value: Int) = entry(tag, 3, 1, ints(value).copyOf(2))
        fun long(tag: Int, value: Int) = entry(tag, 4, 1, ints(value))
        fun ascii(tag: Int, value: String) = entry(tag, 2, value.length + 1, (value + "\u0000").toByteArray())
        fun rat(tag: Int, values: DoubleArray, signed: Boolean = false) {
            val pairs = values.flatMap { listOf((it * 100000).roundToInt(), 100000) }.toIntArray()
            entry(tag, if (signed) 10 else 5, values.size, ints(*pairs))
        }
        fun directory(start: Int, fields: () -> Unit) {
            buf.position(start + 2)
            fields()
            buf.putShort(start, ((buf.position() - start - 2) / 12).toShort())
            buf.putInt(0)
        }
        directory(8) {
            long(254, 0)
            long(256, W)
            long(257, H)
            short(258, 16)
            short(259, 1)
            short(262, 32803)
            ascii(271, "Samsung")
            ascii(272, "SM-F956N")
            long(273, HEADER)
            short(274, 1)
            short(277, 1)
            long(278, H)
            long(279, W * H * 2)
            short(284, 1)
            ascii(305, "SkyGoTo RAW10")
            entry(33421, 3, 2, byteArrayOf(2,0,2,0))
            entry(33422, 1, 4, byteArrayOf(1,2,0,1))
            long(34665, 768)
            entry(50706, 1, 4, byteArrayOf(1,4,0,0))
            entry(50707, 1, 4, byteArrayOf(1,1,0,0))
            ascii(50708, "Samsung SM-F956N SkyGoTo RAW10")
            entry(50710, 1, 3, byteArrayOf(0,1,2))
            short(50711, 1)
            // Use a common level; per-site offsets on this vendor path are not calibrated.
            val level = black?.average()?.takeIf { it in 0.0..1022.0 } ?: 64.0
            rat(50714, doubleArrayOf(level))
            long(50717, 1023)
            // Provisional D65 approximation from the Fold6 sample CCM, not a calibrated profile.
            rat(50721, doubleArrayOf(.9848,-.2665,-.1593,-.375,1.333,.0216,-.0932,.2824,.3314), true)
            rat(50728, neutral?.takeIf { it.size == 3 && it.all { v -> v.isFinite() && v > 0 } }
                ?: doubleArrayOf(.49609375,1.0,.5546875))
            short(50778, 21)
        }
        directory(768) {
            if (ns != null && ns > 0) {
                if (ns <= Int.MAX_VALUE) entry(33434, 5, 1, ints(ns.toInt(), 1000000000))
                else entry(33434, 5, 1, ints((ns / 1000).toInt(), 1000000))
            }
            if (iso != null && iso in 1..65535) short(34855, iso)
        }
        out.write(buf.array())
        val src = raw.duplicate()
        val row = ByteArray(W / 4 * 5)
        val dst = ByteArray(W * 2)
        for (y in 0 until H) {
            src.position(raw.position() + y * stride)
            src.get(row)
            var j = 0
            for (i in row.indices step 5) {
                val low = row[i+4].toInt()
                for (k in 0..3) {
                    val value = ((row[i+k].toInt() and 255) shl 2) or ((low ushr (2*k)) and 3)
                    dst[j++] = value.toByte()
                    dst[j++] = (value ushr 8).toByte()
                }
            }
            out.write(dst)
        }
    }
}
