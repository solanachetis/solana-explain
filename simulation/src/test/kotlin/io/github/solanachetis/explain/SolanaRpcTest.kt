package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.rpc.HttpReply
import io.github.solanachetis.explain.rpc.RpcException
import io.github.solanachetis.explain.rpc.RpcTransport
import io.github.solanachetis.explain.rpc.SolanaRpc
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.measureTime
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SolanaRpcTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private fun rpc(t: RpcTransport) = SolanaRpc("https://x", t)
    private fun ok(result: String) = FakeTransport(FakeTransport.ok(result))
    private fun value(v: String) = ok("""{"context":{"slot":1},"value":$v}""")
    private fun read(t: RpcTransport) = rpc(t).addressLookupTable(key(1))

    @Test
    fun rateLimitIsFlagged() {
        val e = assertFailsWith<RpcException> { read(FakeTransport(HttpReply(429, "Too many requests"))) }
        assertTrue(e.rateLimited)
    }

    @Test
    fun jsonRpcRateLimitCodeIsFlagged() {
        val reply = HttpReply(200, """{"jsonrpc":"2.0","id":1,"error":{"code":429,"message":"slow down"}}""")
        assertTrue(assertFailsWith<RpcException> { read(FakeTransport(reply)) }.rateLimited)
    }

    @Test
    fun jsonRpcErrorIsNotRateLimit() {
        val reply = HttpReply(200, """{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"bad"}}""")
        val e = assertFailsWith<RpcException> { read(FakeTransport(reply)) }
        assertFalse(e.rateLimited)
        assertTrue(e.message!!.contains("bad"))
    }

    @Test
    fun serverErrorIsRpcFailure() {
        val e = assertFailsWith<RpcException> { read(FakeTransport(HttpReply(503, "<html>down</html>"))) }
        assertFalse(e.rateLimited)
    }

    @Test
    fun `an exception never carries the endpoint or its key`() {
        val url = "https://mainnet.example-rpc.com/v2/PATHSECRET123?api-key=QUERYSECRET456"
        val echo = """{"error":{"code":-1,"message":"no access to $url (key QUERYSECRET456, PATHSECRET123)"}}"""
        val transports = listOf(
            RpcTransport { u, _ -> throw IOException("Server returned HTTP response code: 500 for URL: $u") },
            RpcTransport { _, _ -> HttpReply(200, echo) },
            RpcTransport { u, _ -> HttpReply(500, "failed for $u") },
        )
        for (t in transports) {
            val e = assertFailsWith<RpcException> { SolanaRpc(url, t).addressLookupTable(key(1)) }
            val all = e.stackTraceToString()
            assertFalse("SECRET" in all, all)
            assertFalse("example-rpc" in all, all)
        }
    }

    @Test
    fun readsUseConfirmedCommitment() {
        val t = value("null")
        read(t)
        assertTrue(t.bodies.single().contains("\"commitment\":\"confirmed\""), t.bodies.single())
    }

    @Test
    fun multipleAccountsAreBatchedByHundred() {
        val t = object : RpcTransport {
            val bodies = mutableListOf<String>()
            override fun post(url: String, jsonBody: String): HttpReply {
                bodies += jsonBody
                val n = Regex("\"[1-9A-HJ-NP-Za-km-z]{32,44}\"").findAll(jsonBody).count()
                val values = List(n) { "null" }.joinToString(",")
                return FakeTransport.ok("""{"context":{"slot":1},"value":[$values]}""")
            }
        }
        val out = rpc(t).multipleAccounts(List(150) { key(it) })
        assertEquals(150, out.size)
        assertEquals(2, t.bodies.size)
        assertTrue(rpc(t).multipleAccounts(emptyList()).isEmpty())
        assertEquals(2, t.bodies.size, "no call for an empty list")
    }

    @Test
    fun statusMapping() {
        fun status(v: String) = rpc(value("[$v]")).status("sig")
        assertNull(status("null"))
        assertEquals("confirmed", status("""{"slot":1,"confirmations":0,"err":null,"confirmationStatus":"confirmed"}"""))
        assertEquals("finalized", status("""{"slot":1,"confirmations":null,"err":null,"confirmationStatus":"finalized"}"""))
        assertTrue(status("""{"slot":1,"err":{"InstructionError":[0,"Custom"]},"confirmationStatus":"confirmed"}""")!!.startsWith("failed"))
    }

    private val account = """{"lamports":5,"owner":"${"1".repeat(32)}","data":["AQID","base64"]}"""

    @Test
    fun `accounts are decoded`() {
        val t = value("[$account,null]")
        val info = rpc(t).multipleAccounts(listOf(key(1), key(2)))
        assertTrue(t.bodies.single().contains("getMultipleAccounts"))
        assertEquals(5L, info[0]!!.lamports)
        assertEquals("1".repeat(32), info[0]!!.owner.base58())
        assertContentEquals(byteArrayOf(1, 2, 3), info[0]!!.data)
        assertNull(info[1])
    }

    @Test
    fun `malformed replies are failures, not values`() {
        val bad = listOf(
            "[]", "[$account,$account]", "{}", "null", "[1]", "[{}]",
            "[${account.replace(":5,", ":-1,")}]",
            "[${account.replace(":5,", ":99999999999999999999999,")}]",
            "[${account.replace(":5,", ":\"5\",")}]",
            "[${account.replace(":5,", ":1.5,")}]",
            "[${account.replace("AQID", "***")}]",
            "[${account.replace("\"AQID\",\"base64\"", "")}]",
            "[${account.replace("base64", "base58")}]",
            "[${account.replace("1".repeat(32), "nope")}]",
        )
        for (v in bad) assertFailsWith<RpcException>(v) { rpc(value(v)).multipleAccounts(listOf(key(1))) }
        for (body in listOf("", "[]", "{}", """{"result":{}}""", """{"error":"x","result":{"value":null}}""", "[".repeat(100_000))) {
            assertFailsWith<RpcException>(body.take(30)) { read(FakeTransport(HttpReply(200, body))) }
        }
    }

    @Test
    fun `deeply nested errors are failures`() {
        val nested = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000)
        assertFailsWith<RpcException> { rpc(value("""{"err":$nested,"accounts":null}""")).simulate(byteArrayOf(1), listOf(key(1))) }
        assertFailsWith<RpcException> { rpc(value("""[{"err":$nested}]""")).status("sig") }
    }

    @Test
    fun `an owner of the wrong length is refused before it is decoded`() {
        for (owner in listOf("1".repeat(31), "1".repeat(45), "2".repeat(200_000))) {
            val t = value("[${account.replace("1".repeat(32), owner)}]")
            val took = measureTime { assertFailsWith<RpcException> { rpc(t).multipleAccounts(listOf(key(1))) } }
            assertTrue(took.inWholeMilliseconds < 2_000, "${owner.length} characters took $took")
        }
    }

    @Test
    fun `a runtime exception of a transport keeps only its class name`() {
        val url = "https://mainnet.example-rpc.com/?api-key=QUERYSECRET456"
        val t = RpcTransport { u, _ -> throw IllegalStateException("cannot call $u") }
        val e = assertFailsWith<RpcException> { SolanaRpc(url, t).addressLookupTable(key(1)) }
        val all = e.stackTraceToString()
        assertTrue("IllegalStateException" in e.message!!)
        assertFalse("SECRET" in all || "example-rpc" in all, all)
        val cancelled = RpcTransport { _, _ -> throw CancellationException("stop") }
        assertFailsWith<CancellationException> { SolanaRpc(url, cancelled).addressLookupTable(key(1)) }
    }

    private val table = SolanaPublicKey.from("AddressLookupTab1e1111111111111111111111111")

    /** A table account as the program writes it: 56 bytes of state, then the addresses. */
    private fun tableData(count: Int, type: Int = 1, deactivationSlot: Byte = -1) = ByteArray(56 + 32 * count) {
        when {
            it == 0 -> type.toByte()
            it in 4..11 -> deactivationSlot
            it >= 56 -> ((it - 56) / 32 + 1).toByte()
            else -> 0
        }
    }

    private fun lookup(data: ByteArray, owner: SolanaPublicKey = table) =
        rpc(value("""{"lamports":1,"owner":"${owner.base58()}","data":["${Base64.encode(data)}","base64"]}"""))
            .addressLookupTable(key(9))?.map { it.base58() }

    @Test
    fun `lookup table addresses follow the header`() {
        assertEquals(listOf(key(1).base58(), key(2).base58()), lookup(tableData(2)))
        assertEquals(emptyList(), lookup(tableData(0)))
        // A deactivated table: its content cannot have changed, so it is still read.
        assertEquals(listOf(key(1).base58()), lookup(tableData(1, deactivationSlot = 0)))
    }

    @Test
    fun `anything else is not a lookup table`() {
        assertNull(lookup(tableData(2), owner = key(3)), "wrong owner")
        assertNull(lookup(tableData(2, type = 0)), "uninitialized")
        assertNull(lookup(tableData(2).copyOf(55)), "short")
        assertNull(lookup(ByteArray(0)), "empty")
        assertNull(lookup(tableData(2).copyOf(56 + 33)), "not whole addresses")
        assertNull(lookup(tableData(257)), "too many")
        assertNull(rpc(value("null")).addressLookupTable(key(9)), "missing")
    }

    @Test
    fun `simulate sends the options and reads the accounts`() {
        val t = value("""{"err":null,"accounts":[$account]}""")
        val reply = rpc(t).simulate(byteArrayOf(1, 2, 3, 4), listOf(key(1)))
        assertNull(reply.error)
        assertEquals(5L, reply.accounts.single()!!.lamports)
        val body = t.bodies.single()
        for (part in listOf(
            "\"method\":\"simulateTransaction\"", "\"${Base64.encode(byteArrayOf(1, 2, 3, 4))}\"", "\"encoding\":\"base64\"",
            "\"sigVerify\":false", "\"replaceRecentBlockhash\":true", "\"commitment\":\"confirmed\"",
            "\"accounts\":{\"encoding\":\"base64\",\"addresses\":[\"${key(1).base58()}\"]}",
        )) assertTrue(part in body, "$part in $body")
    }

    @Test
    fun `a failed simulation gives the error and no accounts`() {
        val reply = rpc(value("""{"err":{"InstructionError":[0,{"Custom":1}]},"accounts":[null]}""")).simulate(byteArrayOf(1), listOf(key(1)))
        assertEquals("""{"InstructionError":[0,{"Custom":1}]}""", reply.error)
        assertTrue(reply.accounts.isEmpty())
    }

    @Test
    fun `a simulation reply without err or with the wrong number of accounts is a failure`() {
        for (v in listOf("{}", """{"accounts":[null]}""", """{"err":null}""", """{"err":null,"accounts":null}""", """{"err":null,"accounts":[]}""", """{"err":null,"accounts":[null,null]}""")) {
            assertFailsWith<RpcException>(v) { rpc(value(v)).simulate(byteArrayOf(1), listOf(key(1))) }
        }
    }
}
