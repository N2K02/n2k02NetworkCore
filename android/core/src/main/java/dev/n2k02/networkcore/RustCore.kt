package dev.n2k02.networkcore

internal object RustCore {
    init { System.loadLibrary("n2k02_network_jni") }
    @JvmStatic external fun workers(current: Int, max: Int, throughput: Long, target: Long, constrained: Boolean): Int
    @JvmStatic external fun download(root: String, stage: String, total: Long, etag: String, sha: String, workers: Int, bridge: NativeTransferBridge): String?
    @JvmStatic external fun reserve(dir: String, date: String, bytes: Long, daily: Long, monthly: Long): Boolean
    @JvmStatic external fun hash(path: String): String?
    @JvmStatic external fun cache(dir: String, sha: String, size: Long, limit: Long, source: String): String?
    @JvmStatic external fun plan(size: Long, parts: Int, min: Long): LongArray?
    @JvmStatic external fun validate(status: Int, range: String, length: Long,
        encoding: String, start: Long, end: Long, total: Long, etag: String,
        expected: String): Boolean
}

data class ByteSpan(val start: Long, val end: Long) {
    init { require(start >= 0 && end > start) }
    val length: Long get() = end - start
}

object RangePlanner {
    fun plan(size: Long, parts: Int, minimum: Long = 1024 * 1024): List<ByteSpan> {
        require(size >= 0 && parts in 1..32 && minimum > 0)
        val raw = checkNotNull(RustCore.plan(size, parts, minimum))
        check(raw.size % 2 == 0 && raw.size <= 64)
        return raw.toList().chunked(2).map { ByteSpan(it[0], it[1]) }
    }
}
