package dev.n2k02.networkcore

/** Called from attached native worker threads. Android owns network access and TLS. */
internal class NativeTransferBridge(private val transfer: (Int, ByteSpan) -> String,
    private val cancel: TransferCancellation) {
    fun fetch(index: Int, start: Long, end: Long): String? =
        try { cancel.check(); transfer(index,ByteSpan(start,end)) }
        catch (_: Exception) { cancel.close(); null }
    fun abort() { cancel.close() }
}
