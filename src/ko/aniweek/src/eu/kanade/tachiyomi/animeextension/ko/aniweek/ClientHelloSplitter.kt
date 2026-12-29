package eu.kanade.tachiyomi.animeextension.ko.aniweek

import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Korean ISPs read the host name in the TLS ClientHello and answer a blocked one with a forged reset. They don't
 * reassemble TLS records, so the ClientHello for [host] is sent as two records that split its name. Splitting it over
 * TCP packets alone doesn't help. Other hosts, and handshakes that already hide the name with ECH, are left as they are.
 */
internal class ClientHelloSplittingSocketFactory(host: String) : SocketFactory() {
    private val hostBytes = host.toByteArray(Charsets.US_ASCII)

    override fun createSocket(): Socket = SplittingSocket(hostBytes)

    override fun createSocket(host: String, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket().apply {
        bind(InetSocketAddress(localHost, localPort))
        connect(InetSocketAddress(host, port))
    }

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket().apply {
        bind(InetSocketAddress(localHost, localPort))
        connect(InetSocketAddress(host, port))
    }
}

private class SplittingSocket(private val host: ByteArray) : Socket() {
    private var splittingStream: OutputStream? = null

    @Synchronized
    override fun getOutputStream(): OutputStream = splittingStream
        ?: ClientHelloSplittingStream(super.getOutputStream(), host).also { splittingStream = it }
}

/** Holds back the first TLS record until it is complete, and passes everything after it through. */
internal class ClientHelloSplittingStream(out: OutputStream, private val host: ByteArray) : FilterOutputStream(out) {
    private var pending: ByteArrayOutputStream? = ByteArrayOutputStream()

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        val buffer = pending ?: return out.write(b, off, len)
        if (len == 0) return
        buffer.write(b, off, len)

        val data = buffer.toByteArray()
        if (data[0] == HANDSHAKE_RECORD) {
            if (data.size < RECORD_HEADER_SIZE) return
            val recordEnd = RECORD_HEADER_SIZE + (data[3].toInt() and 0xFF shl 8) + (data[4].toInt() and 0xFF)
            if (data.size < recordEnd) return
            pending = null
            out.write(splitRecord(data, recordEnd))
        } else {
            pending = null
            out.write(data)
        }
    }

    private fun splitRecord(data: ByteArray, recordEnd: Int): ByteArray {
        val hostStart = (RECORD_HEADER_SIZE..recordEnd - host.size).firstOrNull { start ->
            host.indices.all { data[start + it] == host[it] }
        } ?: return data
        val splitAt = hostStart + host.size / 2

        return ByteArrayOutputStream(data.size + RECORD_HEADER_SIZE).apply {
            writeRecord(data, RECORD_HEADER_SIZE, splitAt)
            writeRecord(data, splitAt, recordEnd)
            write(data, recordEnd, data.size - recordEnd)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeRecord(data: ByteArray, start: Int, end: Int) {
        val size = end - start
        write(data, 0, 3) // Content type and version
        write(size shr 8)
        write(size)
        write(data, start, size)
    }

    private companion object {
        private const val HANDSHAKE_RECORD: Byte = 0x16
        private const val RECORD_HEADER_SIZE = 5
    }
}
