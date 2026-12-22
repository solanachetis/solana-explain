package io.github.solanachetis.explain.simulation

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.BalanceChange
import io.github.solanachetis.explain.Explanation
import io.github.solanachetis.explain.Language
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.Line
import io.github.solanachetis.explain.SimulationStatus
import io.github.solanachetis.explain.Source
import io.github.solanachetis.explain.TransactionExplainer
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.KnownPrograms
import io.github.solanachetis.explain.guard.KnownTokens
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.read.ReadTransaction
import io.github.solanachetis.explain.read.TransactionReader
import io.github.solanachetis.explain.rpc.AccountInfo
import io.github.solanachetis.explain.rpc.HttpTransport
import io.github.solanachetis.explain.rpc.RpcTransport
import io.github.solanachetis.explain.rpc.SimulationReply
import io.github.solanachetis.explain.rpc.SolanaRpc
import io.github.solanachetis.explain.rpc.TIME_LIMIT_MILLIS
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

// What one call for several accounts takes; a transaction the network runs locks fewer accounts than this.
private const val MAX_WATCHED = 100

/**
 * Explains a transaction with the help of an RPC server: it fills in the addresses of lookup tables, then simulates the
 * transaction to tell how the wallet's balances would change, or that it would fail. It only reads: nothing is signed
 * or sent.
 *
 * **What it shows is only as honest as the server at [rpcUrl].** That server provides the content of the lookup tables,
 * which decides names and addresses, and the whole simulation. A dishonest one can show false balances, hide a loss or
 * claim a failure. Use a server you trust.
 *
 * **Even with an honest server, a simulation is a trial, not a promise.** A hostile program can tell that it is being
 * simulated, behave well then, and do something else once the transaction is sent. The lines found by reading
 * ([io.github.solanachetis.explain.Source.READ]) do not have this limit.
 *
 * The balances before and the simulation are two separate requests, so a transaction that lands in between can show up
 * as a change made by this one.
 *
 * Confidential balances of Token-2022 are encrypted: they cannot be seen, and a change of them is not shown.
 */
public class OnlineExplainer(rpcUrl: String, transport: RpcTransport = HttpTransport) {
    internal constructor(rpcUrl: String, transport: RpcTransport, timeLimitMillis: Long) : this(rpcUrl, transport) {
        this.timeLimitMillis = timeLimitMillis
    }

    private var timeLimitMillis = TIME_LIMIT_MILLIS
    private val rpc = SolanaRpc(rpcUrl, transport)

    /**
     * Explains [transaction], a whole transaction that a dapp asks [wallet] to sign, from the side of [wallet]: a
     * WARNING line says so if the transaction does not need its signature. Never throws, except to stay
     * cancelled: whatever goes wrong with the server, the lines found by reading are returned and `simulation` is
     * [SimulationStatus.UNAVAILABLE]. v1 transactions are not simulated.
     *
     * `simulation` [SimulationStatus.DONE] means the server answered: with balances, or with a line saying the
     * transaction would fail, then without any. A "sim.balances.incomplete" line means some balances are missing, among
     * them those of tokens whose mint changes how amounts are shown (interest bearing or scaled).
     *
     * Lines starting with "sim." also tell what the simulated accounts show: a permission or an ownership that someone
     * else gets and the reading did not say, or not as fully, for instance that a permission covers the whole balance (all
     * of them, when the reading leaves anything unknown). When the reading may leave a loss untold, they say when funds
     * only go out. Their absence does not mean there is nothing of the kind.
     *
     * It answers within about 10 s in all, whatever the server does. Once the simulation has answered, what it showed is
     * kept: a failure or the time limit while asking for the decimals of a token leaves that balance out and says so.
     * Before that, a failure or the time limit gives the lines known by then and
     * [SimulationStatus.UNAVAILABLE]. A cancellation takes effect at once. In both cases the request in progress is
     * abandoned and ends by the transport's own timeout.
     */
    public suspend fun explainAndSimulate(
        transaction: ByteArray,
        wallet: SolanaPublicKey,
        language: Language = Language.EN,
        texts: GuardTexts = language.texts,
    ): Explanation {
        // What is read and what is simulated are this one copy, whatever the caller does with its array meanwhile.
        val bytes = transaction.copyOf()
        // Waiting is done off the IO threads, so that blocked requests can never delay the time limit itself.
        return withContext(Dispatchers.Default) {
            // The best answer known so far, for when the whole one does not come.
            val reading = AtomicReference(TransactionExplainer.explain(bytes, wallet, language, texts))
            // Not a child of the caller: a blocked request must not hold it, on a cancellation or past the limit.
            val online = CoroutineScope(Dispatchers.IO).async { online(bytes, wallet, texts, reading) }
            try {
                withTimeoutOrNull(timeLimitMillis) { online.await() }
                    ?: fallback(reading)
            } finally {
                online.cancel()
            }
        }
    }

