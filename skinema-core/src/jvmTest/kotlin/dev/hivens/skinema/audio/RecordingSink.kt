package dev.hivens.skinema.audio

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/** [PacedPcmSink] that keeps every byte it was given, for tests about which samples follow which. */
class RecordingSink(bufferFrames: Long = 8_820, private val inner: PacedPcmSink = PacedPcmSink(bufferFrames)) : PcmSink by inner {
    private val written = ByteArrayOutputStream()
    val opens = AtomicInteger()
    val flushes = AtomicInteger()

    val bytes: ByteArray get() = synchronized(written) { written.toByteArray() }

    override fun open(format: PcmFormat) {
        opens.incrementAndGet()
        inner.open(format)
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        synchronized(written) { written.write(data, offset, length) }
        inner.write(data, offset, length)
    }

    override fun flush() {
        flushes.incrementAndGet()
        inner.flush()
    }
}
