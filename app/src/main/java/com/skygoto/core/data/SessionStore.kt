package com.skygoto.core.data

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

interface SessionStore {
    fun saveFrame(n: Int, bytes: ByteArray)
    fun saveWeight(n: Int, bytes: ByteArray)
    fun log(line: String)
}

class FileSessionStore(private val dir: File) : SessionStore {
    init { check(dir.mkdirs() || dir.isDirectory) }
    override fun saveFrame(n: Int, bytes: ByteArray) = File(dir, "$n.raw").writeBytes(bytes)
    override fun saveWeight(n: Int, bytes: ByteArray) = File(dir, "$n.npy").writeBytes(bytes)
    @Synchronized override fun log(line: String) = File(dir, "session.jsonl").appendText(line + "\n")
}

object Npy {
    fun float32(values: FloatArray, rows: Int, cols: Int): ByteArray {
        require(rows > 0 && cols > 0 && rows.toLong() * cols == values.size.toLong())
        val dict = "{'descr': '<f4', 'fortran_order': False, 'shape': ($rows, $cols), }"
        val header = (dict + " ".repeat((64 - (11 + dict.length) % 64) % 64) + "\n").toByteArray()
        val buf = ByteBuffer.allocate(10 + header.size + values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x93.toByte()).put("NUMPY".toByteArray()).put(1).put(0)
        buf.putShort(header.size.toShort()).put(header)
        buf.asFloatBuffer().put(values)
        return buf.array()
    }
}