    /** Everything that needs the server. [reading] is updated when a better answer is known. */
    private suspend fun online(
        bytes: ByteArray,
        wallet: SolanaPublicKey,
        texts: GuardTexts,
        reading: AtomicReference<Explanation>,
    ): Explanation = try {
        var read = TransactionReader.read(bytes)
        if (read.lookups.isNotEmpty()) {
            read = TransactionReader.read(bytes, tables(read))
            reading.set(TransactionExplainer.explain(read, wallet, texts))
        }
        // An account that stays unknown cannot be watched: the balances would be partial without saying so.
        val watched = if (read.version == "v1" || read.usesLookupTables) null else watched(read, wallet)
        if (watched == null || watched.size > MAX_WATCHED) {
            fallback(reading)
        } else {
            simulate(bytes, read, wallet, watched, reading, texts)
        }
    } catch (e: Throwable) { // unreadable bytes, no network, a server or transport that misbehaves: the reading stands
        // Errors too, which a reply can provoke. Only the cancellation of this work goes on: a CancellationException
        // from inside a transport, while the work is still wanted, is a failure like any other.
        coroutineContext.ensureActive()
        fallback(reading)
    }

    /** A blocking request, whose thread is interrupted if it is abandoned. */
    private suspend fun <T> request(call: () -> T): T = runInterruptible { call() }

    private suspend fun tables(read: ReadTransaction): Map<String, List<SolanaPublicKey>> {
        val tables = HashMap<String, List<SolanaPublicKey>>()
        for (table in read.lookups.map { it.table }.distinctBy { it.base58() }) {
            request { rpc.addressLookupTable(table) }?.let { tables[table.base58()] = it }
        }
        return tables
    }

    /**
     * The accounts whose balance could change: the writable ones, the fee payer first, and the wallet if the transaction
     * names it. All are accounts of the transaction, each once: the server refuses a longer list.
     */
    private fun watched(read: ReadTransaction, wallet: SolanaPublicKey): List<SolanaPublicKey> {
        val metas = read.instructions.flatMap { it.accounts }
        val named = metas.filter { it.isWritable || it.publicKey.bytes.contentEquals(wallet.bytes) }.map { it.publicKey }
        return (listOf(read.feePayer) + named).distinctBy { it.base58() }
    }

    private suspend fun simulate(
        bytes: ByteArray,
        read: ReadTransaction,
        wallet: SolanaPublicKey,
        watched: List<SolanaPublicKey>,
        reading: AtomicReference<Explanation>,
        texts: GuardTexts,
    ): Explanation {
        val offline = reading.get()
        val before = request { rpc.multipleAccounts(watched) }
        val reply = request { rpc.simulate(bytes, watched) }
        if (reply.error != null) {
            val line = failure(reply, read, texts)
            return offline.copy(lines = offline.lines + line, simulation = SimulationStatus.DONE)
        }
        val changes = tokenChanges(wallet, before, reply.accounts)
        val mints = changes.orEmpty().map { it.mint }
        val decimals = knownDecimals(mints, watched, before, reply.accounts)

        /** What the simulation shows, with the balances of the mints whose decimals are known. */
        fun shown(): Explanation {
            val balances = ArrayList<BalanceChange>()
            val mine = watched.indexOfFirst { it.bytes.contentEquals(wallet.bytes) }
            if (mine >= 0) solChange(before[mine], reply.accounts[mine])?.let { balances += it }
            var incomplete = changes == null
            for (change in changes.orEmpty()) {
                val places = decimals.found[change.mint.base58()]
                if (places == null) incomplete = true else balances += tokenChange(change, places, texts)
            }
            val lines = offline.lines.toMutableList()
            if (incomplete) lines += line(Level.UNCHECKED, "sim.balances.incomplete", -1, texts)
            val addresses = watched.map { it.base58() }
            val states = addresses.zip(before).toMap()
            val after = addresses.zip(reply.accounts).toMap()
            val unread = offline.lines.any(::leavesUnknown)
            val silent = silentTokenInstructions(read, wallet)
            lines += stateFindings(
                wallet, states, after, balances,
                tellLosses = !incomplete && (unread || silent.any { canTouchMine(it, wallet, states, after) }),
                // What a Squads instruction would have done is for later: it does not stand for what this one does.
                said = if (unread || silent.isNotEmpty()) emptyList() else offline.lines.filter {
                    read.instructions.getOrNull(it.instruction)?.programId?.base58() != KnownPrograms.SQUADS_PROGRAM
                },
                texts = texts,
            )
            return offline.copy(lines = lines, balances = balances, simulation = SimulationStatus.DONE)
        }

        if (decimals.missing.isNotEmpty()) {
            // Kept should the last call fail or take too long: what the simulation showed is not lost with it.
            reading.set(shown())
            for ((mint, account) in decimals.missing.zip(request { rpc.multipleAccounts(decimals.missing) })) {
                mintDecimals(account)?.let { decimals.found[mint.base58()] = it }
            }
        }
        return shown()
    }

