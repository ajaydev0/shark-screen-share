package com.shark.screenshare

/**
 * Holds the most recent JPEG frame. Capture thread publishes, HTTP client threads wait for newer frames.
 */
class FrameBuffer {
    private val lock = Object()
    private var data: ByteArray? = null
    private var seq = 0L

    fun publish(bytes: ByteArray) {
        synchronized(lock) {
            data = bytes
            seq++
            lock.notifyAll()
        }
    }

    /**
     * Waits up to [timeoutMs] for a frame newer than [lastSeq]. On timeout returns the current frame anyway
     * (so idle clients still get periodic writes and dead sockets are detected). Null if nothing captured yet.
     */
    @Throws(InterruptedException::class)
    fun awaitNewer(lastSeq: Long, timeoutMs: Long): Pair<Long, ByteArray>? {
        synchronized(lock) {
            if (seq <= lastSeq) lock.wait(timeoutMs)
            val d = data ?: return null
            return seq to d
        }
    }

    fun latest(): ByteArray? = synchronized(lock) { data }

    fun clear() = synchronized(lock) {
        data = null
        lock.notifyAll()
    }
}
