package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.rpc.HttpPost
import io.github.solanachetis.explain.rpc.HttpReply
import io.github.solanachetis.explain.rpc.RpcException
import io.github.solanachetis.explain.rpc.RpcTransport
import io.github.solanachetis.explain.rpc.SolanaRpc
import io.github.solanachetis.explain.simulation.OnlineExplainer
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** The wait is bounded, whatever the server does. Short limits; nothing leaves this machine. */
class TimeLimitTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val other = key(2)
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val tableProgram = "AddressLookupTab1e1111111111111111111111111"

    private val transfer = byteArrayOf(2, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0)
    private val bytes = LegacyTransaction.compile(
        me, key(9),
        listOf(TransactionInstruction(system, listOf(AccountMeta(me, true, true), AccountMeta(other, false, true)), transfer)),
    )

    private fun Duration.assertShort() = assertTrue(inWholeMilliseconds < 3_000, "took $this")

    private fun assertGivesUp(transport: RpcTransport, limit: Long = 300) {
        val (result, took) = measureTimedValue {
            runBlocking { OnlineExplainer("http://127.0.0.1:1", transport, limit).explainAndSimulate(bytes, me) }
        }
        took.assertShort()
        assertEquals(SimulationStatus.UNAVAILABLE, result.simulation)
        assertEquals(TransactionExplainer.explain(bytes, me).lines, result.lines)
    }

    @Test
    fun `a transport that never answers is given up on and interrupted`() {
        val freed = CountDownLatch(1)
        assertGivesUp({ _, _ ->
            try {
                Thread.sleep(20_000)
            } finally {
                freed.countDown()
            }
            HttpReply(500, "")
        })
        assertTrue(freed.await(2, TimeUnit.SECONDS), "the thread is still blocked")
    }

    @Test
    fun `a transport that ignores interrupts does not hold the caller`() {
        val release = CountDownLatch(1)
        try {
            assertGivesUp({ _, _ -> release.awaitUninterruptibly(); HttpReply(500, "") })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `several slow calls share one limit`() {
        assertGivesUp({ _, body ->
            Thread.sleep(250)
            val value = if ("simulateTransaction" in body) """{"err":null,"accounts":[null,null]}""" else "[null,null]"
            FakeTransport.ok("""{"value":$value}""")
        }, limit = 400)
    }

    @Test
    fun `no request is made after the limit`() {
        val calls = AtomicInteger()
        // Succeeds, after the limit, and ignores interrupts: only the abandoned work itself can stop.
        assertGivesUp({ _, _ ->
            calls.incrementAndGet()
            CountDownLatch(1).awaitUninterruptibly(400)
            FakeTransport.ok("""{"value":[null,null]}""")
        }, limit = 150)
        Thread.sleep(800) // well past the moment the simulation would be asked
        assertEquals(1, calls.get())
    }

    @Test
    fun `lines found with the tables are kept when the limit is reached`() {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(1)); out.write(ByteArray(64))
        out.write(byteArrayOf(-128, 1, 0, 1, 2)); out.write(me.bytes); out.write(system.bytes); out.write(ByteArray(32) { 9 })
        out.write(byteArrayOf(1, 1, 2, 0, 2, 12)); out.write(transfer)
        out.write(1); out.write(key(50).bytes); out.write(byteArrayOf(1, 0, 0))
        val table = ByteArray(56) { if (it == 0) 1 else if (it in 4..11) -1 else 0 } + other.bytes
        val transport = RpcTransport { _, body ->
            if ("getAccountInfo" !in body) Thread.sleep(20_000)
            FakeTransport.ok("""{"value":{"lamports":1,"owner":"$tableProgram","data":["${Base64.encode(table)}","base64"]}}""")
        }
        val (result, took) = measureTimedValue {
            runBlocking { OnlineExplainer("https://x", transport, 1_000).explainAndSimulate(out.toByteArray(), me) }
        }
        took.assertShort()
        assertEquals(SimulationStatus.UNAVAILABLE, result.simulation)
        assertTrue(other.base58().take(4) in result.lines.single().text, result.lines.toString())
    }

    @Test
    fun `cancelling returns at once while the transport is blocked`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = RpcTransport { _, _ -> entered.countDown(); release.awaitUninterruptibly(); HttpReply(500, "") }
        var finished = false
        try {
            runBlocking {
                val job = launch(Dispatchers.Default) {
                    OnlineExplainer("https://x", blocked, 60_000).explainAndSimulate(bytes, me)
                    finished = true
                }
                entered.await()
                measureTime { job.cancelAndJoin() }.assertShort()
            }
        } finally {
            release.countDown()
        }
        assertTrue(!finished)
    }

    private fun CountDownLatch.awaitUninterruptibly(millis: Long = 20_000) {
        while (true) {
            try {
                await(millis, TimeUnit.MILLISECONDS)
                return
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun server(handler: (HttpExchange) -> Unit, test: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val threads = Executors.newCachedThreadPool()
        server.executor = threads
        server.createContext("/") { runCatching { handler(it) } }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}/?api-key=SECRETSECRET")
        } finally {
            server.stop(0)
            threads.shutdownNow()
        }
    }

    private fun HttpExchange.reply(body: ByteArray, status: Int = 200) {
        requestBody.readBytes()
        sendResponseHeaders(status, body.size.toLong())
        responseBody.use { it.write(body) }
    }

    /** A call that must end, with a failure that does not name the server. */
    private fun assertCallFails(url: String, transport: RpcTransport) {
        measureTime {
            val e = assertFailsWith<RpcException> { SolanaRpc(url, transport).addressLookupTable(key(1)) }
            assertTrue("SECRET" !in e.stackTraceToString())
        }.assertShort()
    }

    @Test
    fun `an ordinary reply is read, with any status`() {
        server({ it.reply("héllo".toByteArray()) }) { assertEquals(HttpReply(200, "héllo"), HttpPost().post(it, "{}")) }
        server({ it.reply("slow down".toByteArray(), 429) }) { assertEquals(HttpReply(429, "slow down"), HttpPost().post(it, "{}")) }
    }

    @Test
    fun `a slow first byte is cut off`() {
        server({ Thread.sleep(20_000) }) { assertCallFails(it, HttpPost(timeLimitMillis = 300)) }
    }

    @Test
    fun `a body that trickles is cut off`() {
        server({ exchange ->
            exchange.requestBody.readBytes()
            exchange.sendResponseHeaders(200, 0)
            repeat(400) {
                exchange.responseBody.write(' '.code)
                exchange.responseBody.flush()
                Thread.sleep(50)
            }
        }) { assertCallFails(it, HttpPost(timeLimitMillis = 300)) }
    }

    @Test
    fun `headers that trickle are cut off`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket ->
            thread(isDaemon = true) {
                runCatching {
                    socket.accept().use { client ->
                        val out = client.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nX-Slow: ".toByteArray())
                        repeat(400) { out.write('a'.code); out.flush(); Thread.sleep(50) }
                    }
                }
            }
            assertCallFails("http://127.0.0.1:${socket.localPort}/?api-key=SECRETSECRET", HttpPost(timeLimitMillis = 300))
        }
    }

    @Test
    fun `a reply above the size cap is refused`() {
        for (status in listOf(200, 500)) {
            server({ it.reply(ByteArray(1_001) { 'a'.code.toByte() }, status) }) {
                assertCallFails(it, HttpPost(maxReplyBytes = 1_000))
            }
        }
        server({ it.reply(ByteArray(1_000) { 'a'.code.toByte() }) }) {
            assertEquals(1_000, HttpPost(maxReplyBytes = 1_000).post(it, "{}").body.length)
        }
    }

    @Test
    fun `a custom transport's reply above the size cap is refused`() {
        val huge = """{"result":{"value":null}}""" + " ".repeat(16 * 1024 * 1024)
        assertFailsWith<RpcException> { SolanaRpc("https://x", FakeTransport(HttpReply(200, huge))).addressLookupTable(key(1)) }
    }
}
