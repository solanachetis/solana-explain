package io.github.solanachetis.explain.simulation

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.BalanceChange
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.Line
import io.github.solanachetis.explain.Source
import io.github.solanachetis.explain.generated.token.accounts.Token
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.KnownPrograms
import io.github.solanachetis.explain.guard.KnownTokens
import io.github.solanachetis.explain.guard.Phrase
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.rpc.AccountInfo
import java.math.BigDecimal
import java.math.BigInteger

// 0.01 SOL: a change this small is what fees and the rent of an account take or give back.
private val SMALL_SOL_CHANGE = BigDecimal("0.01")

// A nonce account: the version (0 or 1) and the state (1 = initialized), both u32, then the authority, the stored
// blockhash and the fee per signature.
// https://github.com/anza-xyz/solana-sdk/blob/master/nonce/src/versions.rs
// https://github.com/anza-xyz/solana-sdk/blob/master/nonce/src/state.rs
private const val NONCE_SIZE = 80
private const val NONCE_STATE_AT = 4
private const val NONCE_AUTHORITY_AT = 8

/**
 * What the states of the same accounts [before] and [after] the transaction (keyed by address) show about [wallet]:
 * powers over its accounts that someone else gets, and funds lost with nothing notable coming back. They only add to
 * what is said: an empty list does not mean nothing is wrong.
 *
 * [tellLosses]: whether to say that funds only go out. Never when some of [balances] are missing.
 * [said]: the lines of the reading that a finding may repeat, which is then left out, in reading order. Empty when the
 * reading leaves anything unknown: what it told may since have been undone, or be about another account that looks the
 * same.
 */
internal fun stateFindings(
    wallet: SolanaPublicKey,
    before: Map<String, AccountInfo?>,
    after: Map<String, AccountInfo?>,
    balances: List<BalanceChange>,
    tellLosses: Boolean,
    said: List<Line>,
    texts: GuardTexts,
): List<Line> {
    val lines = ArrayList<Line>()
    fun say(level: Level, key: String, vararg values: Any) {
        val finding = Phrase.of(texts, key, *values)
        if (said.tell(level, key, finding.addresses)) return
        lines += Line(
            level, finding.text, -1, key, values.map { it.toString() }, Source.SIMULATION, addresses = finding.addresses,
        )
    }
    for (address in before.keys + after.keys) {
        // An account without lamports no longer exists.
        val was = before[address]?.takeIf { it.lamports != 0L }
        val now = after[address]?.takeIf { it.lamports != 0L } ?: continue
        if (address == wallet.base58()) {
            walletFindings(wallet, was, now, texts, ::say)
        } else {
            tokenAccountFindings(wallet, address, was, now, texts, ::say)
        }
    }
    if (tellLosses && onlyLosses(balances)) say(Level.WARNING, "sim.loss.only")
    return lines
}

/**
 * Whether one of these lines of the reading already tells the finding [key], which shows the addresses [found]: the same
 * kind of power, over the same account, for the same receiver, at [level] or above. A line about a vault never tells it.
 * Only an unlimited approve tells that a delegate may spend all of the balance: an amount does not say how much there is.
 */
private fun List<Line>.tell(level: Level, key: String, found: List<SolanaPublicKey>): Boolean {
    val lines = filter { it.source == Source.READ && !it.inVault }
    // The receiver and the account are the first and the last address of these sentences, whether or not the token is
    // named between them.
    fun Line.sameEnds() = addresses.size > 1 && addresses.first() == found.first() && addresses.last() == found.last()
    // An approve replaces the one before it: of the amounts, only the last one still counts.
    val lastApprove = lines.lastOrNull { it.action in APPROVES && it.sameEnds() }
    return lines.any { line ->
        line.level >= level && when (key) {
            "sim.approve.unlimited", "sim.approve.all" -> line.action == "approve.unlimited" && line.sameEnds()
            // An approve that does not name its token says base units, that is neither how much nor of what.
            "sim.approve.limited" ->
                line.action == "approve.unlimited" && line.sameEnds() ||
                    line === lastApprove && line.action == "approve.limited" && line.addresses == found
            "sim.owner.changed" -> line.action == "auth.owner.given" && line.sameEnds()
            // Here the token comes last.
            "sim.close.given" -> line.action == "auth.close.given" && line.addresses == found.take(2)
            "sim.assign" -> line.action == "assign.mine" && line.addresses == found
            else -> false
        }
    }
}

private val APPROVES = setOf("approve.limited", "approve.unlimited")

private fun walletFindings(
    wallet: SolanaPublicKey,
    before: AccountInfo?,
    after: AccountInfo,
    texts: GuardTexts,
    say: (Level, String, Array<out Any>) -> Unit,
) {
    if (after.owner.base58() != KnownPrograms.SYSTEM_PROGRAM) {
        if (after.owner != before?.owner) say(Level.DANGER, "sim.assign", arrayOf(Phrase.short(texts, after.owner)))
        return
    }
    // The System program sends nothing from an account that holds data, and anyone can turn 80 reserved bytes into a
    // nonce account of theirs, without a signature, then withdraw everything:
    // https://github.com/anza-xyz/agave/blob/master/programs/system/src/system_processor.rs
    // https://github.com/anza-xyz/agave/blob/master/programs/system/src/system_instruction.rs
    if (after.data.isEmpty() || after.data.contentEquals(before?.data)) return
    val authority = nonceAuthority(after)
    val had = before?.let(::nonceAuthority)
    when {
        // Only the stored blockhash of the same nonce account moved.
        authority != null && authority.bytes.contentEquals(had?.bytes) -> Unit
        authority != null && !authority.bytes.contentEquals(wallet.bytes) ->
            say(Level.DANGER, "sim.nonce", arrayOf(Phrase.short(texts, authority)))
        else -> say(Level.DANGER, "sim.wallet.data", arrayOf())
    }
}

