package org.koitharu.kotatsu.core.parser.lnreader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import org.koitharu.kotatsu.core.exceptions.CloudFlareProtectedException
import org.koitharu.kotatsu.core.network.CloudFlareInterceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class LNReaderFetchBridgeTest {
    @Test(timeout = 15_000)
    fun closingOneContextCancelsOnlyItsHttpCallWithASharedClient() = runBlocking {
        val canceledServer = PendingResponseServer()
        val survivorServer = PendingResponseServer("survivor content")
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val closedBridge = LNReaderFetchBridge(client, "same-plugin")
        val survivorBridge = LNReaderFetchBridge(client, "same-plugin")
        val canceled = async(Dispatchers.IO) { closedBridge.fetch(canceledServer.url) }
        val survivor = async(Dispatchers.IO) { survivorBridge.fetch(survivorServer.url) }
        try {
            assertTrue(canceledServer.requested.await(3, TimeUnit.SECONDS))
            assertTrue(survivorServer.requested.await(3, TimeUnit.SECONDS))
            closedBridge.cancelRequests()
            closedBridge.cancelRequests()
            assertTrue("Closing one context must close its stalled socket", canceledServer.peerClosed.await(3, TimeUnit.SECONDS))
            withTimeout(3_000) { canceled.join() }
            assertTrue(canceled.isCancelled)
            assertFalse("The other context must remain pending", survivor.isCompleted)
            survivorServer.release.countDown()
            val response = JSONObject(withTimeout(3_000) { survivor.await() })
            assertEquals(200, response.getInt("status"))
            assertEquals("survivor content", response.getString("text"))
            canceledServer.awaitCompletion()
            survivorServer.awaitCompletion()
        } finally {
            closedBridge.cancelRequests()
            survivorBridge.cancelRequests()
            canceled.cancel()
            survivor.cancel()
            canceledServer.close()
            survivorServer.close()
        }
    }

    @Test(timeout = 10_000)
    fun lateFetchesOnAClosedContextNeverCreateHttpCalls() = runBlocking {
        val calls = AtomicInteger()
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) { calls.incrementAndGet() }
            })
            .addInterceptor { chain ->
                requests.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("unexpected".toResponseBody()).build()
            }.build()
        val bridge = LNReaderFetchBridge(client, "closed-context")
        bridge.cancelRequests()
        bridge.cancelRequests()
        try {
            bridge.fetch("http://127.0.0.1/late-sync")
            fail("A closed context must reject synchronous callbacks")
        } catch (_: CancellationException) { }
        try {
            withContext(Dispatchers.IO) { bridge.fetch("http://127.0.0.1/late-io") }
            fail("A closed context must reject callbacks running on IO")
        } catch (_: CancellationException) { }
        assertEquals(0, calls.get())
        assertEquals(0, requests.get())
    }

    @Test(timeout = 15_000)
    fun cancelingAChildOperationStopsItsSocketWithoutCancelingTheParent() = runBlocking {
        val server = PendingResponseServer()
        val operation = Job()
        val child = Job(operation)
        val bridge = LNReaderFetchBridge(OkHttpClient.Builder().retryOnConnectionFailure(false).build(), "child-operation", child)
        val fetching = async(Dispatchers.IO) { bridge.fetch(server.url) }
        try {
            assertTrue(server.requested.await(3, TimeUnit.SECONDS))
            child.cancel()
            assertTrue("Child cancellation must close the blocked HTTP call", server.peerClosed.await(3, TimeUnit.SECONDS))
            withTimeout(3_000) { fetching.join() }
            assertTrue(fetching.isCancelled)
            assertTrue("A child operation must not cancel its parent", operation.isActive)
            server.awaitCompletion()
        } finally {
            child.cancel()
            fetching.cancel()
            bridge.cancelRequests()
            operation.cancel()
            server.close()
        }
    }

    @Test fun cancellingDiscoveryCancelsAnAlreadyBlockedHttpCall() {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newFixedThreadPool(2)
        val requested = java.util.concurrent.CountDownLatch(1)
        val job = kotlinx.coroutines.Job()
        val serving = executor.submit {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                reader.readLine()
                while (!reader.readLine().isNullOrEmpty()) { }
                requested.countDown()
                reader.read() // No response: only call cancellation can release the client promptly.
            }
        }
        try {
            val fetching = executor.submit<String> {
                LNReaderFetchBridge(OkHttpClient(), "discovery", job).fetch("http://127.0.0.1:${server.localPort}/")
            }
            assertTrue(requested.await(3, TimeUnit.SECONDS))
            job.cancel()
            val failure = runCatching { fetching.get(3, TimeUnit.SECONDS) }.exceptionOrNull()
            assertTrue(failure?.cause is kotlinx.coroutines.CancellationException)
            serving.get(3, TimeUnit.SECONDS)
        } finally { job.cancel(); server.close(); executor.shutdownNow() }
    }

	@Test fun protectionResponseRetainsNativeSolverException() {
		val client = OkHttpClient.Builder().addInterceptor(CloudFlareInterceptor()).addInterceptor { chain ->
			Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
				.body("<html><head><title>Just a moment...</title></head><body>Enable JavaScript and cookies to continue</body></html>".toResponseBody()).build()
		}.build()
		val bridge = LNReaderFetchBridge(client, "webnovel")
		val response = JSONObject(bridge.fetch("https://www.webnovel.com/"))
		assertEquals(403, response.getInt("status"))
		assertTrue(response.getString("error").contains("CloudFlare"))
		assertTrue(bridge.pendingFatalException is CloudFlareProtectedException)
	}

	@Test fun unicodeRedirectAndExplicitGzipUseDecodedResponse() {
		val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
		val executor = Executors.newSingleThreadExecutor()
		var query: String? = null
		var encoding: String? = null
		val body = """{"name":"Моя жена"}"""
		val zipped = ByteArrayOutputStream().apply {
			GZIPOutputStream(this).use { it.write(body.toByteArray()) }
		}.toByteArray()
        val serving = executor.submit {
            repeat(2) { index ->
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val request = reader.readLine()
                    val headers = generateSequence { reader.readLine().takeUnless { it.isEmpty() } }.toList()
                    val output = socket.getOutputStream()
                    if (index == 0) {
                        query = request
                        output.write("HTTP/1.1 302 Found\r\nLocation: /result\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    } else {
                        encoding = headers.firstOrNull { it.startsWith("Accept-Encoding:", true) }?.substringAfter(':')?.trim()
                        output.write(("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Type: application/json; charset=utf-8\r\n" +
                            "X-Test: retained\r\nContent-Length: ${zipped.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        output.write(zipped)
                    }
                    output.flush()
                }
            }
        }
		try {
			val url = "http://127.0.0.1:${server.localPort}/search?q=Моя жена&encoded=a%20b"
			val result = JSONObject(LNReaderFetchBridge(OkHttpClient(), "test").fetch(url,
				"""{"headers":{"accept-encoding":"gzip"}}"""))
			assertEquals(body, result.getString("text"))
			assertEquals(200, result.getInt("status"))
			assertTrue(result.getString("url").endsWith("/result"))
			assertEquals("gzip", encoding)
			assertTrue(query!!.contains("%20"))
			assertTrue(query!!.contains("encoded=a%20b"))
			assertFalse(query!!.contains("%2520"))
			assertTrue(result.getJSONObject("headers").toString().contains("retained"))
				serving.get(5, TimeUnit.SECONDS)
		} finally { server.close(); executor.shutdownNow() }
	}

    private class PendingResponseServer(private val response: String? = null) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        private val connection = AtomicReference<Socket>()
        val requested = CountDownLatch(1)
        val peerClosed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val url: String get() = "http://127.0.0.1:${server.localPort}/chapter"
        private val serving = executor.submit {
            server.accept().use { socket ->
                connection.set(socket)
                socket.soTimeout = 5_000
                val reader = socket.getInputStream().bufferedReader()
                check(reader.readLine() != null) { "Expected a request line" }
                while (!reader.readLine().isNullOrEmpty()) { }
                requested.countDown()
                if (response == null) {
                    try {
                        assertEquals("A stalled request must end through client cancellation", -1, reader.read())
                    } catch (_: java.net.SocketException) {
                        // Socket reset is also a client-side close, with no server response sent.
                    }
                    peerClosed.countDown()
                } else {
                    check(release.await(5, TimeUnit.SECONDS)) { "Response was not released" }
                    val body = response.toByteArray(Charsets.UTF_8)
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    output.write(body)
                    output.flush()
                }
            }
        }

        fun awaitCompletion() { serving.get(3, TimeUnit.SECONDS) }

        override fun close() {
            release.countDown()
            server.close()
            connection.get()?.close()
            executor.shutdownNow()
        }
    }
}
