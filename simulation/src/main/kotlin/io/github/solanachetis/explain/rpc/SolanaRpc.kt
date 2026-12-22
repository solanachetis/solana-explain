// The read-only part of the RPC client of codama-kotlin (commit c2a539c, kotlin-demo core/SolanaRpc.kt): nothing here
// can sign, send a transaction or ask for an airdrop. Every reply is treated as untrusted.
package io.github.solanachetis.explain.rpc

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.guard.KnownPrograms
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** An HTTP answer: status code and body. */
public data class HttpReply(public val status: Int, public val body: String)

// How long one HTTP exchange may last, and how long a whole explanation waits.
internal const val TIME_LIMIT_MILLIS = 10_000L

// 100 accounts of token or mint size are under 100 KB in base64; 16 MiB leaves room for 12 MiB of large program state
// (order books), while the 64 MiB a transaction may load, 86 MiB in base64, is more than a phone should hold.
internal const val MAX_REPLY_BYTES = 16 * 1024 * 1024

/**
 * Sends one JSON-RPC request. Swappable, to use your own HTTP client and so that tests run without a network.
 *
 * [post] is called on a background thread and may block. It has to end by itself, within about 10 s whatever the server
 * does: the caller stops waiting on time and interrupts the thread, but cannot free a thread that ignores both. It
 * should also stop reading a reply above 16 MiB, which is refused anyway.
 */
public fun interface RpcTransport {
    public fun post(url: String, jsonBody: String): HttpReply
}

/** Plain HTTPS POST: an exchange is cut after 10 s in all, and a reply above 16 MiB is refused. */
public object HttpTransport : RpcTransport by HttpPost()

/** Cuts connections that run out of time. Its thread is a daemon and goes away when idle. */
private val watchdog = ScheduledThreadPoolExecutor(1) { task ->
    Thread(task, "solana-explain-timeout").apply { isDaemon = true }
}.apply {
    setKeepAliveTime(30, TimeUnit.SECONDS)
    allowCoreThreadTimeOut(true)
    removeOnCancelPolicy = true
}

internal class HttpPost(
    private val timeLimitMillis: Long = TIME_LIMIT_MILLIS,
    private val maxReplyBytes: Int = MAX_REPLY_BYTES,
) : RpcTransport {
    override fun post(url: String, jsonBody: String): HttpReply {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = timeLimitMillis.toInt()
            readTimeout = timeLimitMillis.toInt()
            setRequestProperty("Content-Type", "application/json")
        }
        // The two timeouts above bound one wait each, not a reply that trickles. Until the status is known, only closing
        // the connection ends the wait (repeated: closing has no effect while still connecting). After it, the reading
        // loop sees that time is up: closing then could block on the stream being read.
        val answered = AtomicBoolean(false)
        val expired = AtomicBoolean(false)
        val cut = watchdog.scheduleWithFixedDelay(
            { expired.set(true); if (!answered.get()) conn.disconnect() },
            timeLimitMillis, 100, TimeUnit.MILLISECONDS,
        )
        try {
            conn.outputStream.use { it.write(jsonBody.toByteArray()) }
            val status = conn.responseCode
            answered.set(true)
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val reply = HttpReply(status, stream?.let { readCapped(it, expired) }.orEmpty())
            if (expired.get()) throw IOException("timed out") // a closed connection can look like the end of the reply
            return reply
        } catch (e: RuntimeException) { // some implementations throw these from a connection closed under them
            if (expired.get()) throw IOException("timed out")
            throw e
        } finally {
            cut.cancel(false)
            conn.disconnect()
        }
    }

    /** Stops at the cap. The stream is left to `disconnect`: closing it would first read the rest. */
    private fun readCapped(stream: InputStream, expired: AtomicBoolean): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = stream.read(buffer)
            if (expired.get()) throw IOException("timed out")
            if (n < 0) return out.toString("UTF-8")
            if (out.size() + n > maxReplyBytes) throw RpcException("reply too large", rateLimited = false)
            out.write(buffer, 0, n)
        }
    }
}

/**
 * The RPC server could not be reached, refused, or answered something unexpected. [rateLimited]: it asked to slow down
 * (HTTP 429), so another server may help. The message never holds the server's address, which may carry an API key.
 */
