package io.opendroid.engine.wayondroid

import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WayondroidHelperClientTest {
    private class FakeProcess : Process() {
        private val requests = PipedOutputStream()
        private val responses = PipedInputStream()
        private val reader = PipedInputStream(requests).bufferedReader()
        private val writer = PipedOutputStream(responses).bufferedWriter()
        @Volatile private var alive = true

        override fun getOutputStream() = requests
        override fun getInputStream() = responses
        override fun getErrorStream(): InputStream = byteArrayOf().inputStream()
        override fun waitFor() = 0
        override fun exitValue() = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() {
            alive = false
            writer.close()
            requests.close()
        }

        fun reply(line: String) {
            writer.appendLine(line)
            writer.flush()
        }

        fun next() = reader.readLine().split('\t')
    }

    @Test(timeout = 8_000)
    fun outOfOrderCancellationAndLateReplyAreIsolated() = runBlocking {
        val proc = FakeProcess()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val client = WayondroidHelperClient(scope) { proc }
        try {
            val connect = scope.async { client.connect() }
            proc.reply("*\tready\t1")
            val hello = proc.next()
            proc.reply("${hello[0]}\tok\tuid=123")
            assertTrue(connect.await() is HelperConnectionState.Ready)
            val slow = scope.async { client.request("exec", "one") }
            val first = proc.next()
            val quick = scope.async { client.request("exec", "two") }
            val second = proc.next()
            proc.reply("${second[0]}\tok\tsecond")
            assertEquals("second", withTimeout(2000) { quick.await().payload })
            slow.cancelAndJoin()
            assertEquals(listOf("-", "cancel", first[0]), proc.next())
            proc.reply("${first[0]}\tok\tlate")
            val timeout = scope.async { client.request("apps", "one", timeoutMs = 250) }
            val expired = proc.next()
            assertTrue(timeout.await().timedOut)
            assertEquals(listOf("-", "cancel", expired[0]), proc.next())
            val fresh = scope.async { client.request("status", "one") }
            proc.reply("${proc.next()[0]}\tok\tcurrent")
            assertEquals("current", fresh.await().payload)
        } finally {
            proc.destroy()
            scope.cancel()
        }
    }
}
