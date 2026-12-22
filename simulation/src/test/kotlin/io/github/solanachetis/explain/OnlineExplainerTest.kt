package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.token.accounts.Mint
import io.github.solanachetis.explain.generated.token.accounts.Token
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.pdas.findVaultPda
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction
import io.github.solanachetis.explain.generated.token.instructions.approveCheckedInstruction
import io.github.solanachetis.explain.generated.token.instructions.approveInstruction
import io.github.solanachetis.explain.generated.token.types.AccountState
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.rpc.HttpReply
import io.github.solanachetis.explain.rpc.RpcTransport
import io.github.solanachetis.explain.simulation.OnlineExplainer
import io.github.solanachetis.explain.squads.VaultMessage
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OnlineExplainerTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val other = key(2)
    private val myUsdc = key(3)
    private val theirUsdc = key(4)
    private val second = key(5)
    private val unknownMint = key(6)
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val tokenProgram = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val token2022 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
    private val tableProgram = SolanaPublicKey.from("AddressLookupTab1e1111111111111111111111111")

    private fun account(data: ByteArray, owner: SolanaPublicKey = system, lamports: Long = 1_000_000) =
        """{"lamports":$lamports,"owner":"${owner.base58()}","data":["${Base64.encode(data)}","base64"]}"""

    private fun wallet(lamports: Long) = account(byteArrayOf(), lamports = lamports)

    private fun holdingData(mint: SolanaPublicKey, amount: ULong, owner: SolanaPublicKey = me) =
        Token(mint, owner, amount, null, AccountState.INITIALIZED, null, 0uL, null).encode()

    private fun holding(mint: SolanaPublicKey, amount: ULong, owner: SolanaPublicKey = me) =
        account(holdingData(mint, amount, owner), tokenProgram)

    private fun mintData(decimals: Int) = Mint(null, 0uL, decimals.toUByte(), true, null).encode()

    /** A fake RPC server: what each account holds before and after the transaction. */
    private inner class Chain(
        val before: Map<SolanaPublicKey, String> = emptyMap(),
        val after: Map<SolanaPublicKey, String> = before,
        val err: String = "null",
    ) : RpcTransport {
        val bodies = mutableListOf<String>()

        override fun post(url: String, jsonBody: String): HttpReply {
            bodies += jsonBody
            val request = Json.parseToJsonElement(jsonBody).jsonObject
            val params = request.getValue("params").jsonArray
            fun answer(state: Map<SolanaPublicKey, String>, keys: kotlinx.serialization.json.JsonElement) =
                keys.jsonArray.joinToString(",", "[", "]") { k ->
                    state.entries.firstOrNull { it.key.base58() == k.jsonPrimitive.content }?.value ?: "null"
                }
            val value = when (request.getValue("method").jsonPrimitive.content) {
                "getAccountInfo" -> before.entries.firstOrNull { it.key.base58() == params[0].jsonPrimitive.content }?.value ?: "null"
                "getMultipleAccounts" -> answer(before, params[0])
                "simulateTransaction" -> {
                    val addresses = params[1].jsonObject.getValue("accounts").jsonObject.getValue("addresses")
                    """{"err":$err,"accounts":${if (err == "null") answer(after, addresses) else "null"}}"""
                }
                else -> error("unexpected call")
            }
            return FakeTransport.ok("""{"context":{"slot":1},"value":$value}""")
        }

        fun body(method: String) = bodies.single { "\"method\":\"$method\"" in it }
    }

    private fun sol(lamports: Long, to: SolanaPublicKey = other) = TransactionInstruction(
        system, listOf(AccountMeta(me, true, true), AccountMeta(to, false, true)),
        byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (lamports shr (8 * it)).toByte() },
    )

    /** Any instruction that touches [accounts] with write access. */
    private fun touch(vararg accounts: SolanaPublicKey, program: SolanaPublicKey = tokenProgram) = TransactionInstruction(
        program, accounts.map { AccountMeta(it, false, true) } + AccountMeta(me, true, false), byteArrayOf(3, 1, 0, 0, 0, 0, 0, 0, 0),
    )

    private fun tx(vararg instructions: TransactionInstruction) = LegacyTransaction.compile(me, key(9), instructions.toList())

    private fun run(
        chain: RpcTransport, bytes: ByteArray = tx(sol(500_000_000)), language: Language = Language.EN,
        wallet: SolanaPublicKey = me,
    ) = runBlocking { OnlineExplainer("https://x", chain).explainAndSimulate(bytes, wallet, language) }

    private fun Explanation.shown() = balances.map { "${it.label} ${it.before.toPlainString()} ${it.after.toPlainString()}" }
    private fun Explanation.added() = lines.filter { it.source == Source.SIMULATION }.map { it.action }

    @Test
    fun `resolves lookup tables before explaining`() {
        // v0: a SOL transfer from me to the first address of a table.
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(1)); out.write(ByteArray(64))
        out.write(byteArrayOf(-128, 1, 0, 1, 2)); out.write(me.bytes); out.write(system.bytes); out.write(ByteArray(32) { 9 })
        out.write(byteArrayOf(1, 1, 2, 0, 2, 12, 2, 0, 0, 0, 64, 66, 15, 0, 0, 0, 0, 0))
        out.write(1); out.write(key(50).bytes); out.write(byteArrayOf(1, 0, 0))
        val bytes = out.toByteArray()
        val data = ByteArray(56) { if (it == 0) 1 else if (it in 4..11) -1 else 0 } + other.bytes
        val result = run(Chain(mapOf(key(50) to account(data, tableProgram), me to wallet(2_000_000_000))), bytes)
        val placeholder = GuardTexts.EN.t("lookup.address")
        assertTrue(TransactionExplainer.explain(bytes, me).lines.any { placeholder in it.text })
        assertTrue(result.lines.none { placeholder in it.text }, result.lines.toString())
        assertEquals(SimulationStatus.DONE, result.simulation)
    }

    @Test
    fun `a lookup table that cannot be read leaves the balances out`() {
        val bytes = Base64.decode(javaClass.getResource("/mainnet/pumpfun_v0.b64")!!.readText().trim())
        val chain = Chain()
        val result = run(chain, bytes)
        assertEquals(TransactionExplainer.explain(bytes, me).lines, result.lines)
        assertEquals(SimulationStatus.UNAVAILABLE, result.simulation)
        assertTrue(chain.bodies.none { "simulateTransaction" in it })
    }

    @Test
    fun `balances before and after`() {
        val chain = Chain(
            before = mapOf(me to wallet(2_000_000_000), myUsdc to holding(usdc, 10_000_000uL), theirUsdc to holding(usdc, 0uL, other)),
            after = mapOf(me to wallet(1_500_000_000), myUsdc to holding(usdc, 8_500_000uL), theirUsdc to holding(usdc, 1_500_000uL, other)),
        )
        val result = run(chain, tx(sol(500_000_000), touch(myUsdc, theirUsdc)))
        assertEquals(listOf("SOL 2 1.5", "USDC 10 8.5"), result.shown())
        assertEquals(listOf(null, usdc.base58()), result.balances.map { it.mint?.base58() })
        assertEquals(SimulationStatus.DONE, result.simulation)
        assertEquals(emptyList(), result.added())
    }

    @Test
    fun `an unknown mint is labelled by its address and uses its own decimals`() {
        for (owner in listOf(tokenProgram, token2022)) {
            val chain = Chain(
                before = mapOf(myUsdc to account(holdingData(unknownMint, 500uL), owner), unknownMint to account(mintData(2), owner)),
                after = mapOf(myUsdc to account(holdingData(unknownMint, 0uL), owner)),
            )
            val label = GuardTexts.FR.t("token.unrecognized", unknownMint.base58().let { "${it.take(4)}…${it.takeLast(4)}" })
            assertEquals(listOf("$label 5 0"), run(chain, tx(touch(myUsdc)), Language.FR).shown())
        }
    }

    @Test
    fun `a mint without readable decimals gives no balance, and says so`() {
        val notMints = listOf(
            null,
            account(mintData(2), system),
            account(mintData(2).copyOf(81), tokenProgram),
            account(holdingData(usdc, 1uL), tokenProgram),
            account(mintData(2).copyOf(166).also { it[165] = 2 }, token2022),
        )
        for (mint in notMints) {
            val before = mapOf(myUsdc to holding(unknownMint, 500uL)) + listOfNotNull(mint?.let { unknownMint to it })
            val result = run(Chain(before, before + (myUsdc to holding(unknownMint, 0uL))), tx(touch(myUsdc)))
            assertEquals(emptyList(), result.shown(), mint)
            assertEquals(listOf("sim.balances.incomplete"), result.added())
            assertEquals(Level.UNCHECKED, result.lines.last().level)
            assertEquals(SimulationStatus.DONE, result.simulation)
        }
    }

    @Test
    fun `only token accounts of the token programs count`() {
        val extended = holdingData(usdc, 7_000_000uL).copyOf(170).also { it[165] = 2 }
        val mintType = extended.copyOf().also { it[165] = 1 }
        val fakes = listOf(
            account(holdingData(usdc, 7_000_000uL), system),
            account(holdingData(usdc, 7_000_000uL), key(77)),
            account(holdingData(usdc, 7_000_000uL).copyOf(164), tokenProgram),
            account(extended, tokenProgram),
            account(mintType, token2022),
            account(holdingData(usdc, 7_000_000uL).also { it[108] = 0 }, tokenProgram),
            account(holdingData(usdc, 7_000_000uL, other), tokenProgram),
        )
        for (fake in fakes) assertEquals(emptyList(), run(Chain(emptyMap(), mapOf(myUsdc to fake)), tx(touch(myUsdc))).shown(), fake)
        val real = Chain(emptyMap(), mapOf(myUsdc to account(extended, token2022)))
        assertEquals(listOf("USDC 0 7"), run(real, tx(touch(myUsdc))).shown())
    }

    @Test
    fun `a token account that cannot be decoded is not counted as empty`() {
        val broken = account(holdingData(usdc, 1uL).also { it[108] = 9 }, tokenProgram)
        val result = run(Chain(mapOf(myUsdc to holding(usdc, 5_000_000uL)), mapOf(myUsdc to broken)), tx(touch(myUsdc)))
        assertEquals(emptyList(), result.shown())
        assertEquals(listOf("sim.balances.incomplete"), result.added())
    }

    @Test
    fun `accounts of the same mint are summed without overflow`() {
        val full = holding(usdc, ULong.MAX_VALUE)
        val chain = Chain(mapOf(myUsdc to full, second to full), mapOf(myUsdc to full))
        assertEquals(listOf("USDC 36893488147419.10323 18446744073709.551615"), run(chain, tx(touch(myUsdc, second))).shown())
        val moved = Chain(mapOf(myUsdc to full), mapOf(second to full))
        assertEquals(emptyList(), run(moved, tx(touch(myUsdc, second))).shown(), "unchanged sum: no line")
    }

    @Test
    fun `a token account given away counts as lost`() {
        val chain = Chain(mapOf(myUsdc to holding(usdc, 4_000_000uL)), mapOf(myUsdc to holding(usdc, 4_000_000uL, other)))
        assertEquals(listOf("USDC 4 0"), run(chain, tx(touch(myUsdc))).shown())
    }

    @Test
    fun `the watched accounts are the writable ones of the transaction, each once`() {
        val chain = Chain()
        run(chain, tx(sol(1), sol(2)))
        val addresses = Json.parseToJsonElement(chain.body("simulateTransaction")).jsonObject.getValue("params").jsonArray[1]
            .jsonObject.getValue("accounts").jsonObject.getValue("addresses").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf(me.base58(), other.base58()), addresses)
    }

    @Test
    fun `a wallet that is not in the transaction is not added to the watched accounts`() {
        val chain = Chain()
        val stranger = key(80)
        val result = run(chain, wallet = stranger)
        assertEquals(SimulationStatus.DONE, result.simulation)
        assertTrue(chain.bodies.none { stranger.base58() in it })
    }

    @Test
    fun `a wallet that does not sign is told so, with a server or without`() {
        for (transport in listOf(Chain(), RpcTransport { _, _ -> throw SocketTimeoutException("timeout") })) {
            val result = run(transport, wallet = key(80))
            assertEquals(listOf("wallet.notSigner", "sol.move"), result.lines.map { it.action })
            assertEquals(Level.WARNING, result.verdict)
        }
    }

    @Test
    fun `what someone else's transaction takes from the wallet is a loss`() {
        // The other wallet signs and spends what mine once let it spend.
        val take = byOther(send(other, 10_000_000uL))
        val bytes = LegacyTransaction.compile(other, key(9), listOf(take))
        val chain = Chain(mapOf(myUsdc to tokenState(10_000_000uL, other, 10_000_000uL)), mapOf(myUsdc to tokenState(0uL)))
        val result = run(chain, bytes)
        assertEquals(listOf("sim.loss.only"), result.added())
        assertTrue(result.lines.any { it.action == "wallet.notSigner" }, result.lines.toString())
    }

    @Test
    fun `message bytes are not guessed`() {
        val whole = tx(sol(1))
        val chain = Chain()
        val result = run(chain, whole.copyOfRange(65, whole.size))
        assertEquals(listOf("tx.unreadable" to Level.WARNING), result.lines.map { it.action to it.level })
        assertEquals(SimulationStatus.UNAVAILABLE, result.simulation)
        assertTrue(chain.bodies.isEmpty())
    }

    @Test
    fun `the simulated bytes are the explained ones`() {
        val bytes = tx(sol(1))
        val original = bytes.copyOf()
        val chain = Chain()
        val meddling = RpcTransport { url, body -> bytes.fill(0); chain.post(url, body) }
        run(meddling, bytes)
        val sent = Json.parseToJsonElement(chain.body("simulateTransaction")).jsonObject.getValue("params").jsonArray[0]
        assertContentEquals(original, Base64.decode(sent.jsonPrimitive.content))
    }

    @Test
    fun `failed simulation explains itself`() {
        val funds = listOf(
            """{"InstructionError":[0,{"Custom":1}]}""" to tx(sol(1)),
            """{"InstructionError":[0,{"Custom":1}]}""" to tx(touch(myUsdc)),
            """{"InstructionError":[0,{"Custom":1}]}""" to tx(touch(myUsdc, program = token2022)),
            "\"InsufficientFundsForFee\"" to tx(sol(1)),
            """{"InsufficientFundsForRent":{"account_index":0}}""" to tx(sol(1)),
            """{"InstructionError":[0,"InsufficientFunds"]}""" to tx(sol(1)),
        )
        val others = listOf(
            """{"InstructionError":[0,{"Custom":1}]}""" to tx(touch(myUsdc, program = key(70))),
            """{"InstructionError":[0,{"Custom":2}]}""" to tx(sol(1)),
            """{"InstructionError":[7,{"Custom":1}]}""" to tx(sol(1)),
            """{"InstructionError":"x"}""" to tx(sol(1)),
            "\"AccountNotFound\"" to tx(sol(1)),
            "7" to tx(sol(1)),
        )
        for ((cases, action) in listOf(funds to "sim.failed.funds", others to "sim.failed.other")) {
            for ((err, bytes) in cases) {
                val result = run(Chain(err = err), bytes, Language.FR)
                val line = result.lines.single { it.source == Source.SIMULATION }
                assertEquals(action, line.action, err)
                assertEquals(Level.WARNING, line.level)
                assertEquals(GuardTexts.FR.t(action), line.text)
                assertEquals(SimulationStatus.DONE, result.simulation)
                assertEquals(emptyList(), result.balances)
                assertEquals(TransactionExplainer.explain(bytes, me, Language.FR).lines, result.lines - line)
            }
        }
        assertEquals("Cette transaction échouerait : solde insuffisant.", GuardTexts.FR.t("sim.failed.funds"))
    }

    @Test
    fun `rpc failure falls back to reading`() {
        val bytes = tx(sol(1))
        val good = Chain()
        val failures = listOf(
            RpcTransport { _, _ -> HttpReply(429, "Too many requests") },
            RpcTransport { _, _ -> HttpReply(500, "down") },
            RpcTransport { _, _ -> HttpReply(200, "{not json") },
            RpcTransport { _, _ -> throw SocketTimeoutException("timeout") },
            RpcTransport { _, _ -> throw SecurityException("no INTERNET permission") },
            // Fails at the simulation only, after the first call worked.
            RpcTransport { url, body -> if ("simulateTransaction" in body) HttpReply(500, "") else good.post(url, body) },
        )
        for (transport in failures) {
            val result = run(transport, bytes)
            assertEquals(TransactionExplainer.explain(bytes, me).lines, result.lines)
            assertEquals(SimulationStatus.UNAVAILABLE, result.simulation)
            assertEquals(emptyList(), result.balances)
        }
    }

    @Test
    fun `reserving space on my account is a danger with a dead server too`() {
        val allocate = TransactionInstruction(
            system, listOf(AccountMeta(me, true, true)), byteArrayOf(8, 0, 0, 0, 80, 0, 0, 0, 0, 0, 0, 0),
        )
        val result = run({ _, _ -> throw SocketTimeoutException("timeout") }, tx(allocate))
        assertEquals(listOf("sys.allocate" to Level.DANGER), result.lines.map { it.action to it.level })
        assertEquals(SimulationStatus.UNAVAILABLE, result.simulation)
    }

    @Test
    fun `v1 is not simulated`() {
        val bytes = Base64.decode(javaClass.getResource("/mainnet/pumpfun_v1.b64")!!.readText().trim())
        val chain = Chain()
        val result = run(chain, bytes)
        assertEquals(TransactionExplainer.explain(bytes, me).lines, result.lines)
        assertEquals(SimulationStatus.UNAVAILABLE, result.simulation)
        assertTrue(chain.bodies.isEmpty())
    }

    @Test
    fun `simulation never lowers a level`() {
        val bytes = tx(approveInstruction(myUsdc, other, me, amount = ULong.MAX_VALUE))
        val result = run(Chain(), bytes)
        assertEquals(Level.DANGER, result.verdict)
        assertEquals(TransactionExplainer.explain(bytes, me).lines, result.lines)
        assertEquals(SimulationStatus.DONE, result.simulation)
    }

    /** What the caller gets when the server side fails in [transport]: the reading, and no exception. */
    private fun assertReadingStands(transport: RpcTransport, case: String) {
        val bytes = tx(sol(1))
        val result = run(transport, bytes)
        assertEquals(TransactionExplainer.explain(bytes, me).lines, result.lines, case)
        assertEquals(SimulationStatus.UNAVAILABLE, result.simulation, case)
    }

    @Test
    fun `an Error on the server side does not escape`() {
        for (error in listOf(StackOverflowError(), OutOfMemoryError("test"), NoClassDefFoundError("x/Y"), AssertionError("x"))) {
            assertReadingStands({ _, _ -> throw error }, error.toString())
        }
        val nested = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000)
        assertReadingStands(Chain(err = nested), "deeply nested err")
    }

    @Test
    fun `a cancellation that is not the caller's is a server failure`() {
        val transports = mapOf<String, RpcTransport>(
            "thrown" to RpcTransport { _, _ -> throw CancellationException("stop") },
            "its own timeout" to RpcTransport { _, _ -> runBlocking { withTimeout(1) { delay(5_000) } }; HttpReply(500, "") },
            "a cancelled future" to RpcTransport { _, _ -> CompletableFuture<HttpReply>().also { it.cancel(true) }.get() },
            "interrupted" to RpcTransport { _, _ -> throw InterruptedException() },
        )
        for ((case, transport) in transports) assertReadingStands(transport, case)
    }

    @Test
    fun `cancelling stays a cancellation`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var finished = false
        var cancelled = false
        val calls = AtomicInteger()
        // Succeeds, and ignores interrupts: only the cancellation can stop the next request.
        val slow = RpcTransport { _, _ ->
            calls.incrementAndGet()
            entered.countDown()
            while (true) {
                try {
                    release.await()
                    break
                } catch (_: InterruptedException) {
                }
            }
            FakeTransport.ok("""{"value":[null,null]}""")
        }
        runBlocking {
            val job = launch(Dispatchers.Default) {
                try {
                    OnlineExplainer("https://x", slow).explainAndSimulate(tx(sol(1)), me)
                    finished = true
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
            entered.await()
            job.cancelAndJoin()
        }
        release.countDown()
        Thread.sleep(500) // long enough for the simulation to be asked, were the work still going
        assertTrue(cancelled && !finished)
        assertEquals(1, calls.get())
    }

    @Test
    fun `decimals of a mint that changes how amounts are shown are unknown`() {
        fun tlv(type: Int, size: Int, declared: Int = size) =
            byteArrayOf(type.toByte(), (type shr 8).toByte(), declared.toByte(), (declared shr 8).toByte()) + ByteArray(size)
        fun mint(extensions: ByteArray) =
            account(mintData(1).copyOf(165) + byteArrayOf(1) + extensions, token2022)
        fun shown(before: String?, after: String? = before, watchMint: Boolean = false): Explanation {
            val accounts = mapOf(myUsdc to holding(unknownMint, 1_000uL))
            val chain = Chain(
                accounts + listOfNotNull(before?.let { unknownMint to it }),
                mapOf(myUsdc to holding(unknownMint, 850uL)) + listOfNotNull(after?.let { unknownMint to it }),
            )
            return run(chain, tx(if (watchMint) touch(myUsdc, unknownMint) else touch(myUsdc)))
        }
        // Token-2022: interface/src/extension/mod.rs, 10 = InterestBearingConfig, 25 = ScaledUiAmount.
        val unknown = mapOf(
            "interest bearing" to tlv(10, 52),
            "scaled" to tlv(25, 56),
            "scaled after another" to tlv(3, 32) + tlv(25, 56),
            "a type this library does not know" to tlv(29, 4),
            "a type over 255" to tlv(256 + 3, 4),
            "a value past the end" to tlv(3, 8, declared = 32),
            "a length cut off" to byteArrayOf(3, 0, 32),
        )
        for ((case, extensions) in unknown) {
            for (watched in listOf(false, true)) {
                val result = shown(mint(extensions), watchMint = watched)
                assertEquals(emptyList(), result.shown(), case)
                assertEquals(listOf("sim.balances.incomplete"), result.added(), case)
            }
        }
        val readable = mapOf(
            "other extensions" to tlv(3, 32) + tlv(18, 64),
            "unused space" to tlv(3, 32) + ByteArray(40),
            "one spare byte" to tlv(3, 32) + byteArrayOf(25),
            "nothing" to byteArrayOf(),
        )
        for ((case, extensions) in readable) {
            assertEquals(listOf("100 85"), shown(mint(extensions)).balances.map { "${it.before} ${it.after}" }, case)
        }
        // Either state of a watched mint is enough to doubt it.
        val plain = mint(byteArrayOf())
        assertEquals(emptyList(), shown(plain, mint(tlv(25, 56)), watchMint = true).shown())
        assertEquals(emptyList(), shown(mint(tlv(25, 56)), plain, watchMint = true).shown())
    }

    @Test
    fun `a long extension does not hide one that rescales amounts`() {
        // 19 = TokenMetadata, 25 = ScaledUiAmount: the length of the first takes both of its bytes.
        val extensions = byteArrayOf(19, 0, -68, 2) + ByteArray(700) + byteArrayOf(25, 0, 56, 0) + ByteArray(56)
        val mint = account(mintData(1).copyOf(165) + byteArrayOf(1) + extensions, token2022)
        val before = mapOf(myUsdc to holding(unknownMint, 1_000uL), unknownMint to mint)
        val result = run(Chain(before, before + (myUsdc to holding(unknownMint, 850uL))), tx(touch(myUsdc)))
        assertEquals(emptyList(), result.shown())
        assertEquals(listOf("sim.balances.incomplete"), result.added())
    }

    @Test
    fun `a mint initialized by the transaction keeps its balance`() {
        val chain = Chain(
            before = mapOf(unknownMint to account(ByteArray(82), tokenProgram)),
            after = mapOf(unknownMint to account(mintData(2), tokenProgram), myUsdc to holding(unknownMint, 500uL)),
        )
        val result = run(chain, tx(touch(myUsdc, unknownMint)))
        assertEquals(listOf("0 5"), result.balances.map { "${it.before} ${it.after}" })
        assertEquals(emptyList(), result.added())
    }

    /** [myUsdc] as the simulation leaves it: [theirs] may then spend all of it. */
    private fun drained(vararg extra: Pair<SolanaPublicKey, String>): Chain {
        val approved = Token(usdc, me, 10_000_000uL, other, AccountState.INITIALIZED, null, ULong.MAX_VALUE, null).encode()
        val before = mapOf(myUsdc to holding(usdc, 10_000_000uL)) + extra
        return Chain(before, before + (myUsdc to account(approved, tokenProgram)))
    }

    private val unknownProgram = key(70)

    @Test
    fun `state findings only with an unchecked program`() {
        val chain = drained()
        val unknown = run(chain, tx(touch(myUsdc, program = unknownProgram)))
        assertEquals(listOf("sim.approve.unlimited"), unknown.added())
        assertEquals(Level.DANGER, unknown.verdict)
        assertEquals(2, chain.bodies.size, "no call beyond the balances")
        val known = approveCheckedInstruction(myUsdc, usdc, other, me, amount = ULong.MAX_VALUE, decimals = 6u)
        assertEquals(emptyList(), run(drained(), tx(known)).added())
    }

    private val wsol = SolanaPublicKey.from("So11111111111111111111111111111111111111112")
    private val myWsol = key(33)
    private val memoProgram = SolanaPublicKey.from("MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr")
    private val memo = TransactionInstruction(memoProgram, emptyList(), "hi".encodeToByteArray())

    private fun tokenState(
        amount: ULong, delegate: SolanaPublicKey? = null, allowance: ULong = 0uL, close: SolanaPublicKey? = null,
        mint: SolanaPublicKey = usdc, program: SolanaPublicKey = tokenProgram,
    ): String {
        val native = if (mint == wsol) 2_039_280uL else null
        val data = Token(mint, me, amount, delegate, AccountState.INITIALIZED, native, allowance, close).encode()
        return account(if (program == token2022) data.copyOf(170).also { it[165] = 2 } else data, program)
    }

    private val readableApprove get() = approveCheckedInstruction(myUsdc, usdc, other, me, amount = 5_000_000uL, decimals = 6u)

    private fun approved(allowance: ULong) =
        Chain(mapOf(myUsdc to tokenState(10_000_000uL)), mapOf(myUsdc to tokenState(10_000_000uL, other, allowance)))

    @Test
    fun `an approve below the balance that names its token is not said again`() {
        assertEquals(emptyList(), run(approved(5_000_000uL), tx(readableApprove)).added())
        // Base units say neither how much it is nor of what.
        val plain = approveInstruction(myUsdc, other, me, amount = 5_000_000uL)
        assertEquals(listOf("sim.approve.limited"), run(approved(5_000_000uL), tx(plain)).added())
    }

    @Test
    fun `that a delegate may take all of it is always said`() {
        // The amount alone does not say that it is the whole balance, or more.
        for (allowance in listOf(10_000_000uL, 50_000_000uL)) {
            val plain = approveInstruction(myUsdc, other, me, amount = allowance)
            val checked = approveCheckedInstruction(myUsdc, usdc, other, me, amount = allowance, decimals = 6u)
            for (approve in listOf(plain, checked)) {
                assertEquals(listOf("sim.approve.all"), run(approved(allowance), tx(approve)).added())
            }
        }
        // An NFT: "1 base unit" is all there is.
        fun nft(delegate: SolanaPublicKey?, allowance: ULong) = account(
            Token(unknownMint, me, 1uL, delegate, AccountState.INITIALIZED, null, allowance, null).encode(), tokenProgram,
        )
        val chain = Chain(mapOf(myUsdc to nft(null, 0uL)), mapOf(myUsdc to nft(other, 1uL)))
        val approve = approveInstruction(myUsdc, other, me, amount = 1uL)
        assertEquals(listOf("sim.approve.all"), run(chain, tx(approve)).added())
    }

    @Test
    fun `one line only for an approve of an unrecognized token`() {
        fun state(delegate: SolanaPublicKey?, allowance: ULong) = account(
            Token(unknownMint, me, 500uL, delegate, AccountState.INITIALIZED, null, allowance, null).encode(), tokenProgram,
        )
        val chain = Chain(mapOf(myUsdc to state(null, 0uL)), mapOf(myUsdc to state(other, 100uL)))
        val approve = approveCheckedInstruction(myUsdc, unknownMint, other, me, amount = 100uL, decimals = 2u)
        val result = run(chain, tx(approve))
        assertEquals(listOf("approve.limited"), result.lines.map { it.action })
    }

    @Test
    fun `a permission removed then given again by what cannot be read is said`() {
        val revoke = TokenInstruction.Revoke(myUsdc, me, emptyList()).toInstruction()
        for ((allowance, action) in listOf(ULong.MAX_VALUE to "sim.approve.unlimited", 5_000_000uL to "sim.approve.limited")) {
            val approve = approveCheckedInstruction(myUsdc, usdc, other, me, amount = allowance, decimals = 6u)
            val bytes = tx(approve, revoke, touch(myUsdc, program = unknownProgram))
            assertEquals(listOf(action), run(approved(allowance), bytes).added())
        }
    }

    @Test
    fun `an approve of an account that looks like mine does not hide one of mine`() {
        // Same first and last four characters as my account once shortened: 58^4 more leaves the last four as they are.
        val number = BigInteger(1, myUsdc.bytes) + BigInteger.valueOf(58).pow(4)
        val lookAlike = SolanaPublicKey(number.toByteArray())
        assertEquals(myUsdc.base58().take(4), lookAlike.base58().take(4))
        assertEquals(myUsdc.base58().takeLast(4), lookAlike.base58().takeLast(4))
        val junk = approveInstruction(lookAlike, other, me, amount = ULong.MAX_VALUE)
        val result = run(approved(ULong.MAX_VALUE), tx(junk, touch(myUsdc, program = unknownProgram)))
        assertEquals(listOf("sim.approve.unlimited"), result.added())
    }

    /** A batch of the token program: for each part its number of accounts, its data length and its data. */
    private fun batch(vararg parts: TransactionInstruction) = TransactionInstruction(
        tokenProgram, parts.flatMap { it.accounts },
        parts.fold(byteArrayOf(-1)) { data, part ->
            data + byteArrayOf(part.accounts.size.toByte(), part.data.size.toByte()) + part.data
        },
    )

    @Test
    fun `a tiny approve that names its token does not hide the plain one that replaces it`() {
        val tiny = approveCheckedInstruction(myUsdc, usdc, other, me, amount = 1uL, decimals = 6u)
        val plain = approveInstruction(myUsdc, other, me, amount = 9_999_999uL)
        val revoke = TokenInstruction.Revoke(myUsdc, me, emptyList()).toInstruction()
        for (instructions in listOf(listOf(tiny, plain), listOf(tiny, revoke, plain), listOf(batch(tiny, plain)))) {
            val result = run(approved(9_999_999uL), tx(*instructions.toTypedArray()))
            assertEquals(listOf("sim.approve.limited"), result.added())
            assertTrue(result.lines.any { "9.999999 USDC" in it.text }, result.lines.toString())
        }
        // The other way round, the last one says it all.
        for (instructions in listOf(listOf(plain, readableApprove), listOf(batch(plain, readableApprove)))) {
            assertEquals(emptyList(), run(approved(5_000_000uL), tx(*instructions.toTypedArray())).added())
        }
    }

    @Test
    fun `an approve that names its token inside a proposal does not hide a plain one`(): Unit = runBlocking {
        val vault = SolanaPublicKey(findVaultPda(key(20), 0u).bytes)
        val proposal = Squads.VaultTransactionCreate(
            key(20), key(21), me, me, system,
            VaultTransactionCreateArgs(0u, 0u, VaultMessage.compile(vault, listOf(readableApprove)).encode(), null),
        ).toInstruction()
        val plain = approveInstruction(myUsdc, other, me, amount = 5_000_000uL)
        val result = run(approved(5_000_000uL), tx(plain, proposal))
        assertTrue(result.lines.any { it.action == "approve.limited" && "USDC" in it.text && !it.inVault }, result.lines.toString())
        assertTrue("sim.approve.limited" in result.added(), result.lines.toString())
    }

    private fun send(authority: SolanaPublicKey, amount: ULong) =
        TokenInstruction.TransferChecked(myUsdc, usdc, theirUsdc, authority, amount, 6u, emptyList()).toInstruction()

    @Test
    fun `a batch with a part that says nothing may hide a loss`() {
        val revoke = TokenInstruction.Revoke(myUsdc, me, emptyList()).toInstruction()
        val chain = Chain(mapOf(myUsdc to tokenState(10_000_000uL, other, 10_000_000uL)), mapOf(myUsdc to tokenState(0uL)))
        val result = run(chain, tx(batch(byOther(send(other, 10_000_000uL)), revoke)))
        assertTrue(result.lines.any { it.action == "revoke" }, result.lines.toString())
        assertEquals(listOf("sim.loss.only"), result.added())
    }

    @Test
    fun `a batch of sends I sign is not called a loss`() {
        val chain = Chain(mapOf(myUsdc to tokenState(10_000_000uL)), mapOf(myUsdc to tokenState(6_000_000uL)))
        assertEquals(emptyList(), run(chain, tx(batch(send(me, 2_000_000uL), send(me, 2_000_000uL)))).added())
    }

    @Test
    fun `wrapping SOL and paying with it is not called a loss`() {
        val theirWsol = key(34)
        val sync = TransactionInstruction(tokenProgram, listOf(AccountMeta(myWsol, false, true)), byteArrayOf(17))
        val pay = TokenInstruction.TransferChecked(myWsol, wsol, theirWsol, me, 1_000_000_000uL, 9u, emptyList()).toInstruction()
        val empty = tokenState(0uL, mint = wsol)
        val chain = Chain(
            mapOf(me to wallet(3_000_000_000), myWsol to empty),
            mapOf(me to wallet(2_000_000_000), myWsol to empty),
        )
        val result = run(chain, tx(sol(1_000_000_000, myWsol), sync, pay))
        assertEquals(listOf("SOL 3 2"), result.shown())
        assertEquals(emptyList(), result.added())
    }


    @Test
    fun `a transfer that runs a hook does not leave the simulated delegate unsaid`() {
        val send = TokenInstruction.TransferChecked(myUsdc, usdc, theirUsdc, me, 1uL, 6u, emptyList()).toInstruction()
        val hooked = TransactionInstruction(token2022, send.accounts + AccountMeta(unknownProgram, false, false), send.data)
        val chain = Chain(
            mapOf(myUsdc to tokenState(10_000_000uL, program = token2022)),
            mapOf(myUsdc to tokenState(9_999_999uL, other, ULong.MAX_VALUE, program = token2022)),
        )
        val result = run(chain, tx(hooked))
        assertTrue(result.lines.any { it.action == "t22.hook" }, result.lines.toString())
        assertTrue("sim.approve.unlimited" in result.added(), result.lines.toString())
        assertEquals(Level.DANGER, result.verdict)
    }

    @Test
    fun `what a proposal would do with my signature does not hide what this transaction does`(): Unit = runBlocking {
        val approve = approveInstruction(myUsdc, other, me, amount = ULong.MAX_VALUE)
        val proposal = Squads.VaultTransactionCreate(
            key(20), key(21), me, me, system,
            VaultTransactionCreateArgs(0u, 0u, VaultMessage.compile(SolanaPublicKey(findVaultPda(key(20), 0u).bytes), listOf(approve)).encode(), null),
        ).toInstruction()
        assertTrue(TransactionExplainer.explain(tx(proposal), me).lines.none { it.level == Level.UNCHECKED || it.action == "squads.vault.notFound" })
        // A note that names my account, so that the simulation watches it without anything being left unread.
        val note = TransactionInstruction(memoProgram, listOf(AccountMeta(myUsdc, false, true)), "hi".encodeToByteArray())
        val result = run(approved(ULong.MAX_VALUE), tx(proposal, note))
        assertTrue(result.lines.any { it.action == "approve.unlimited" && !it.inVault }, result.lines.toString())
        assertTrue("sim.approve.unlimited" in result.added(), result.lines.toString())
    }

    /** A token instruction that someone else signs, on [account]: reading it says nothing about the wallet. */
    private fun byOther(instruction: TransactionInstruction) = TransactionInstruction(
        instruction.programId,
        instruction.accounts.map { AccountMeta(it.publicKey, it.publicKey == other, it.isWritable) },
        instruction.data,
    )

    @Test
    fun `a power that already existed and is now used shows as a loss`() {
        val closing = byOther(TokenInstruction.CloseAccount(myWsol, other, other, emptyList()).toInstruction())
        val closed = Chain(mapOf(myWsol to tokenState(1_000_000_000uL, close = other, mint = wsol)), emptyMap())
        val taking = byOther(
            TokenInstruction.TransferChecked(myUsdc, usdc, theirUsdc, other, 10_000_000uL, 6u, emptyList()).toInstruction(),
        )
        val taken = Chain(
            mapOf(myUsdc to tokenState(10_000_000uL, other, 10_000_000uL)), mapOf(myUsdc to tokenState(0uL)),
        )
        for ((chain, instruction) in listOf(closed to closing, taken to taking)) {
            for (extra in listOf(emptyList(), listOf(memo))) {
                val bytes = tx(*(listOf(instruction) + extra).toTypedArray())
                assertEquals(listOf("sim.loss.only"), run(chain, bytes).added())
            }
        }
    }

    @Test
    fun `an ordinary send or burn is not called a loss`() {
        val send = TokenInstruction.TransferChecked(myUsdc, usdc, theirUsdc, me, 4_000_000uL, 6u, emptyList()).toInstruction()
        val open = TransactionInstruction(
            SolanaPublicKey.from("ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL"),
            listOf(
                AccountMeta(me, true, true), AccountMeta(theirUsdc, false, true), AccountMeta(other, false, false),
                AccountMeta(usdc, false, false), AccountMeta(system, false, false), AccountMeta(tokenProgram, false, false),
            ),
            byteArrayOf(1),
        )
        val burn = TokenInstruction.BurnChecked(myUsdc, usdc, me, 4_000_000uL, 6u, emptyList()).toInstruction()
        for (bytes in listOf(tx(send), tx(open, send), tx(burn))) {
            val chain = Chain(mapOf(myUsdc to tokenState(10_000_000uL)), mapOf(myUsdc to tokenState(6_000_000uL)))
            val result = run(chain, bytes)
            assertEquals(listOf("USDC 10 6"), result.shown())
            assertEquals(emptyList(), result.added())
        }
        val paid = run(Chain(mapOf(me to wallet(2_000_000_000)), mapOf(me to wallet(1_000_000_000))), tx(sol(1_000_000_000)))
        assertEquals(listOf("SOL 2 1"), paid.shown())
        assertEquals(emptyList(), paid.added())
    }

    @Test
    fun `an instruction or a vault that could not be read calls for the loss line`() {
        val unreadable = TransactionInstruction(tokenProgram, listOf(AccountMeta(myUsdc, false, true)), byteArrayOf(-2))
        val lostVault = Squads.VaultTransactionCreate(
            key(20), key(21), me, me, system,
            VaultTransactionCreateArgs(0u, 0u, VaultMessage.compile(key(22), listOf(sol(1))).encode(), null),
        ).toInstruction()
        for ((action, instruction) in listOf("token.unreadable" to unreadable, "squads.vault.notFound" to lostVault)) {
            val chain = Chain(mapOf(myUsdc to tokenState(10_000_000uL)), mapOf(myUsdc to tokenState(6_000_000uL)))
            val result = run(chain, tx(instruction, readableApprove))
            assertTrue(result.lines.any { it.action == action }, result.lines.toString())
            assertTrue(result.lines.none { it.level == Level.UNCHECKED }, result.lines.toString())
            assertEquals(listOf("sim.loss.only"), result.added(), action)
        }
    }

    @Test
    fun `missing balances silence the loss, not the powers`() {
        val before = drained(second to holding(unknownMint, 5uL))
        val chain = Chain(before.before, before.after + (second to holding(unknownMint, 1uL)))
        val result = run(chain, tx(touch(myUsdc, second, program = unknownProgram)))
        assertEquals(listOf("sim.balances.incomplete", "sim.approve.unlimited"), result.added())
    }

    /** A drain whose unknown mint takes a third call for its decimals, answered by [third]. */
    private fun thirdCall(third: () -> HttpReply): Pair<RpcTransport, ByteArray> {
        val drain = drained(me to wallet(2_000_000_000), second to holding(unknownMint, 5uL))
        val chain = Chain(drain.before, drain.after + (me to wallet(1_000_000_000)) + (second to holding(unknownMint, 1uL)))
        val calls = AtomicInteger()
        val transport = RpcTransport { url, body -> if (calls.incrementAndGet() == 3) third() else chain.post(url, body) }
        return transport to tx(sol(1), touch(myUsdc, second, program = unknownProgram))
    }

    @Test
    fun `what the simulation showed stays when the decimals cannot be had`() {
        val failures = mapOf<String, () -> HttpReply>(
            "429" to { HttpReply(429, "Too many requests") },
            "an exception" to { throw SocketTimeoutException("timeout") },
            "the time limit" to { Thread.sleep(5_000); HttpReply(500, "") },
        )
        for ((case, third) in failures) {
            val (transport, bytes) = thirdCall(third)
            val limit = if (case == "the time limit") 1_000L else 10_000L
            val result = runBlocking { OnlineExplainer("https://x", transport, limit).explainAndSimulate(bytes, me) }
            assertEquals(SimulationStatus.DONE, result.simulation, case)
            assertEquals(listOf("sim.balances.incomplete", "sim.approve.unlimited"), result.added(), case)
            assertEquals(listOf("SOL 2 1"), result.shown(), case)
            assertEquals(Level.DANGER, result.verdict, case)
        }
    }

    @Test
    fun `cancelling during the decimals call stays a cancellation`() {
        val entered = CountDownLatch(1)
        val (transport, bytes) = thirdCall { entered.countDown(); Thread.sleep(5_000); HttpReply(500, "") }
        var finished = false
        runBlocking {
            val job = launch(Dispatchers.Default) {
                OnlineExplainer("https://x", transport).explainAndSimulate(bytes, me)
                finished = true
            }
            entered.await()
            job.cancelAndJoin()
            assertTrue(job.isCancelled && !finished)
        }
    }

    @Test
    fun `a loss with nothing in return is pointed out, and nothing is when the transaction fails`() {
        val chain = Chain(mapOf(myUsdc to holding(usdc, 4_000_000uL)), mapOf(myUsdc to holding(usdc, 0uL)))
        val bytes = tx(touch(myUsdc, program = unknownProgram))
        assertEquals(listOf("sim.loss.only"), run(chain, bytes).added())
        val failed = Chain(chain.before, chain.after, err = "\"AccountNotFound\"")
        assertEquals(listOf("sim.failed.other"), run(failed, bytes).added())
    }

    @Test
    fun `executing a proposal that moves the vault's funds adds no noise`() {
        val vault = key(30)
        val vaultUsdc = key(31)
        val recipientUsdc = key(32)
        val execute = Squads.VaultTransactionExecute(key(20), key(21), key(22), me).toInstruction()
        val moved = listOf(vault, vaultUsdc, recipientUsdc).map { AccountMeta(it, false, true) }
        val bytes = tx(TransactionInstruction(execute.programId, execute.accounts + moved, execute.data))
        val chain = Chain(
            before = mapOf(
                me to wallet(2_000_000_000), vault to wallet(3_000_000_000),
                vaultUsdc to holding(usdc, 9_000_000uL, vault), recipientUsdc to holding(usdc, 0uL, other),
            ),
            after = mapOf(
                me to wallet(1_999_995_000), vault to wallet(1_000_000_000),
                vaultUsdc to holding(usdc, 0uL, vault), recipientUsdc to holding(usdc, 9_000_000uL, other),
            ),
        )
        val result = run(chain, bytes)
        assertTrue(result.lines.any { it.level == Level.UNCHECKED }, result.lines.toString())
        assertEquals(SimulationStatus.DONE, result.simulation)
        assertEquals(emptyList(), result.added())
    }

    private val theirWsol = key(34)
    private val syncWsol = TransactionInstruction(tokenProgram, listOf(AccountMeta(myWsol, false, true)), byteArrayOf(17))
    private fun payWsol(authority: SolanaPublicKey, amount: ULong) =
        TokenInstruction.TransferChecked(myWsol, wsol, theirWsol, authority, amount, 9u, emptyList()).toInstruction()

    @Test
    fun `paying more wrapped SOL than was just wrapped is not called a loss`() {
        val chain = Chain(
            mapOf(me to wallet(3_000_000_000), myWsol to tokenState(5_000_000_000uL, mint = wsol)),
            mapOf(me to wallet(2_000_000_000), myWsol to tokenState(3_000_000_000uL, mint = wsol)),
        )
        val result = run(chain, tx(sol(1_000_000_000, myWsol), syncWsol, payWsol(me, 3_000_000_000uL)))
        assertEquals(listOf("SOL 3 2", "wSOL 5 3"), result.shown())
        assertEquals(emptyList(), result.added())
    }

    @Test
    fun `opening an account or wrapping SOL next to a readable approve gives one line for the permission`() {
        val open = TokenInstruction.InitializeAccount3(second, usdc, me).toInstruction()
        for (extra in listOf(listOf(open), listOf(sol(1_000_000_000, myWsol), syncWsol))) {
            val result = run(approved(5_000_000uL), tx(*(extra + readableApprove).toTypedArray()))
            assertEquals(1, result.lines.count { it.action.endsWith("approve.limited") }, result.lines.toString())
            assertEquals(emptyList(), result.added())
        }
    }

    @Test
    fun `an old delegate taking what was just wrapped shows as a loss`() {
        val chain = Chain(
            mapOf(me to wallet(3_000_000_000), myWsol to tokenState(0uL, other, 1_000_000_000uL, mint = wsol)),
            mapOf(me to wallet(2_000_000_000), myWsol to tokenState(0uL, mint = wsol)),
        )
        val bytes = tx(sol(1_000_000_000, myWsol), syncWsol, byOther(payWsol(other, 1_000_000_000uL)))
        assertEquals(listOf("sim.loss.only"), run(chain, bytes).added())
    }
}
