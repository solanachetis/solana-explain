// Everything the demo asks the network itself, and the only two places that say which network: devnet.
package io.github.solanachetis.explain.demo

import androidx.annotation.StringRes
import com.solana.mobilewalletadapter.clientlib.Solana
import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.rpc.HttpTransport
import io.github.solanachetis.explain.rpc.RpcTransport
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The network the wallet is asked to use. */
internal val CLUSTER = Solana.Devnet

/** The public devnet server: no API key. */
internal const val RPC_URL = "https://api.devnet.solana.com"

/** The server the sheet simulates on. The two last ones are there to see what happens when the network fails. */
internal enum class Server(@param:StringRes val label: Int, val rpcUrl: String?) {
    DEVNET(R.string.server_devnet, RPC_URL),
    NONE(R.string.server_none, null),
    NEVER_ANSWERS(R.string.server_never_answers, "https://10.255.255.1"),
    REFUSES(R.string.server_refuses, "https://127.0.0.1:1"),
}

/**
 * A recent blockhash, which a transaction needs to be accepted. The library's `SolanaRpc` has no call for it, since
 * explaining a transaction does not need one. Throws if devnet does not answer as expected.
 */
internal suspend fun latestBlockhash(transport: RpcTransport = HttpTransport): SolanaPublicKey =
    withContext(Dispatchers.IO) {
        val body = """{"jsonrpc":"2.0","id":1,"method":"getLatestBlockhash","params":[{"commitment":"confirmed"}]}"""
        val reply = transport.post(RPC_URL, body)
        check(reply.status == 200) { "HTTP ${reply.status}" }
        val text = Json.parseToJsonElement(reply.body)
            .jsonObject.getValue("result")
            .jsonObject.getValue("value")
            .jsonObject.getValue("blockhash")
            .jsonPrimitive.content
        check(text.length in 32..44) { "not a blockhash" }
        SolanaPublicKey.from(text).also { check(it.bytes.size == 32) { "not a blockhash" } }
    }

internal enum class Confirmation { CONFIRMED, FAILED, NOT_CONFIRMED }

private const val POLL_MILLIS = 2_000L
private const val GIVE_UP_MILLIS = 60_000L

/**
 * A blocking call that the caller can walk away from: on a time limit, it ends by itself a little later (the
 * library's transport gives up after 10 s).
 */
internal suspend fun <T> abandonable(call: () -> T): T = CoroutineScope(Dispatchers.IO).async { call() }.await()

/**
 * Asks [status] (the answers of `SolanaRpc.status`) every 2 s until the transaction is confirmed or has failed.
 * After 60 s at most, whatever the server does, the answer is [Confirmation.NOT_CONFIRMED].
 */
internal suspend fun awaitConfirmation(status: suspend () -> String?): Confirmation =
    withTimeoutOrNull(GIVE_UP_MILLIS) {
        var result: Confirmation? = null
        while (result == null) {
            delay(POLL_MILLIS)
            val answer = try {
                status()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // no answer this time: ask again
                null
            }
            result = when {
                answer == "confirmed" || answer == "finalized" -> Confirmation.CONFIRMED
                answer?.startsWith("failed") == true -> Confirmation.FAILED
                else -> null
            }
        }
        result
    } ?: Confirmation.NOT_CONFIRMED
