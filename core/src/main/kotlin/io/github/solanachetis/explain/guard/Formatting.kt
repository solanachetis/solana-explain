// How findings are collected, and how addresses, amounts and attacker-written text are shown.
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.InternalExplainApi
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.squads.VaultMessage
import java.math.BigDecimal

private const val MEMO_MAX_CHARACTERS = 100
// Would close the quotes a memo is shown between.
private const val QUOTES = "\"«»“”„‟＂″ˮ〝〞❝❞"
// Accents piled on one character spill over the lines around it; no language needs more than this.
private const val MAX_MARKS_IN_A_ROW = 2
// Characters that show nothing but are not classed as controls or formats.
private val INVISIBLE = listOf(
    0x034F..0x034F, 0x115F..0x1160, 0x17B4..0x17B5, 0x180B..0x180F, 0x2800..0x2800, 0x3164..0x3164,
    0xFE00..0xFE0F, 0xFFA0..0xFFA0, 0xE0000..0xE0FFF,
)

/** What goes into a sentence, or a part of one: its [text], and the full [addresses] behind what it shows, in order. */
@InternalExplainApi
public class Phrase(public val text: String, public val addresses: List<SolanaPublicKey> = emptyList()) {
    override fun toString(): String = text

    public companion object {
        /** The sentence [key] with its placeholders replaced by [args], some of which can be [Phrase]s. */
        public fun of(texts: GuardTexts, key: String, vararg args: Any?): Phrase = texts.phrase(key, *args)

        /** [address], shortened. */
        public fun short(texts: GuardTexts, address: SolanaPublicKey): Phrase = texts.short(address)

        /** The name of the token [mint], or its shortened address if it is not a known one. */
        public fun tokenName(texts: GuardTexts, mint: SolanaPublicKey): Phrase = texts.tokenName(mint)
    }
}

internal fun GuardTexts.phrase(key: String, vararg args: Any?): Phrase =
    Phrase(t(key, *args), GuardTexts.order(key).flatMap { (args.getOrNull(it) as? Phrase)?.addresses.orEmpty() })

internal fun GuardTexts.short(key: SolanaPublicKey): Phrase = Phrase(
    if (key.same(VaultMessage.FROM_LOOKUP_TABLE)) t("lookup.address") else key.base58().let { "${it.take(4)}…${it.takeLast(4)}" },
    listOf(key),
)

private fun GuardTexts.tokenName(mint: SolanaPublicKey): Phrase =
    KnownTokens.symbol(mint)?.let { Phrase(it, listOf(mint)) } ?: phrase("token.unrecognized", mintLabel(mint))

// Goes between parentheses in the sentences: the lookup table placeholder brings its own.
private fun GuardTexts.mintLabel(mint: SolanaPublicKey): Phrase =
    short(mint).let { Phrase(it.text.removeSurrounding("(", ")"), it.addresses) }

/**
 * Where the findings about one instruction go: [index] in the transaction, [depth] of vault proposals. [asWallet]:
 * the instruction of a proposal is read from the side of the user's own wallet, not the vault's; [walletNamed]: and
 * the instruction names that wallet. [meListed]: a table account may be "me", which the whole instruction lists.
 */
internal class Findings(
    private val tx: GuardTexts, val index: Int, val depth: Int, asWallet: Boolean = false, meListed: Boolean = false,
    walletNamed: Boolean = true,
) {
    /** Whether the sentences are about the vault; if not, they speak to the user. */
    val inVault = depth > 0 && !asWallet

    // Read for the user's wallet, but the instruction does not name it: the sentence must not say it is its doing.
    private val notMine = depth > 0 && asWallet && !walletNamed

    // A proposal can load a second copy of a signer from a lookup table and name that copy: on chain both are one
    // account that signs, but here the copy has no address. Outside proposals the runtime refuses such a duplicate.
    private val tableMayBeMe = depth > 0 && meListed

    /**
     * Whether [key] is [me], for the questions that decide on a danger (authority, owner, signer, seed base, funder,
     * the account being assigned or allocated): an address from a table may then be me. A question that decides
     * something is harmless (the destination or new owner is me) compares the addresses only.
     */
    fun isMe(key: SolanaPublicKey, me: SolanaPublicKey) =
        key.same(me) || tableMayBeMe && key.same(VaultMessage.FROM_LOOKUP_TABLE)

    /** Whether [key] can be [account] on chain: in a proposal, one of them can be the copy from a table. */
    fun canBe(key: SolanaPublicKey, account: SolanaPublicKey) = key.same(account) ||
        depth > 0 && (key.same(VaultMessage.FROM_LOOKUP_TABLE) || account.same(VaultMessage.FROM_LOOKUP_TABLE))

    /** The permission of [me] is used: as owner or authority, or as a signer of a multisig that is. */
    fun signs(me: SolanaPublicKey, authority: SolanaPublicKey, signers: List<SolanaPublicKey>) =
        isMe(authority, me) || signers.any { isMe(it, me) }

    val alerts = ArrayList<Alert>()
    private val prefix = when {
        depth == 0 -> ""
        notMine -> tx.t("squads.proposal.prefix")
        asWallet -> tx.t("squads.wallet.prefix")
        else -> tx.t("squads.vault.prefix")
    }

    /**
     * [action] differs from [key] when [key] is a variant wording of the same finding. Inside a vault proposal,
     * "[key].vault" is said instead when it exists: the funds and accounts are the vault's, not the user's.
     */
    fun say(level: Level, key: String, vararg args: Any?, action: String = key) {
        val said = tx.phrase(if (inVault && "$key.vault" in tx.keys) "$key.vault" else key, *args)
        alerts += Alert(level, prefix + said, index, action, args.map { it.toString() }, inVault = inVault || notMine, said.addresses)
    }

    /** About the proposal itself or the user's own wallet, not about what the vault would do: said without the prefix. */
    fun sayAboutProposal(level: Level, key: String) {
        alerts += Alert(level, tx.t(key), index, key, emptyList())
    }
}