    /**
     * Whether [line], found by reading, says that something could not be checked, read, found or recognized, or that it
     * was read for a wallet that does not sign.
     */
    private fun leavesUnknown(line: Line) = line.level == Level.UNCHECKED || line.action.endsWith(".unreadable") ||
        line.action in setOf("squads.vault.notFound", "nothing.recognized", "wallet.notSigner")

    /** The instructions of a token program of which all or a part got no line. */
    private fun silentTokenInstructions(read: ReadTransaction, wallet: SolanaPublicKey) = read.instructions.filter {
        it.programId.base58() in TOKEN_PROGRAMS && TransactionGuard.leavesSilent(it, wallet)
    }

    /** Whether [instruction] can write to a token account that is the wallet's, before or after. */
    private fun canTouchMine(
        instruction: TransactionInstruction,
        wallet: SolanaPublicKey,
        before: Map<String, AccountInfo?>,
        after: Map<String, AccountInfo?>,
    ): Boolean {
        fun mine(state: AccountInfo?) = tokenAccount(state)?.getOrNull()?.owner?.bytes.contentEquals(wallet.bytes)
        return instruction.accounts.any { meta ->
            val address = meta.publicKey.base58()
            meta.isWritable && (mine(before[address]) || mine(after[address]))
        }
    }

    /** The answer when the rest does not come: what the simulation showed if it answered, else the reading. */
    private fun fallback(known: AtomicReference<Explanation>): Explanation {
        val best = known.get()
        return if (best.simulation == SimulationStatus.DONE) best else best.copy(simulation = SimulationStatus.UNAVAILABLE)
    }

    /** The decimals [found] without asking the server, and the mints it has to be asked about. */
    private class Decimals(val found: MutableMap<String, Int>, val missing: List<SolanaPublicKey>)

    /** The decimals of each of [mints] that are known: those of a known token, else those its mint account holds. */
    private fun knownDecimals(
        mints: List<SolanaPublicKey>,
        watched: List<SolanaPublicKey>,
        before: List<AccountInfo?>,
        after: List<AccountInfo?>,
    ): Decimals {
        val found = HashMap<String, Int>()
        val missing = ArrayList<SolanaPublicKey>()
        for (mint in mints) {
            val known = KnownTokens.decimals(mint)
            // A mint the transaction creates, changes or closes is among the watched accounts.
            val i = watched.indexOfFirst { it.bytes.contentEquals(mint.bytes) }
            val states = if (i < 0) emptyList() else {
                listOfNotNull(before[i], after[i]).filter { isMint(it) && !isUninitializedMint(it) }
            }
            when {
                known != null -> found[mint.base58()] = known
                // Both states must give the same decimals: a doubt about either one leaves them unknown.
                states.isNotEmpty() -> states.map(::mintDecimals).distinct().singleOrNull()?.let { found[mint.base58()] = it }
                else -> missing += mint
            }
        }
        return Decimals(found, missing)
    }

    /** The line for a transaction that would fail: for lack of funds when the error says so, or without a reason. */
    private fun failure(reply: SimulationReply, read: ReadTransaction, texts: GuardTexts): Line {
        val error = reply.error.orEmpty()
        val json = runCatching { Json.parseToJsonElement(error) }.getOrNull()
        val parts = (json as? JsonObject)?.get("InstructionError") as? JsonArray
        val index = (parts?.getOrNull(0) as? JsonPrimitive)?.intOrNull?.takeIf { it in read.instructions.indices }
        val custom = ((parts?.getOrNull(1) as? JsonObject)?.get("Custom") as? JsonPrimitive)?.intOrNull
        // Code 1 means "not enough" for these programs only: ResultWithNegativeLamports and InsufficientFunds.
        // https://github.com/anza-xyz/solana-sdk/blob/master/system-interface/src/error.rs
        // https://github.com/solana-program/token/blob/main/interface/src/error.rs
        val program = index?.let { read.instructions[it].programId.base58() }
        val noFunds = "InsufficientFunds" in error || custom == 1 && program in FUNDS_PROGRAMS
        return line(Level.WARNING, if (noFunds) "sim.failed.funds" else "sim.failed.other", index ?: -1, texts)
    }

    private fun line(level: Level, key: String, instruction: Int, texts: GuardTexts) =
        Line(level, texts.t(key), instruction, key, emptyList(), Source.SIMULATION)

    private companion object {
        val TOKEN_PROGRAMS = setOf(KnownPrograms.TOKEN_PROGRAM, KnownPrograms.TOKEN_2022_PROGRAM)
        val FUNDS_PROGRAMS = setOf(
            KnownPrograms.SYSTEM_PROGRAM, KnownPrograms.TOKEN_PROGRAM, KnownPrograms.TOKEN_2022_PROGRAM,
        )
    }
}
