package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import java.math.BigDecimal

/**
 * From least to most serious. [UNCHECKED]: a program this app cannot read, so it says so instead of guessing; most
 * swaps go through such programs, and calling every swap a warning would teach people to ignore warnings.
 */
public enum class Level { INFO, UNCHECKED, WARNING, DANGER }

/** Where a [Line] comes from: reading the instructions, or simulating the transaction. */
public enum class Source { READ, SIMULATION }

/**
 * One thing to tell the user.
 *
 * @property text the sentence to show, in the chosen language.
 * @property instruction the 0-based instruction it is about, or -1 for the transaction as a whole.
 * @property action stable identifier of the sentence (its [io.github.solanachetis.explain.guard.GuardTexts] key,
 * for example "approve.unlimited"). For what a Squads proposal would make the vault do, it is the key of that inner
 * action, the same as for the wallet: [inVault] tells them apart.
 * @property values what was filled into the sentence (amounts, shortened addresses…): `values[n]` replaced `{n}`. This
 * is text to show, in the chosen language: for the logic of an app, use [action] and [addresses].
 * @property inVault true when the line says what a Squads proposal would do if it passes and does not concern the
 * wallet's own accounts. False for what it would do to those with the wallet's signature.
 * @property addresses the full address behind each one the sentence shows, shortened or by a known name ("USDC",
 * "System", "YOU"), in reading order: that of the English sentence, whatever the language. Compare these, never the
 * shortened ones: an address that looks the same, with the same first and last 4 characters, is easy to make. An address
 * of a lookup table whose content is not known is [io.github.solanachetis.explain.squads.VaultMessage.FROM_LOOKUP_TABLE].
 */
public data class Line(
    public val level: Level,
    public val text: String,
    public val instruction: Int,
    public val action: String,
    public val values: List<String>,
    public val source: Source,
    public val inVault: Boolean = false,
    public val addresses: List<SolanaPublicKey> = emptyList(),
)

/** How one balance of the wallet would change. [mint] is null for SOL. */
public data class BalanceChange(
    public val mint: SolanaPublicKey?,
    public val label: String,
    public val before: BigDecimal,
    public val after: BigDecimal,
)

public enum class SimulationStatus { NOT_RUN, DONE, UNAVAILABLE }

/** What a transaction does, as far as it could be told. It never states that a transaction is safe. */
public data class Explanation(
    public val lines: List<Line>,
    public val balances: List<BalanceChange> = emptyList(),
    public val simulation: SimulationStatus = SimulationStatus.NOT_RUN,
) {
    /** The most serious level among [lines]. Without any line nothing was checked: [Level.UNCHECKED]. */
    public val verdict: Level get() = lines.maxOfOrNull { it.level } ?: Level.UNCHECKED
}
