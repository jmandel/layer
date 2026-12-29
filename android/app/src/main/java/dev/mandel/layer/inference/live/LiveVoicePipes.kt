package dev.mandel.layer.inference.live

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.mandel.layer.client.inference.LiveVoiceRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Poll both directions so cancellation also releases an idle reader or a full speaker pipe. */
private class Pipe(pfd: ParcelFileDescriptor, event: Int) {
    private val descriptor = pfd.fileDescriptor
    private val poll = arrayOf(StructPollfd().apply {
        fd = descriptor
        events = event.toShort()
    })

    private suspend fun awaitReady() {
        do {
            currentCoroutineContext().ensureActive()
        } while (Os.poll(poll, 100) == 0)
    }

    suspend fun read(bytes: ByteArray): Int {
        awaitReady()
        return Os.read(descriptor, bytes, 0, bytes.size)
    }

    suspend fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            awaitReady()
            // Keep each write within PIPE_BUF.
            offset += Os.write(descriptor, bytes, offset, minOf(4096, bytes.size - offset))
        }
    }
}

internal fun LiveVoiceRequest.pipes() = VoicePipes(
    Pipe(remotePcmInFd, OsConstants.POLLIN)::read,
    Pipe(controlInFd, OsConstants.POLLIN)::read,
    Pipe(agentPcmOutFd, OsConstants.POLLOUT)::write,
)
