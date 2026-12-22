package io.github.solanachetis.explain.demo

import io.github.solanachetis.explain.rpc.HttpReply
import io.github.solanachetis.explain.rpc.RpcTransport
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class) // currentTime, the virtual clock of runTest
class DevnetTest {
    private val blockhash = "EkSnNWid2cvwEVnVx9aBqawnmiCNiDgp3gUdkDPTKN1N"

    private fun answering(status: Int, body: String) = RpcTransport { _, _ -> HttpReply(status, body) }

    @Test
    fun `the wallet and the server are both on devnet`() {
        assertEquals("solana:devnet", CLUSTER.fullName)
        assertEquals("https://api.devnet.solana.com", RPC_URL)
        assertEquals(RPC_URL, Server.DEVNET.rpcUrl)
        assertNull(Server.NONE.rpcUrl)
        // The two others are only there to fail: they are not on the internet.
        assertEquals("https://10.255.255.1", Server.NEVER_ANSWERS.rpcUrl)
        assertEquals("https://127.0.0.1:1", Server.REFUSES.rpcUrl)
    }

    @Test
    fun `asks devnet for the latest blockhash, and only that`() = runTest {
        var asked = ""
        val found = latestBlockhash { url, body ->
            asked = "$url $body"
            HttpReply(200, """{"jsonrpc":"2.0","id":1,"result":{"context":{},"value":{"blockhash":"$blockhash"}}}""")
        }

        assertEquals(blockhash, found.base58())
        assertEquals(
            """https://api.devnet.solana.com {"jsonrpc":"2.0","id":1,"method":"getLatestBlockhash","params":[{"commitment":"confirmed"}]}""",
            asked,
        )
    }

    @Test
    fun `an unusable reply is an error`() = runTest {
        val replies = listOf(
            answering(429, "{}"),
            answering(200, "not json"),
            answering(200, """{"error":{"code":-32000}}"""),
            answering(200, """{"result":{"value":{"blockhash":"tooShort"}}}"""),
        )
        for (reply in replies) assertFailsWith<Exception> { latestBlockhash(reply) }
        assertFailsWith<IOException> { latestBlockhash { _, _ -> throw IOException("no network") } }
    }

    @Test
    fun `success only once confirmed or finalized`() = runTest {
        for (done in listOf("confirmed", "finalized")) {
            val answers = ArrayDeque(listOf(null, "processed", done))
            assertEquals(Confirmation.CONFIRMED, awaitConfirmation { answers.removeFirst() })
        }
    }

    @Test
    fun `a failure on the chain is told`() = runTest {
        assertEquals(Confirmation.FAILED, awaitConfirmation { """failed: {"InstructionError":[0,{"Custom":1}]}""" })
    }

    @Test
    fun `asks every 2 seconds and gives up after 60`() = runTest {
        var asked = 0
        assertEquals(Confirmation.NOT_CONFIRMED, awaitConfirmation { asked++; "processed" })
        assertEquals(60_000, currentTime)
        assertEquals(29, asked) // at 2, 4, …, 58 s
    }

    @Test
    fun `server errors are not the end of the wait`() = runTest {
        var asked = 0
        val result = awaitConfirmation { if (++asked < 3) throw IOException("no network") else "confirmed" }
        assertEquals(Confirmation.CONFIRMED, result)
    }

    @Test
    fun `gives up after 60 seconds even if the server never answers`() = runTest {
        assertEquals(Confirmation.NOT_CONFIRMED, awaitConfirmation { awaitCancellation() })
        assertEquals(60_000, currentTime)
    }
}
