package com.ericbarone.drivetrace.obd

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream

/**
 * Plain text commands to the adapter, for the things kotlin-obd-api has no command for. Shares the
 * socket with [ElmSession], so only the session coroutine may use it, between polls. A reply that
 * never arrives yields "" rather than blocking; IO errors propagate so the service reconnects.
 */
class RawElm(private val input: InputStream, private val output: OutputStream) {
    suspend fun ask(command: String, timeoutMs: Long = 2_000L): String = withContext(Dispatchers.IO) {
        drain()
        output.write("$command\r".toByteArray())
        output.flush()
        val reply = StringBuilder()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (input.available() == 0) {
                delay(5)
                continue
            }
            val next = input.read()
            if (next < 0 || next.toChar() == '>') {
                return@withContext reply.toString().replace('\r', ' ').replace('\n', ' ').trim()
            }
            reply.append(next.toChar())
        }
        ""
    }

    private fun drain() {
        while (input.available() > 0) input.read()
    }
}