public class RpcException(message: String, public val rateLimited: Boolean) : Exception(message)

/** An account as the server describes it. */
public data class AccountInfo(public val lamports: Long, public val owner: SolanaPublicKey, public val data: ByteArray)

/** What a simulation answered. [error]: the raw JSON of "err", null on success; [accounts] is then empty. */
public data class SimulationReply(public val error: String?, public val accounts: List<AccountInfo?>)

/**
 * The few JSON-RPC calls needed to explain a transaction, all of them reads. Calls block: run them off the main thread.
 * Every read asks for "confirmed" data. A network failure or an unexpected reply is an [RpcException].
 */
public class SolanaRpc(private val endpoint: String, private val transport: RpcTransport = HttpTransport) {
    private val confirmed = buildJsonObject { put("commitment", "confirmed") }
    private val base64Confirmed = buildJsonObject { put("commitment", "confirmed"); put("encoding", "base64") }

    private fun call(method: String, vararg params: JsonElement): JsonElement {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", method)
            put("params", JsonArray(params.toList()))
        }.toString()
        val reply = try {
            transport.post(endpoint, body)
        } catch (e: IOException) { // its message can hold the whole URL, so it is neither copied nor kept as the cause
            throw RpcException("$method: network error (${e.javaClass.simpleName})", rateLimited = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) { // from a custom transport: same care with its message
            throw RpcException("$method: transport failed (${e.javaClass.simpleName})", rateLimited = false)
        }
        // A custom transport already holds it, but it is not parsed. (Characters, never more than the bytes.)
        if (reply.body.length > MAX_REPLY_BYTES) throw RpcException("$method: reply too large", rateLimited = false)
        if (reply.status == 429) throw RpcException("$method: rate limited (HTTP 429)", rateLimited = true)
        // runCatching also holds back the StackOverflowError of absurdly nested JSON.
        val json = runCatching { Json.parseToJsonElement(reply.body) }.getOrNull() as? JsonObject
            ?: throw RpcException("$method: HTTP ${reply.status}, not a JSON object", rateLimited = false)
        val error = json["error"]
        if (error != null && error !is JsonNull) {
            val code = ((error as? JsonObject)?.get("code") as? JsonPrimitive)?.intOrNull
            val message = ((error as? JsonObject)?.get("message") as? JsonPrimitive)?.content.orEmpty()
            throw RpcException("$method: error $code ${redact(message)}", rateLimited = code == 429)
        }
        if (reply.status !in 200..299) throw RpcException("$method: HTTP ${reply.status}", rateLimited = false)
        return json["result"] ?: malformed(method)
    }

    /** A server message without the endpoint or any long part of it, where API keys live. */
    private fun redact(message: String): String {
        val secrets = listOf(endpoint) + endpoint.split('/', '?', '&', '=', '@', ':', '#').filter { it.length >= 8 }
        return secrets.fold(message) { text, secret -> text.replace(secret, "…", ignoreCase = true) }.take(200)
    }

    private fun malformed(method: String): Nothing = throw RpcException("$method: unexpected reply", rateLimited = false)

    /** The JSON text of a value of the reply. Writing it recurses, and the server chooses how deeply it is nested. */
    private fun JsonElement.text(method: String): String = runCatching { toString() }.getOrNull() ?: malformed(method)

    private fun str(s: String) = JsonPrimitive(s)

    private fun JsonElement.field(name: String, method: String): JsonElement =
        (this as? JsonObject)?.get(name) ?: malformed(method)

    private fun JsonElement.items(method: String): JsonArray = this as? JsonArray ?: malformed(method)

    private fun JsonElement.string(method: String): String =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: malformed(method)

    private fun base64Data(account: JsonElement, method: String): ByteArray {
        val data = account.field("data", method).items(method)
        if (data.size != 2 || data[1].string(method) != "base64") malformed(method)
        val text = data[0].string(method)
        return runCatching { Base64.decode(text) }.getOrNull() ?: malformed(method)
    }

