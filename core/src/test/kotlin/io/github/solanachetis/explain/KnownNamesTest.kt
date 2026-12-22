package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.configTransactionCreateInstruction
import io.github.solanachetis.explain.generated.squads.instructions.multisigAddSpendingLimitInstruction
import io.github.solanachetis.explain.generated.squads.instructions.spendingLimitUseInstruction
import io.github.solanachetis.explain.generated.squads.types.ConfigAction
import io.github.solanachetis.explain.generated.squads.types.Period
import io.github.solanachetis.explain.generated.token.instructions.approveInstruction
import io.github.solanachetis.explain.generated.token.instructions.approveCheckedInstruction
import io.github.solanachetis.explain.generated.token.instructions.burnCheckedInstruction
import io.github.solanachetis.explain.generated.token.instructions.transferCheckedInstruction
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.KnownPrograms
import io.github.solanachetis.explain.guard.KnownTokens
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KnownNamesTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val source = key(2)
    private val destination = key(9)
    private val delegate = key(66)
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val usdt = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"

    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }
    private fun check(ix: TransactionInstruction, texts: GuardTexts = GuardTexts.EN): Alert =
        TransactionGuard.check(listOf(ix), me, texts).single()
    private fun transfer(mint: SolanaPublicKey, decimals: Int = 6) =
        transferCheckedInstruction(source, mint, destination, me, amount = 1_500_000uL, decimals = decimals.toUByte())

    @Test
    fun `every entry has a source`() {
        for (token in KnownTokens.all) {
            assertTrue(token.source.startsWith("https://"), token.symbol)
            SolanaPublicKey.from(token.mint)
        }
        for ((id, name, source) in KnownPrograms.all) {
            assertTrue(source.startsWith("https://"), name)
            SolanaPublicKey.from(id)
        }
    }

    @Test
    fun `the listed tokens have their names and decimals`() {
        assertEquals(
            listOf("USDC" to 6, "USDT" to 6, "wSOL" to 9, "SKR" to 6),
            KnownTokens.all.map { SolanaPublicKey.from(it.mint) }.map { KnownTokens.symbol(it) to KnownTokens.decimals(it) },
        )
        assertNull(KnownTokens.symbol(key(3)))
        assertNull(KnownTokens.decimals(key(3)))
    }

    @Test
    fun `known mint is named`() {
        val english = check(transfer(usdc))
        assertEquals("Sends 1.5 USDC to ${short(destination)}.", english.message)
        assertEquals(listOf("1.5 USDC", short(destination)), english.values)
        val french = check(transfer(usdc), GuardTexts.FR)
        assertEquals("Envoie 1,5 USDC à ${short(destination)}.", french.message)
        assertEquals(listOf("1,5 USDC", short(destination)), french.values)
    }

    @Test
    fun `burn and limited approval name the token`() {
        val burn = burnCheckedInstruction(source, usdc, me, amount = 1_500_000uL, decimals = 6u)
        assertEquals("Destroys 1.5 USDC. This cannot be undone.", check(burn).message)
        assertEquals("Détruit 1,5 USDC. Impossible de revenir en arrière.", check(burn, GuardTexts.FR).message)
        val approve = approveCheckedInstruction(source, usdc, delegate, me, amount = 1_500_000uL, decimals = 6u)
        assertContains(check(approve).message, "up to 1.5 USDC from")
        assertEquals("1,5 USDC", check(approve, GuardTexts.FR).values[1])
    }

    @Test
    fun `a known token keeps its real decimals whatever the instruction claims`() {
        assertEquals("1.5 USDC", check(transfer(usdc, decimals = 12)).values[0])
    }

    @Test
    fun `unknown mint is never named`() {
        val mint = SolanaPublicKey(Random(7).nextBytes(32))
        val english = check(transfer(mint))
        assertEquals("Sends 1.5 unrecognized tokens (${short(mint)}) to ${short(destination)}.", english.message)
        val french = check(transfer(mint), GuardTexts.FR)
        assertEquals("Envoie 1,5 jetons non reconnus (${short(mint)}) à ${short(destination)}.", french.message)
        for (token in KnownTokens.all) {
            assertFalse(token.symbol in english.message, english.message)
            assertFalse(token.symbol in french.message, french.message)
        }
    }

    @Test
    fun `a mint that only looks like a known one is never named`() {
        for (token in KnownTokens.all) {
            val oneCharacter = token.mint.toCharArray().also { it[20] = if (it[20] == 'z') 'y' else 'z' }.concatToString()
            // The same first and last four characters, so the same shortened address.
            val sameEnds = token.mint.take(4) + usdt.substring(4, token.mint.length - 4).reversed() + token.mint.takeLast(4)
            for (fake in listOf(oneCharacter, sameEnds)) {
                assertNotEquals(token.mint, fake)
                val mint = SolanaPublicKey.from(fake)
                assertEquals(fake, mint.base58())
                assertNull(KnownTokens.symbol(mint), fake)
                assertNull(KnownTokens.decimals(mint), fake)
                for (texts in listOf(GuardTexts.EN, GuardTexts.FR)) {
                    val shown = check(transfer(mint), texts).values[0]
                    val of = if (texts.lang == "fr") "1,5 jetons non reconnus" else "1.5 unrecognized tokens"
                    assertEquals("$of (${short(mint)})", shown)
                    assertNotEquals(check(transfer(SolanaPublicKey.from(token.mint)), texts).values[0], shown)
                }
            }
        }
    }

    @Test
    fun `an address starting with USDC still reads as unrecognized`() {
        val mint = SolanaPublicKey.from("USDC" + usdt.substring(5))
        val burn = burnCheckedInstruction(source, mint, me, amount = 1_500_000uL, decimals = 6u)
        val approve = approveCheckedInstruction(source, mint, delegate, me, amount = 1_500_000uL, decimals = 6u)
        val unlimited = approveCheckedInstruction(source, mint, delegate, me, amount = ULong.MAX_VALUE, decimals = 6u)
        for (ix in listOf(transfer(mint), burn, approve, unlimited, spend(mint), proposedLimit(mint), directLimit(mint))) {
            assertContains(check(ix).message, "unrecognized tokens")
            assertContains(check(ix, GuardTexts.FR).message, "jetons non reconnus")
        }
    }

    @Test
    fun `a mint from a lookup table is not given two pairs of parentheses`() {
        val shown = check(transfer(VaultMessage.FROM_LOOKUP_TABLE)).values[0]
        assertEquals("1.5 unrecognized tokens (an address from a lookup table)", shown)
    }

    @Test
    fun `unlimited approval names the token and keeps its action`() {
        val ix = approveCheckedInstruction(source, usdc, delegate, me, amount = ULong.MAX_VALUE, decimals = 6u)
        val english = check(ix)
        assertEquals(Level.DANGER, english.level)
        assertEquals("approve.unlimited", english.action)
        assertEquals(listOf(short(delegate), short(source), "USDC"), english.values)
        assertEquals(
            "Lets ${short(delegate)} spend ALL your USDC in ${short(source)}, with no limit, without asking you again.",
            english.message,
        )
        assertEquals(
            "Permet à ${short(delegate)} de dépenser TOUS tes USDC du compte ${short(source)}, sans limite, sans te redemander.",
            check(ix, GuardTexts.FR).message,
        )
        val mint = key(3)
        val unknown = check(approveCheckedInstruction(source, mint, delegate, me, amount = ULong.MAX_VALUE, decimals = 6u))
        assertEquals("approve.unlimited", unknown.action)
        assertContains(unknown.message, "ALL your unrecognized tokens (${short(mint)}) in")
        // Without a mint in the instruction there is nothing to name.
        val plain = check(approveInstruction(source, delegate, me, amount = ULong.MAX_VALUE))
        assertEquals(listOf(short(delegate), short(source)), plain.values)
    }

    @Test
    fun `using a spending limit names the token, or SOL when there is no mint`() {
        assertEquals("2.5 USDC", check(spend(usdc)).values[0])
        assertEquals("2,5 USDC", check(spend(usdc), GuardTexts.FR).values[0])
        assertEquals("0.0025 SOL", check(spend(null, decimals = 9)).values[0])
        assertContains(check(spend(null, decimals = 9), GuardTexts.FR).message, "Dépense 0,0025 SOL depuis le coffre")
        assertEquals("2.5 unrecognized tokens (${short(key(3))})", check(spend(key(3))).values[0])
    }

    @Test
    fun `a proposed or direct spending limit names the token or SOL`() {
        val sol = SolanaPublicKey(ByteArray(32))
        for (limit in listOf(::proposedLimit, ::directLimit)) {
            val alert = check(limit(usdc))
            assertContains(alert.message, "spend up to 2.5 USDC per day")
            assertContains(check(limit(usdc), GuardTexts.FR).message, "jusqu'à 2,5 USDC par jour")
            // The default public key stands for SOL: 9 decimals.
            assertContains(check(limit(sol)).message, "spend up to 0.0025 SOL per day")
            // No decimals in the instruction for an unknown mint: the raw amount, and said to be raw.
            assertContains(check(limit(key(3))).message, "up to 2500000 base units of unrecognized tokens (${short(key(3))})")
            assertContains(check(limit(key(3)), GuardTexts.FR).message, "2500000 unités de base de jetons non reconnus")
        }
        assertEquals("proposed.addSpendingLimit", check(proposedLimit(usdc)).action)
        assertEquals("squads.direct", check(directLimit(usdc)).action)
    }

    // A one-time limit is a total that is never renewed, not an amount for each period.
    @Test
    fun `a one-time spending limit reads as a total, and the others per period`() {
        fun proposed(period: Period) = configTransactionCreateInstruction(
            key(4), key(5), me, me,
            listOf(ConfigAction.AddSpendingLimit(key(7), 0u, usdc, 2_500_000uL, period, listOf(me), emptyList())),
            memo = null,
        )
        fun direct(period: Period) = multisigAddSpendingLimitInstruction(
            key(4), delegate, key(5), me, createKey = key(7), vaultIndex = 0u, mint = usdc, amount = 2_500_000uL,
            period = period, members = listOf(me), destinations = emptyList(), memo = null,
        )
        assertEquals(
            "Proposes to let members spend up to 2.5 USDC in total without a vote, to any address (members concerned: 1).",
            check(proposed(Period.ONE_TIME)).message,
        )
        assertEquals(
            "Propose de permettre à des membres de dépenser jusqu'à 2,5 USDC au total sans vote, vers n'importe quelle " +
                "adresse (membres concernés : 1).",
            check(proposed(Period.ONE_TIME), GuardTexts.FR).message,
        )
        assertContains(check(direct(Period.ONE_TIME)).message, "lets members spend up to 2.5 USDC in total without a vote")
        assertContains(check(direct(Period.ONE_TIME), GuardTexts.FR).message, "jusqu'à 2,5 USDC au total sans vote")
        for ((period, en, fr) in listOf(
            Triple(Period.DAY, "per day", "par jour"),
            Triple(Period.WEEK, "per week", "par semaine"),
            Triple(Period.MONTH, "per month", "par mois"),
        )) {
            assertContains(check(proposed(period)).message, "up to 2.5 USDC $en without a vote")
            assertContains(check(direct(period), GuardTexts.FR).message, "jusqu'à 2,5 USDC $fr sans vote")
        }
    }

    @Test
    fun `a direct spending limit says it reaches any address, when it does`() {
        fun limit(destinations: List<SolanaPublicKey>) = multisigAddSpendingLimitInstruction(
            key(4), delegate, key(5), me, createKey = key(7), vaultIndex = 0u, mint = usdc, amount = 2_500_000uL,
            period = Period.DAY, members = listOf(me), destinations = destinations, memo = null,
        )
        assertContains(check(limit(emptyList())).message, "per day without a vote, to any address (members concerned: 1)")
        assertContains(
            check(limit(emptyList()), GuardTexts.FR).message,
            "par jour sans vote, vers n'importe quelle adresse (membres concernés : 1)",
        )
        assertContains(check(limit(listOf(destination))).message, "per day without a vote (members concerned: 1)")
        assertContains(check(limit(listOf(destination)), GuardTexts.FR).message, "par jour sans vote (membres concernés : 1)")
    }

    private fun spend(mint: SolanaPublicKey?, decimals: Int = 6) = spendingLimitUseInstruction(
        key(4), me, key(5), key(6), destination, amount = 2_500_000uL, decimals = decimals.toUByte(), memo = null, mint = mint,
    )

    private fun proposedLimit(mint: SolanaPublicKey) = configTransactionCreateInstruction(
        key(4), key(5), me, me,
        listOf(ConfigAction.AddSpendingLimit(key(7), 0u, mint, 2_500_000uL, Period.DAY, listOf(me), emptyList())),
        memo = null,
    )

    private fun directLimit(mint: SolanaPublicKey) = multisigAddSpendingLimitInstruction(
        key(4), delegate, key(5), me, createKey = key(7), vaultIndex = 0u, mint = mint, amount = 2_500_000uL,
        period = Period.DAY, members = listOf(me), destinations = emptyList(), memo = null,
    )

    @Test
    fun `french amounts use a decimal comma`() {
        val sol = TransactionInstruction(
            SolanaPublicKey.from("11111111111111111111111111111111"),
            listOf(AccountMeta(me, true, true), AccountMeta(destination, false, true)),
            byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (1_500_000_000L shr (8 * it)).toByte() },
        )
        assertEquals("1,5", check(sol, GuardTexts.FR).values[0])
        assertEquals("1.5", check(sol).values[0])
    }

    @Test
    fun `known program is named`() {
        val jupiter = SolanaPublicKey.from("JUP6LkbZbjS1jKKwapdHNy74zcZ3tLUZoi5QNyVTaV4")
        val ix = TransactionInstruction(jupiter, listOf(AccountMeta(me, true, true)), byteArrayOf(1))
        val alert = check(ix)
        assertEquals(Level.UNCHECKED, alert.level)
        assertEquals("unknown.program.named", alert.action)
        assertEquals(
            "Calls Jupiter v6 (JUP6…TaV4), which this app does not check in detail. " +
                "Accounts it gets: 1, yours included. It could do anything with them.",
            alert.message,
        )
        assertEquals(
            "Appelle Jupiter v6 (JUP6…TaV4), que cette app ne vérifie pas en détail. " +
                "Comptes qu'il reçoit : 1, le tien compris. Il pourrait en faire n'importe quoi.",
            check(ix, GuardTexts.FR).message,
        )
    }

    @Test
    fun `sentences with a number read well for one and for many`() {
        val ix = TransactionInstruction(key(70), listOf(AccountMeta(key(71), false, true), AccountMeta(key(72), false, true)), byteArrayOf(1))
        assertEquals(
            "Appelle le programme ${short(key(70))}, que cette app ne sait pas lire. Comptes qu'il reçoit : 2. " +
                "Il pourrait en faire n'importe quoi.",
            check(ix, GuardTexts.FR).message,
        )
        for (texts in listOf(GuardTexts.EN, GuardTexts.FR)) {
            for (key in texts.keys) assertTrue("(s)" !in texts.t(key, *Array(10) { "" }), key)
        }
    }
}
