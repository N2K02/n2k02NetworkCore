package dev.n2k02.networkcore

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

class CopyExactTest {
    @Test fun exact() {
        val bytes = ByteArray(65537) { it.toByte() }
        val out = ByteArrayOutputStream()
        copyExact(bytes.inputStream(), out, bytes.size.toLong()) {}
        assertArrayEquals(bytes, out.toByteArray())
    }
    @Test fun truncated() {
        assertThrows(EOFException::class.java) {
            copyExact(byteArrayOf(1).inputStream(), ByteArrayOutputStream(), 2) {}
        }
    }
    @Test fun oversized() {
        assertThrows(IOException::class.java) {
            copyExact(byteArrayOf(1,2).inputStream(), ByteArrayOutputStream(), 1) {}
        }
    }
    @Test fun payloadCountsReceivedBytesIncludingRejectedTail() {
        val out=ByteArrayOutputStream()
        var bytes=0
        assertThrows(IOException::class.java) {
            copyExact(byteArrayOf(1,2,3).inputStream(),out,2,{bytes+=it}) {}
        }
        assertEquals(3,bytes)
        assertArrayEquals(byteArrayOf(1,2),out.toByteArray())
    }
    @Test fun cancelledAfterReadStillCountsReceivedPayload() {
        var checks=0
        var bytes=0
        val out=ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            copyExact(byteArrayOf(1).inputStream(),out,1,{bytes+=it}){
                if(++checks==2)throw IOException("cancelled")
            }
        }
        assertEquals(1,bytes)
        assertEquals(0,out.size())
    }
    @Test fun cancelled() {
        var checks = 0
        val out = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            copyExact(byteArrayOf(1).inputStream(), out, 1) {
                if (++checks == 2) throw IOException("cancelled")
            }
        }
        assertEquals(0, out.size())
    }
}
