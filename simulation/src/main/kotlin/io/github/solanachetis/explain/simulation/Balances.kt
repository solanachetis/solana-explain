package io.github.solanachetis.explain.simulation

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.BalanceChange
import io.github.solanachetis.explain.generated.token.accounts.Mint
import io.github.solanachetis.explain.generated.token.accounts.Token
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.KnownPrograms
import io.github.solanachetis.explain.guard.Phrase
import io.github.solanachetis.explain.rpc.AccountInfo
import java.math.BigDecimal
import java.math.BigInteger

// Account layouts of both token programs: https://github.com/solana-program/token-2022/tree/main/interface/src
// A longer Token-2022 account says what it is in the byte after the base token account size. A multisig (355 bytes)
// has no such byte, and no extended account is given its length.
private const val ACCOUNT_TYPE_AT = Token.SIZE
private const val ACCOUNT_TYPE_MINT = 1
private const val ACCOUNT_TYPE_ACCOUNT = 2
private const val MULTISIG_SIZE = 355
private const val STATE_AT = 108

// The extensions of a longer account follow its type, each one a type and a length (u16, little-endian) then the value,
// up to the end or to type 0. Layout and numbers:
// https://github.com/solana-program/token-2022/blob/23050008d15d60009e59f751df398b20ee801fa8/interface/src/extension/mod.rs
private const val EXTENSIONS_AT = ACCOUNT_TYPE_AT + 1
private const val INTEREST_BEARING = 10
private const val SCALED_UI_AMOUNT = 25
private const val LAST_KNOWN_EXTENSION = 28

/**
 * Whether the extensions of the mint data [data] leave its amounts to be shown as raw units and decimals. False for
 * those that multiply them (interest, scale), and when the list cannot be read to the end, as with a type added since.
 */
private fun showsPlainAmounts(data: ByteArray): Boolean {
    fun u16(at: Int) = (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
    var at = EXTENSIONS_AT
    while (data.size - at >= 2) {
        val type = u16(at)
        if (type == 0) return true
        if (type == INTEREST_BEARING || type == SCALED_UI_AMOUNT || type > LAST_KNOWN_EXTENSION) return false
        if (data.size - at < 4) return false
        at += 4 + u16(at + 2)
        if (at > data.size) return false
    }
    return true // at most one spare byte, or a mint without extensions
}

/** Whether [this] is, by its owner program and shape, a token account or mint ([baseSize], [type]) of a token program. */
private fun AccountInfo.hasShape(baseSize: Int, type: Int): Boolean {
    if (lamports == 0L) return false
    return when (owner.base58()) {
        KnownPrograms.TOKEN_PROGRAM -> data.size == baseSize
        KnownPrograms.TOKEN_2022_PROGRAM -> data.size == baseSize ||
            data.size > ACCOUNT_TYPE_AT && data.size != MULTISIG_SIZE && data[ACCOUNT_TYPE_AT].toInt() == type
        else -> false
    }
}

/** Whether [account] is a mint of a token program. */
internal fun isMint(account: AccountInfo): Boolean = account.hasShape(Mint.SIZE, ACCOUNT_TYPE_MINT)

/** Whether [account], a mint by its shape, is not initialized yet: it says nothing about the mint it will become. */
internal fun isUninitializedMint(account: AccountInfo): Boolean =
    runCatching { Mint.decode(account.data) }.getOrNull()?.isInitialized == false

/**
 * The decimals written in [account], or null if it is not an initialized mint, or if its amounts are not shown with its
 * decimals alone.
 */
internal fun mintDecimals(account: AccountInfo?): Int? {
    if (account == null || !isMint(account) || !showsPlainAmounts(account.data)) return null
    val mint = runCatching { Mint.decode(account.data) }.getOrNull() ?: return null
    return if (mint.isInitialized) mint.decimals.toInt() else null
}

/**
 * [account] decoded, if it is by its owner program, shape and state an initialized token account. A failure when it
 * looks like one but cannot be decoded.
 */
internal fun tokenAccount(account: AccountInfo?): Result<Token>? {
    if (account == null || !account.hasShape(Token.SIZE, ACCOUNT_TYPE_ACCOUNT)) return null
    if (account.data[STATE_AT].toInt() == 0) return null // not initialized
    return runCatching { Token.decode(account.data) }
}

/** What [wallet] holds in one token account: nothing when [account] is not one of its token accounts. */
private class Holding(val mint: SolanaPublicKey?, val amount: BigInteger, val unreadable: Boolean = false) {
    companion object {
        val NONE = Holding(null, BigInteger.ZERO)

        fun of(account: AccountInfo?, wallet: SolanaPublicKey): Holding {
            val decoded = tokenAccount(account) ?: return NONE
            val token = decoded.getOrNull() ?: return Holding(null, BigInteger.ZERO, unreadable = true)
            if (!token.owner.bytes.contentEquals(wallet.bytes)) return NONE
            return Holding(token.mint, BigInteger(token.amount.toString()))
        }
    }
}

/** How much [wallet] holds of each mint, before and after. */
internal class TokenTotals(val mint: SolanaPublicKey, var before: BigInteger, var after: BigInteger)

/**
 * The mints of which [wallet] would hold another amount, from the states of the same accounts before and after. Null if
 * an account could not be decoded: any total could then be wrong.
 */
internal fun tokenChanges(wallet: SolanaPublicKey, before: List<AccountInfo?>, after: List<AccountInfo?>): List<TokenTotals>? {
    val totals = LinkedHashMap<String, TokenTotals>()
    for ((states, isAfter) in listOf(before to false, after to true)) {
        for (state in states) {
            val holding = Holding.of(state, wallet)
            if (holding.unreadable) return null
            val mint = holding.mint ?: continue
            val total = totals.getOrPut(mint.base58()) { TokenTotals(mint, BigInteger.ZERO, BigInteger.ZERO) }
            if (isAfter) total.after += holding.amount else total.before += holding.amount
        }
    }
    return totals.values.filter { it.before != it.after }
}

/** [units] moved [decimals] places, without useless zeros. */
internal fun amount(units: BigInteger, decimals: Int): BigDecimal {
    if (units.signum() == 0) return BigDecimal.ZERO // before Java 8, stripTrailingZeros leaves a zero as it is
    val value = BigDecimal(units, decimals).stripTrailingZeros()
    return if (value.scale() < 0) value.setScale(0) else value
}

/** The change of the wallet's SOL, or null if there is none. */
internal fun solChange(before: AccountInfo?, after: AccountInfo?): BalanceChange? {
    val from = before?.lamports ?: 0L
    val to = after?.lamports ?: 0L
    if (from == to) return null
    return BalanceChange(null, "SOL", amount(BigInteger.valueOf(from), 9), amount(BigInteger.valueOf(to), 9))
}

/** A name only for a known mint; anything else must not look like a name. */
internal fun tokenChange(totals: TokenTotals, decimals: Int, texts: GuardTexts): BalanceChange = BalanceChange(
    totals.mint, Phrase.tokenName(texts, totals.mint).text, amount(totals.before, decimals), amount(totals.after, decimals),
)