/** Who controls [account], if it is an initialized nonce account of the System program. */
private fun nonceAuthority(account: AccountInfo): SolanaPublicKey? {
    val data = account.data
    if (account.owner.base58() != KnownPrograms.SYSTEM_PROGRAM || data.size != NONCE_SIZE) return null
    fun u32(at: Int) = (0..3).fold(0) { value, i -> value or ((data[at + i].toInt() and 0xFF) shl (8 * i)) }
    if (u32(0) !in 0..1 || u32(NONCE_STATE_AT) != 1) return null
    return SolanaPublicKey(data.copyOfRange(NONCE_AUTHORITY_AT, NONCE_AUTHORITY_AT + 32))
}

private fun tokenAccountFindings(
    wallet: SolanaPublicKey,
    address: String,
    before: AccountInfo?,
    after: AccountInfo,
    texts: GuardTexts,
    say: (Level, String, Array<out Any>) -> Unit,
) {
    fun SolanaPublicKey.isWallet() = bytes.contentEquals(wallet.bytes)
    fun short(key: SolanaPublicKey) = Phrase.short(texts, key)
    fun add(level: Level, key: String, vararg values: Any) = say(level, key, values)

    val account = short(SolanaPublicKey.from(address))
    // The account as it was, if it was one of the wallet's.
    val mine = tokenAccount(before)?.getOrNull()?.takeIf { it.owner.isWallet() }
    if (mine != null && after.owner.base58() != before?.owner?.base58()) {
        // An empty account of the System program is what is left of a closed one that was sent some SOL.
        val closed = after.owner.base58() == KnownPrograms.SYSTEM_PROGRAM && after.data.isEmpty()
        if (!closed) {
            add(Level.DANGER, "sim.assign.account", account, short(after.owner), Phrase.tokenName(texts, mine.mint))
        }
        return
    }
    val now = tokenAccount(after)?.getOrNull() ?: return
    val token = Phrase.tokenName(texts, now.mint)
    if (!now.owner.isWallet()) {
        if (mine != null) add(Level.DANGER, "sim.owner.changed", account, short(now.owner), token)
        return
    }
    // A permission that was already there, and no larger, is not the doing of this transaction.
    // A delegate allowed nothing can spend nothing.
    val delegate = now.delegate?.takeUnless { it.isWallet() || now.delegatedAmount == 0uL }
    if (delegate != null) {
        val had = mine?.delegate?.bytes.contentEquals(delegate.bytes) && now.delegatedAmount <= mine!!.delegatedAmount
        val who = short(delegate)
        when {
            had -> Unit
            now.delegatedAmount >= TransactionGuard.UNLIMITED ->
                add(Level.DANGER, "sim.approve.unlimited", who, account, token)
            // "up to 1 base units" would not say that this is the whole of an NFT.
            now.amount > 0uL && now.delegatedAmount >= now.amount ->
                add(Level.WARNING, "sim.approve.all", who, allowance(now, texts), account)
            else -> add(Level.WARNING, "sim.approve.limited", who, allowance(now, texts), account)
        }
    }
    val closer = now.closeAuthority?.takeUnless { it.isWallet() }
    if (closer != null && !mine?.closeAuthority?.bytes.contentEquals(closer.bytes)) {
        // Closing an account of wrapped SOL gives away the SOL in it, not only its rent.
        if (now.isNative != null) add(Level.DANGER, "sim.close.given.wsol", short(closer), account, token)
        else add(Level.WARNING, "sim.close.given", short(closer), account, token)
    }
}

/** What the delegate of [token] may spend: with its unit for a known mint, in base units otherwise. */
private fun allowance(token: Token, texts: GuardTexts): Phrase {
    val symbol = KnownTokens.symbol(token.mint)
        ?: return Phrase.of(texts, "units.base.token", token.delegatedAmount, Phrase.short(texts, token.mint))
    val units = BigInteger(token.delegatedAmount.toString())
    val number = amount(units, KnownTokens.decimals(token.mint)!!).toPlainString()
    val shown = if (texts.lang.lowercase().startsWith("fr")) number.replace('.', ',') else number
    return Phrase("$shown $symbol", listOf(token.mint))
}

/**
 * Whether at least one balance goes down and none goes up, leaving aside small changes of SOL.
 * A worthless token coming back silences this, since it looks the same as a swap for an unrecognized token, and so
 * does the smallest amount of a known one.
 */
private fun onlyLosses(balances: List<BalanceChange>): Boolean {
    val changes = balances.filter {
        val change = it.after - it.before
        change.signum() != 0 && !(it.mint == null && change.abs() <= SMALL_SOL_CHANGE)
    }
    return changes.isNotEmpty() && changes.all { it.after < it.before }
}
