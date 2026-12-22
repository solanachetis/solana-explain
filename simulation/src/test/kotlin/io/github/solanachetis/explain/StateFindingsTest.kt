package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.generated.token.accounts.Token
import io.github.solanachetis.explain.generated.token.types.AccountState
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.rpc.AccountInfo
import io.github.solanachetis.explain.simulation.stateFindings
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StateFindingsTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val other = key(2)
    private val third = key(7)
    private val account = key(3)
    private val program = key(8)
    private val unknownMint = key(6)
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val tokenProgram = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val token2022 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")

    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }

    private fun token(
        owner: SolanaPublicKey = me, delegate: SolanaPublicKey? = null, allowance: ULong = 0uL,
        close: SolanaPublicKey? = null, mint: SolanaPublicKey = usdc, program: SolanaPublicKey = tokenProgram,
        amount: ULong = 10_000_000uL, native: Boolean = false,
    ): AccountInfo {
        val rent = if (native) 2_039_280uL else null
        val data = Token(mint, owner, amount, delegate, AccountState.INITIALIZED, rent, allowance, close).encode()
        // A Token-2022 account with extensions: its type, then whatever follows.
        return AccountInfo(2_000_000, program, if (program == token2022) data.copyOf(170).also { it[165] = 2 } else data)
    }

    private fun wallet(owner: SolanaPublicKey = system, lamports: Long = 5_000_000) = AccountInfo(lamports, owner, byteArrayOf())

    private fun findings(
        address: SolanaPublicKey, before: AccountInfo?, after: AccountInfo?, language: Language = Language.EN,
    ) = stateFindings(
        me, mapOf(address.base58() to before), mapOf(address.base58() to after), emptyList(), false, emptyList(), language.texts,
    )

    private fun only(before: AccountInfo?, after: AccountInfo?, address: SolanaPublicKey = account): Line {
        val line = findings(address, before, after).single()
        assertEquals(Source.SIMULATION, line.source)
        assertEquals(-1, line.instruction)
        assertEquals(GuardTexts.EN.t(line.action, *line.values.toTypedArray()), line.text)
        val french = findings(address, before, after, Language.FR).single()
        assertEquals(line.action to line.level, french.action to french.level)
        assertTrue(french.text != line.text)
        return line
    }

    private fun none(before: AccountInfo?, after: AccountInfo?, address: SolanaPublicKey = account) =
        assertEquals(emptyList(), findings(address, before, after))

    private fun Line.check(level: Level, action: String, vararg values: String) {
        assertEquals(level to action, this.level to this.action, text)
        assertEquals(values.toList(), this.values)
        for (value in values) assertTrue(value in text, text)
    }

    @Test
    fun `new unlimited delegate on my token account`() {
        for (tokens in listOf(tokenProgram, token2022)) {
            only(token(program = tokens), token(delegate = other, allowance = TransactionGuard.UNLIMITED, program = tokens))
                .check(Level.DANGER, "sim.approve.unlimited", short(other), short(account), "USDC")
        }
        val rich = token(amount = ULong.MAX_VALUE)
        val almost = token(delegate = other, allowance = TransactionGuard.UNLIMITED - 1uL, amount = ULong.MAX_VALUE)
        only(rich, almost)
            .check(Level.WARNING, "sim.approve.limited", short(other), "9223372036854.775807 USDC", short(account))
        assertEquals(
            "9223372036854,775807 USDC",
            findings(account, rich, almost, Language.FR)
                .single().values[1],
        )
    }

    @Test
    fun `an unknown mint is not named`() {
        val label = GuardTexts.EN.t("token.unrecognized", short(unknownMint))
        only(token(mint = unknownMint), token(delegate = other, allowance = ULong.MAX_VALUE, mint = unknownMint))
            .check(Level.DANGER, "sim.approve.unlimited", short(other), short(account), label)
        only(token(mint = unknownMint), token(delegate = other, allowance = 500uL, mint = unknownMint)).check(
            Level.WARNING, "sim.approve.limited",
            short(other), GuardTexts.EN.t("units.base.token", 500, short(unknownMint)), short(account),
        )
    }

    @Test
    fun `my token account gets a new owner`() {
        only(token(), token(owner = other)).check(Level.DANGER, "sim.owner.changed", short(account), short(other), "USDC")
    }

    @Test
    fun `close authority given to someone else`() {
        only(token(), token(close = other)).check(Level.WARNING, "sim.close.given", short(other), short(account), "USDC")
    }

    @Test
    fun `my wallet account moves away from the System program`() {
        only(wallet(), wallet(program), me).check(Level.DANGER, "sim.assign", short(program))
    }

    @Test
    fun `an account of mine whose owner program changes`() {
        val moved = AccountInfo(2_000_000, program, token().data)
        only(token(), moved).check(Level.DANGER, "sim.assign.account", short(account), short(program), "USDC")
        only(token(), AccountInfo(2_000_000, program, byteArrayOf()))
            .check(Level.DANGER, "sim.assign.account", short(account), short(program), "USDC")
        only(token(), token(program = token2022))
            .check(Level.DANGER, "sim.assign.account", short(account), short(token2022), "USDC")
    }

    @Test
    fun `the delegate changes to someone else for the same amount`() {
        only(token(delegate = other, allowance = 5_000_000uL), token(delegate = third, allowance = 5_000_000uL))
            .check(Level.WARNING, "sim.approve.limited", short(third), "5 USDC", short(account))
    }

    @Test
    fun `the same delegate gets a higher amount`() {
        only(token(delegate = other, allowance = 5_000_000uL), token(delegate = other, allowance = 6_000_000uL))
            .check(Level.WARNING, "sim.approve.limited", short(other), "6 USDC", short(account))
        only(token(delegate = other, allowance = 5uL), token(delegate = other, allowance = ULong.MAX_VALUE))
            .check(Level.DANGER, "sim.approve.unlimited", short(other), short(account), "USDC")
    }

    @Test
    fun `an account created in my name that already carries a delegate`() {
        for (before in listOf(null, wallet())) {
            only(before, token(delegate = other, allowance = ULong.MAX_VALUE))
                .check(Level.DANGER, "sim.approve.unlimited", short(other), short(account), "USDC")
        }
    }

    @Test
    fun `an account created in my name that already carries a foreign close authority`() {
        only(null, token(close = other)).check(Level.WARNING, "sim.close.given", short(other), short(account), "USDC")
    }

    @Test
    fun `nothing changed`() {
        none(token(), token())
        none(token(delegate = other, allowance = 5uL, close = other), token(delegate = other, allowance = 5uL, close = other))
        none(wallet(), wallet(lamports = 1))
        none(null, null)
        none(null, token())
    }

    @Test
    fun `a closed token account is not a finding`() {
        none(token(), null)
        // Closed, then sent some SOL: an empty account of the System program.
        none(token(), wallet())
    }

    @Test
    fun `a delegate already there with the same or a lower amount is not a finding`() {
        val approved = token(delegate = other, allowance = 5_000_000uL)
        none(approved, token(delegate = other, allowance = 5_000_000uL))
        none(approved, token(delegate = other, allowance = 4uL))
        none(approved, token())
    }

    @Test
    fun `a delegate or close authority that is my own wallet is not a finding`() {
        none(token(), token(delegate = me, allowance = ULong.MAX_VALUE))
        none(token(), token(close = me))
    }

    @Test
    fun `an account that was never mine is not a finding`() {
        none(token(owner = other), token(owner = third, delegate = third, allowance = ULong.MAX_VALUE, close = third))
        none(null, token(owner = other, delegate = third, allowance = ULong.MAX_VALUE))
        none(AccountInfo(1, program, byteArrayOf()), AccountInfo(1, third, byteArrayOf()))
        // Not token accounts, whatever their bytes say.
        val fake = token(delegate = other, allowance = ULong.MAX_VALUE)
        none(null, AccountInfo(fake.lamports, program, fake.data))
        none(null, AccountInfo(fake.lamports, tokenProgram, fake.data.copyOf(164)))
        none(null, AccountInfo(fake.lamports, tokenProgram, fake.data.also { it[108] = 0 }))
    }

    @Test
    fun `a wallet account that ends empty is not an assignment`() {
        none(wallet(), null, me)
    }

    @Test
    fun `an account given to me is not a finding`() {
        none(token(owner = other), token())
    }

    private fun change(before: String, after: String, mint: SolanaPublicKey? = usdc) =
        BalanceChange(mint, if (mint == null) "SOL" else "USDC", BigDecimal(before), BigDecimal(after))

    private fun loss(vararg changes: BalanceChange, incomplete: Boolean = false) =
        stateFindings(me, emptyMap(), emptyMap(), changes.toList(), !incomplete, emptyList(), GuardTexts.EN)

    @Test
    fun `losing without receiving`() {
        for (changes in listOf(listOf(change("10", "4")), listOf(change("10", "4"), change("2", "1", null)))) {
            val line = loss(*changes.toTypedArray()).single()
            line.check(Level.WARNING, "sim.loss.only")
            assertEquals(Source.SIMULATION, line.source)
        }
        assertEquals(1, loss(change("2", "1.989999999", null)).size)
        assertEquals(emptyList(), loss(change("10", "4"), change("0", "1", null)))
        assertEquals(emptyList(), loss(change("1", "3")))
        assertEquals(emptyList(), loss())
    }

    @Test
    fun `fees and unchanged balances are not a loss`() {
        assertEquals(emptyList(), loss(change("2", "1.99", null)))
        assertEquals(emptyList(), loss(change("5", "5")))
        assertEquals(1, loss(change("2", "1.999", null), change("5", "5"), change("10", "9")).size)
        // The small limit is for SOL only.
        assertEquals(1, loss(change("10", "9.999999")).size)
    }

    @Test
    fun `no loss is claimed when some balances are missing`() {
        assertEquals(emptyList(), loss(change("10", "4"), incomplete = true))
    }

    @Test
    fun `the rent of a closed account does not silence a drain`() {
        assertEquals("sim.loss.only", loss(change("10", "0"), change("1", "1.00203928", null)).single().action)
        assertEquals("sim.loss.only", loss(change("10", "0"), change("1", "1.01", null)).single().action)
        // A token sold for more than that is not a loss alone.
        assertEquals(emptyList(), loss(change("10", "0"), change("1", "1.02", null)))
    }

    @Test
    fun `a small change of SOL alone is not a loss`() {
        assertEquals(emptyList(), loss(change("1", "0.99", null)))
        assertEquals(emptyList(), loss(change("1", "1.01", null)))
    }

    @Test
    fun `a delegate allowed nothing is not a finding`() {
        none(token(), token(delegate = other, allowance = 0uL))
        none(token(delegate = other, allowance = 5uL), token(delegate = other, allowance = 0uL))
        none(token(delegate = other, allowance = 5uL), token(delegate = third, allowance = 0uL))
        none(null, token(delegate = other, allowance = 0uL))
    }

    @Test
    fun `an account that becomes mine with a foreign delegate is reported`() {
        only(token(owner = other), token(delegate = third, allowance = ULong.MAX_VALUE))
            .check(Level.DANGER, "sim.approve.unlimited", short(third), short(account), "USDC")
    }

    @Test
    fun `an account that becomes mine with a foreign close authority is reported`() {
        only(token(owner = other), token(close = third))
            .check(Level.WARNING, "sim.close.given", short(third), short(account), "USDC")
    }

    private val wsol = SolanaPublicKey.from("So11111111111111111111111111111111111111112")

    /** The data of a nonce account: version, state, authority, stored blockhash, fee. */
    private fun nonce(authority: SolanaPublicKey, version: Int = 1, hash: Int = 9) = AccountInfo(
        5_000_000, system,
        byteArrayOf(version.toByte(), 0, 0, 0, 1, 0, 0, 0) + authority.bytes + key(hash).bytes + ByteArray(8),
    )

    private fun data(bytes: ByteArray, owner: SolanaPublicKey = system) = AccountInfo(5_000_000, owner, bytes)

    @Test
    fun `my wallet made a nonce account that someone else controls`() {
        for (version in 0..1) {
            for (before in listOf(wallet(), data(ByteArray(80)), nonce(me), null)) {
                only(before, nonce(other, version), me).check(Level.DANGER, "sim.nonce", short(other))
            }
        }
        only(nonce(other), nonce(third), me).check(Level.DANGER, "sim.nonce", short(third))
    }

    @Test
    fun `my wallet given data it did not hold`() {
        val unreadable = listOf(
            data(ByteArray(80)), // space only: anyone can then make it their nonce account
            nonce(me),
            data(nonce(other).data.copyOf(81)),
            data(nonce(other).data.also { it[0] = 2 }),
            data(nonce(other).data.also { it[4] = 0 }),
            data(byteArrayOf(1)),
        )
        for (after in unreadable) only(wallet(), after, me).check(Level.DANGER, "sim.wallet.data")
        only(nonce(other), nonce(me), me).check(Level.DANGER, "sim.wallet.data")
        only(data(ByteArray(8), program), data(ByteArray(80)), me).check(Level.DANGER, "sim.wallet.data")
    }

    @Test
    fun `wallet data that was already there is not a finding`() {
        for (same in listOf(data(ByteArray(80)), nonce(me), nonce(other))) none(same, same, me)
        // Advancing a nonce changes the stored blockhash only.
        none(nonce(other), nonce(other, hash = 10), me)
        none(data(ByteArray(80)), wallet(), me)
    }

    @Test
    fun `a wallet that already belonged to a program is not handed to it again`() {
        none(wallet(program), wallet(program), me)
        only(wallet(program), wallet(third), me).check(Level.DANGER, "sim.assign", short(third))
    }

    @Test
    fun `an account returned without lamports no longer exists`() {
        none(wallet(), AccountInfo(0, program, ByteArray(80)), me)
        val given = token(delegate = other, allowance = ULong.MAX_VALUE)
        none(token(), AccountInfo(0, given.owner, given.data))
    }

    @Test
    fun `a token account handed to the System program with data is not a closed one`() {
        only(token(), data(token().data))
            .check(Level.DANGER, "sim.assign.account", short(account), short(system), "USDC")
    }

    @Test
    fun `a close authority over wrapped SOL can take it`() {
        val mine = token(mint = wsol, native = true)
        only(mine, token(mint = wsol, native = true, close = other))
            .check(Level.DANGER, "sim.close.given.wsol", short(other), short(account), "wSOL")
    }

    @Test
    fun `a delegate allowed everything the account holds`() {
        for (allowance in listOf(10_000_000uL, 50_000_000uL)) {
            only(token(), token(delegate = other, allowance = allowance))
                .check(Level.WARNING, "sim.approve.all", short(other), "${allowance / 1_000_000uL} USDC", short(account))
        }
        // An NFT: one base unit is all of it.
        only(token(mint = unknownMint, amount = 1uL), token(delegate = other, allowance = 1uL, mint = unknownMint, amount = 1uL))
            .check(Level.WARNING, "sim.approve.all", short(other), GuardTexts.EN.t("units.base.token", 1, short(unknownMint)), short(account))
        only(token(), token(delegate = other, allowance = 9_999_999uL))
            .check(Level.WARNING, "sim.approve.limited", short(other), "9.999999 USDC", short(account))
        // Of an empty account, "all of it" would say nothing.
        only(token(amount = 0uL), token(delegate = other, allowance = 5_000_000uL, amount = 0uL))
            .check(Level.WARNING, "sim.approve.limited", short(other), "5 USDC", short(account))
        only(token(), token(delegate = other, allowance = ULong.MAX_VALUE))
            .check(Level.DANGER, "sim.approve.unlimited", short(other), short(account), "USDC")
    }

    private fun label() = GuardTexts.EN.t("token.unrecognized", short(unknownMint))

    @Test
    fun `an unrecognized token puts no parentheses inside parentheses`() {
        val mine = token(mint = unknownMint)
        val afters = listOf(
            token(owner = other, mint = unknownMint), token(close = other, mint = unknownMint),
            token(close = other, mint = unknownMint, native = true),
            token(delegate = other, allowance = 5uL, mint = unknownMint),
            token(delegate = other, allowance = ULong.MAX_VALUE, mint = unknownMint),
            token(delegate = other, allowance = 10_000_000uL, mint = unknownMint),
            AccountInfo(2_000_000, program, mine.data),
        )
        for (after in afters) {
            for (language in Language.entries) {
                val text = findings(account, mine, after, language).single().text
                var depth = 0
                for (c in text) {
                    if (c == '(') depth++
                    if (c == ')') depth--
                    assertTrue(depth in 0..1, text)
                }
            }
        }
    }

    /** A line of the reading, by the full [addresses] behind what it shows. */
    private fun read(level: Level, action: String, vararg addresses: SolanaPublicKey, inVault: Boolean = false) =
        Line(level, "", 0, action, emptyList(), Source.READ, inVault, addresses.toList())

    private fun after(said: Line, after: AccountInfo, address: SolanaPublicKey = account, before: AccountInfo = token()) =
        after(listOf(said), after, address, before)

    private fun after(said: List<Line>, after: AccountInfo, address: SolanaPublicKey = account, before: AccountInfo = token()) =
        stateFindings(
            me, mapOf(address.base58() to before), mapOf(address.base58() to after), emptyList(), false, said, GuardTexts.EN,
        ).map { it.action }

    @Test
    fun `what a line about my accounts already says is not said again`() {
        val unlimited = token(delegate = other, allowance = ULong.MAX_VALUE)
        // "Unlimited" covers any amount.
        for (after in listOf(5_000_000uL, 50_000_000uL).map { token(delegate = other, allowance = it) } + unlimited) {
            assertEquals(emptyList(), after(read(Level.DANGER, "approve.unlimited", other, account), after))
            assertEquals(emptyList(), after(read(Level.DANGER, "approve.unlimited", other, usdc, account), after))
        }
        val five = token(delegate = other, allowance = 5_000_000uL)
        assertEquals(emptyList(), after(read(Level.WARNING, "approve.limited", other, usdc, account), five))
        assertEquals(emptyList(), after(read(Level.DANGER, "auth.owner.given", account, other), token(owner = other)))
        assertEquals(emptyList(), after(read(Level.WARNING, "auth.close.given", other, account), token(close = other)))
        assertEquals(emptyList(), after(read(Level.DANGER, "assign.mine", program), wallet(program), me, wallet()))
    }

    /** An address that reads the same once shortened: 58^4 more leaves the last four characters as they are. */
    private fun lookAlike(key: SolanaPublicKey) =
        SolanaPublicKey((BigInteger(1, key.bytes) + BigInteger.valueOf(58).pow(4)).toByteArray()).also { assertEquals(short(key), short(it)) }

    @Test
    fun `a line about an address that only looks the same does not count`() {
        val unlimited = token(delegate = other, allowance = ULong.MAX_VALUE)
        val said = "approve.unlimited"
        assertEquals(listOf("sim.approve.unlimited"), after(read(Level.DANGER, said, lookAlike(other), account), unlimited))
        assertEquals(listOf("sim.approve.unlimited"), after(read(Level.DANGER, said, other, lookAlike(account)), unlimited))
        assertEquals(listOf("sim.owner.changed"), after(read(Level.DANGER, "auth.owner.given", account, lookAlike(other)), token(owner = other)))
        assertEquals(listOf("sim.close.given"), after(read(Level.WARNING, "auth.close.given", other, lookAlike(account)), token(close = other)))
        assertEquals(listOf("sim.assign"), after(read(Level.DANGER, "assign.mine", lookAlike(program)), wallet(program), me, wallet()))
    }

    @Test
    fun `each finding carries the full addresses it shows, in reading order`() {
        fun shown(after: AccountInfo, before: AccountInfo = token(), address: SolanaPublicKey = account): List<SolanaPublicKey> {
            val line = only(before, after, address)
            assertEquals(line.addresses, findings(address, before, after, Language.FR).single().addresses)
            return line.addresses
        }
        assertEquals(listOf(other, usdc, account), shown(token(delegate = other, allowance = ULong.MAX_VALUE)))
        assertEquals(listOf(other, usdc, account), shown(token(delegate = other, allowance = 5uL)))
        assertEquals(listOf(other, usdc, account), shown(token(delegate = other, allowance = 10_000_000uL)))
        val unknown = token(mint = unknownMint)
        assertEquals(listOf(other, unknownMint, account), shown(token(delegate = other, allowance = 5uL, mint = unknownMint), unknown))
        assertEquals(listOf(account, usdc, other), shown(token(owner = other)))
        assertEquals(listOf(other, account, usdc), shown(token(close = other)))
        assertEquals(listOf(account, usdc, program), shown(AccountInfo(2_000_000, program, token().data)))
        assertEquals(listOf(program), shown(wallet(program), wallet(), me))
        assertEquals(listOf(other), shown(nonce(other), wallet(), me))
    }

    @Test
    fun `only the last approve for the same delegate and account tells how much is left`() {
        val five = token(delegate = other, allowance = 5_000_000uL)
        val named = read(Level.WARNING, "approve.limited", other, usdc, account)
        val plain = read(Level.WARNING, "approve.limited", other, account)
        val unlimited = read(Level.DANGER, "approve.unlimited", other, account)
        val revoke = read(Level.INFO, "revoke", account)
        val told = emptyList<String>()
        val kept = listOf("sim.approve.limited")
        assertEquals(kept, after(listOf(named, plain), five))
        assertEquals(kept, after(listOf(named, revoke, plain), five))
        assertEquals(kept, after(listOf(plain, named, plain), five))
        assertEquals(told, after(listOf(plain, named), five))
        assertEquals(told, after(listOf(plain, revoke, named), five))
        // For another delegate or on another account, an approve replaces nothing here.
        val elsewhere = listOf(third to account, other to key(44))
        for ((delegate, source) in elsewhere) {
            assertEquals(told, after(listOf(named, read(Level.WARNING, "approve.limited", delegate, source)), five))
            assertEquals(kept, after(listOf(named, plain, read(Level.WARNING, "approve.limited", delegate, usdc, source)), five))
        }
        // What the vault would do is for later: it is not the last one of this transaction.
        assertEquals(kept, after(listOf(plain, named.copy(inVault = true)), five))
        assertEquals(told, after(listOf(named, plain.copy(inVault = true)), five))
        // "Unlimited" covers any amount, wherever it stands.
        assertEquals(told, after(listOf(named, unlimited), five))
        assertEquals(told, after(listOf(unlimited, plain), five))
    }

    @Test
    fun `in doubt both lines are kept`() {
        val unlimited = token(delegate = other, allowance = ULong.MAX_VALUE)
        val five = token(delegate = other, allowance = 5_000_000uL)
        val said = read(Level.WARNING, "approve.limited", other, usdc, account)
        // Another delegate, another account, a lower level, a vault.
        assertEquals(listOf("sim.approve.limited"), after(said, token(delegate = third, allowance = 5_000_000uL)))
        assertEquals(listOf("sim.approve.limited"), after(said, five, key(44)))
        // A line that does not name the token, and one that does not say it is the whole balance.
        assertEquals(listOf("sim.approve.limited"), after(read(Level.WARNING, "approve.limited", other, account), five))
        assertEquals(listOf("sim.approve.all"), after(said, token(delegate = other, allowance = 10_000_000uL)))
        assertEquals(listOf("sim.approve.unlimited"), after(said, unlimited))
        assertEquals(listOf("sim.approve.limited"), after(said.copy(inVault = true), five))
        assertEquals(
            listOf("sim.approve.unlimited"),
            after(read(Level.DANGER, "approve.unlimited", other, account, inVault = true), unlimited),
        )
        val wrapped = token(mint = wsol, native = true)
        assertEquals(
            listOf("sim.close.given.wsol"),
            after(read(Level.WARNING, "auth.close.given", other, account), token(mint = wsol, native = true, close = other), before = wrapped),
        )
    }
}
