package dev.n2k02.networkcore

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal fun copyExact(input: InputStream, output: OutputStream, expected: Long, onPayload: (Int) -> Unit = {}, check: () -> Unit) {
    require(expected >= 0)
    val buffer = ByteArray(16 * 1024)
    var left = expected
    while (left > 0) {
        check()
        val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
        if (count <= 0) throw EOFException("Incomplete response")
        onPayload(count)
        check()
        output.write(buffer, 0, count)
        left -= count
    }
    check()
    if (input.read() != -1) { onPayload(1); throw IOException("Oversized response") }
    check()
}