/**
 * Text written by whoever built the transaction, made fit to be shown: nothing that breaks the line, hides,
 * reorders or closes the quotes around it, and no longer than [MEMO_MAX_CHARACTERS].
 */
internal fun Run.clean(text: String): String {
    val out = StringBuilder()
    var i = 0
    var length = 0
    var space = false
    var marks = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        i += Character.charCount(c)
        if (isBlankOrHidden(c)) {
            space = length > 0
            continue
        }
        marks = if (isCombiningMark(c)) marks + 1 else 0
        if (marks > MAX_MARKS_IN_A_ROW) continue
        val needed = if (space) 2 else 1
        if (length + needed > MEMO_MAX_CHARACTERS) return out.append('…').toString()
        if (space) out.append(' ')
        space = false
        length += needed
        if (c < 0x10000 && c.toChar() in QUOTES) out.append('\'') else out.appendCodePoint(c)
    }
    return out.toString()
}

private fun isCombiningMark(c: Int) = when (Character.getType(c).toByte()) {
    Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK -> true
    else -> false
}

internal fun Run.isBlankOrHidden(c: Int) = Character.isWhitespace(c) || Character.isSpaceChar(c) ||
    when (Character.getType(c).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE, Character.UNASSIGNED -> true
        else -> false
    } || INVISIBLE.any { c in it }

internal fun Run.short(k: SolanaPublicKey) = tx.short(k)

/** The wallet at [key] where a sentence would show its address: "YOU", or the vault in a sentence about a vault. */
internal fun Run.you(key: SolanaPublicKey, out: Findings) = Phrase(tx.t(if (out.inVault) "who.vault" else "who.you"), listOf(key))

internal fun Run.who(key: SolanaPublicKey, me: SolanaPublicKey, out: Findings) = if (key.same(me)) you(key, out) else short(key)

internal fun Run.units(amount: ULong, decimals: Int?): String =
    if (decimals == null) tx.t("units.base", amount) else number(amount, decimals)

/** An amount of the token [mint]: by name if it is a known one, by its shortened address otherwise. */
internal fun Run.tokens(amount: ULong, mint: SolanaPublicKey, decimals: Int): Phrase {
    val symbol = KnownTokens.symbol(mint) ?: return tx.phrase("units.token", number(amount, decimals), mintLabel(mint))
    // The decimals of the known mint, not those the instruction claims: a wrong claim would change the amount.
    return Phrase("${number(amount, KnownTokens.decimals(mint)!!)} $symbol", listOf(mint))
}

internal fun Run.sol(lamports: ULong) = tx.phrase("units.sol", number(lamports, 9))

internal fun Run.tokenName(mint: SolanaPublicKey) = tx.tokenName(mint)

internal fun Run.mintLabel(mint: SolanaPublicKey) = tx.mintLabel(mint)

/**
 * The amount of a Squads spending limit, whose instruction says the mint but not its decimals. The default
 * public key stands for SOL.
 */
internal fun Run.limit(amount: ULong, mint: SolanaPublicKey): Phrase {
    if (mint.bytes.all { it == 0.toByte() }) return sol(amount)
    val decimals = KnownTokens.decimals(mint) ?: return tx.phrase("units.base.token", amount, mintLabel(mint))
    return tokens(amount, mint, decimals)
}

internal fun Run.number(amount: ULong, decimals: Int) = decimalText(amount, decimals, tx.lang)

internal fun SolanaPublicKey.same(other: SolanaPublicKey) = bytes.contentEquals(other.bytes)

/** [amount] moved [decimals] places, with the decimal mark of the language [lang] and no thousands separators. */
internal fun decimalText(amount: ULong, decimals: Int, lang: String): String {
    val plain = BigDecimal(amount.toString()).movePointLeft(decimals).stripTrailingZeros().toPlainString()
    return if (lang.lowercase().startsWith("fr")) plain.replace('.', ',') else plain
}