    private fun accountInfo(account: JsonElement, method: String): AccountInfo? {
        if (account is JsonNull) return null
        val number = account.field("lamports", method) as? JsonPrimitive
        val lamports = number?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 } ?: malformed(method)
        val ownerText = account.field("owner", method).string(method)
        // Decoding base58 costs the square of the length: 32 bytes take 32 to 44 characters.
        if (ownerText.length !in 32..44) malformed(method)
        val owner = runCatching { SolanaPublicKey.from(ownerText) }.getOrNull()?.takeIf { it.bytes.size == 32 }
            ?: malformed(method)
        return AccountInfo(lamports, owner, base64Data(account, method))
    }

    /** Each address, in order (null when missing), asked for by at most 100 at a time. */
    public fun multipleAccounts(addresses: List<SolanaPublicKey>): List<AccountInfo?> =
        addresses.chunked(100).flatMap { chunk ->
            val method = "getMultipleAccounts"
            val keys = buildJsonArray { chunk.forEach { add(str(it.base58())) } }
            val values = call(method, keys, base64Confirmed).field("value", method).items(method)
            if (values.size != chunk.size) malformed(method)
            values.map { accountInfo(it, method) }
        }

    /**
     * The addresses held by the lookup table [table], or null if that account is missing or is not a lookup table.
     * A deactivated table is still read: a table only ever gains addresses, so what it holds cannot have changed, and
     * once the network stops accepting it the simulation fails.
     */
    public fun addressLookupTable(table: SolanaPublicKey): List<SolanaPublicKey>? {
        val method = "getAccountInfo"
        val value = call(method, str(table.base58()), base64Confirmed).field("value", method)
        val account = accountInfo(value, method) ?: return null
        if (account.owner.base58() != KnownPrograms.ADDRESS_LOOKUP_TABLE_PROGRAM) return null
        // 56 bytes of state, starting with the type (u32, 1 = lookup table), then at most 256 addresses:
        // https://github.com/solana-program/address-lookup-table/blob/main/program/src/state.rs
        val data = account.data
        val size = data.size - TABLE_HEADER
        if (size < 0 || size % 32 != 0 || size / 32 > TABLE_MAX_ADDRESSES) return null
        if (data[0].toInt() != 1 || data[1].toInt() != 0 || data[2].toInt() != 0 || data[3].toInt() != 0) return null
        return List(size / 32) { SolanaPublicKey(data.copyOfRange(TABLE_HEADER + 32 * it, TABLE_HEADER + 32 * (it + 1))) }
    }

    /**
     * Runs [transaction] without sending it, signatures not checked and with a fresh blockhash, and returns what
     * [accounts] would then hold. The server refuses more addresses than the transaction has accounts.
     */
    public fun simulate(transaction: ByteArray, accounts: List<SolanaPublicKey>): SimulationReply {
        val method = "simulateTransaction"
        val options = buildJsonObject {
            put("encoding", "base64")
            put("sigVerify", false)
            put("replaceRecentBlockhash", true)
            put("commitment", "confirmed")
            putJsonObject("accounts") {
                put("encoding", "base64")
                put("addresses", buildJsonArray { accounts.forEach { add(str(it.base58())) } })
            }
        }
        val value = call(method, str(Base64.encode(transaction)), options).field("value", method)
        val error = value.field("err", method)
        if (error !is JsonNull) return SimulationReply(error.text(method), emptyList())
        val states = value.field("accounts", method).items(method)
        if (states.size != accounts.size) malformed(method)
        return SimulationReply(null, states.map { accountInfo(it, method) })
    }

    /** "processed", "confirmed", "finalized", "failed: …", or null while unknown. */
    public fun status(signature: String): String? {
        val method = "getSignatureStatuses"
        val values = call(method, buildJsonArray { add(str(signature)) }).field("value", method).items(method)
        val s = values.firstOrNull()
        if (s == null || s is JsonNull) return null
        val fields = s as? JsonObject ?: malformed(method)
        val err = fields["err"]
        if (err != null && err !is JsonNull) return "failed: ${err.text(method)}"
        return (fields["confirmationStatus"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
    }

    private companion object {
        const val TABLE_HEADER = 56
        const val TABLE_MAX_ADDRESSES = 256
    }
}
