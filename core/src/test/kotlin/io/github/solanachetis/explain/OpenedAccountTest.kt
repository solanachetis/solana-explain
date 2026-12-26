package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.instructions.vaultTransactionCreateInstruction
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * The less direct ways to leave SOL in an account that someone else can take: SOL sent apart, a mint that can be closed, a
 * copy of an address from a lookup table, a stake account. Every address is made up.
 */
class OpenedAccountTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val token2022 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
    private val stake = SolanaPublicKey.from("Stake11111111111111111111111111111111111111")
    private val clock = SolanaPublicKey.from("SysvarC1ock11111111111111111111111111111111")
    private val rent = SolanaPublicKey.from("SysvarRent111111111111111111111111111111111")
    private val multisig = key(4)
    private val me = key(1)
    private val vault = vaultOf(multisig)
    private val thief = key(9)
    private val fresh = key(40)
    private val mint = key(41)
    private val table = VaultMessage.FROM_LOOKUP_TABLE

    private fun le(n: Long, size: Int) = ByteArray(size) { (n shr (8 * it)).toByte() }
    private val seed = le(1, 8) + "x".encodeToByteArray()
    private val big = 1_000_000_000_000
    private fun ix(program: SolanaPublicKey, data: ByteArray, vararg accounts: SolanaPublicKey) =
        TransactionInstruction(program, accounts.map { AccountMeta(it, it == me || it == vault || it == thief, true) }, data)

    private fun create(owner: SolanaPublicKey, space: Long, payer: SolanaPublicKey = me, lamports: Long = big, account: SolanaPublicKey = fresh) =
        ix(system, le(3, 4) + payer.bytes + seed + le(lamports, 8) + le(space, 8) + owner.bytes, payer, account, payer)
    private fun createPrefunded(owner: SolanaPublicKey, space: Long, account: SolanaPublicKey = fresh) =
        ix(system, le(13, 4) + le(0, 8) + le(space, 8) + owner.bytes, account)
    private fun send(from: SolanaPublicKey = me, to: SolanaPublicKey = fresh) = ix(system, le(2, 4) + le(big, 8), from, to)
    private fun sendWithSeed() = ix(system, le(11, 4) + le(big, 8) + seed + system.bytes, key(30), me, fresh)
    private fun allocate(space: Long) = ix(system, le(8, 4) + le(space, 8), fresh)
    private fun assign(owner: SolanaPublicKey) = ix(system, le(1, 4) + owner.bytes, fresh)
    private fun setUp(owner: SolanaPublicKey, program: SolanaPublicKey = token, account: SolanaPublicKey = fresh) =
        ix(program, byteArrayOf(18) + owner.bytes, account, mint)
    private fun setUpMint(owner: SolanaPublicKey, account: SolanaPublicKey = fresh) = ix(token2022, byteArrayOf(20, 6) + owner.bytes + 0, account)
    private fun closableBy(who: SolanaPublicKey?, account: SolanaPublicKey = fresh) =
        ix(token2022, if (who == null) byteArrayOf(25, 0) else byteArrayOf(25, 1) + who.bytes, account)
    private fun close(owner: SolanaPublicKey = me, account: SolanaPublicKey = fresh, program: SolanaPublicKey = token) =
        ix(program, byteArrayOf(9), account, owner, owner)
    private fun proposal(vararg ixs: TransactionInstruction) = vaultTransactionCreateInstruction(
        multisig, key(5), me, me,
        VaultTransactionCreateArgs(vaultIndex = 0u, ephemeralSigners = 0u, transactionMessage = VaultMessage.compile(vault, ixs.toList()).encode(), memo = null),
    )

    private fun check(vararg ixs: TransactionInstruction, texts: GuardTexts = GuardTexts.EN) = TransactionGuard.check(ixs.toList(), me, texts)
    private fun levels(action: String, vararg ixs: TransactionInstruction) = check(*ixs).filter { it.action == action }.map { it.level }
    private fun payment(vararg ixs: TransactionInstruction): Alert = check(*ixs).single { it.action == "sol.send" }
    private fun first(vararg ixs: TransactionInstruction): Alert = check(*ixs).first { it.action == "sys.createAccount" }

    @Test
    fun `SOL sent to an account that nothing sets up is a warning`() {
        for (open in listOf(
            createPrefunded(token, 165), createPrefunded(token2022, 202), createPrefunded(stake, 200), createPrefunded(key(77), 10),
            create(token, 165, thief, 2_039_280), allocate(80), assign(token),
        )) {
            for (both in listOf(arrayOf(send(), open), arrayOf(open, send()))) {
                val alert = payment(*both)
                assertEquals(Level.WARNING, alert.level, alert.message)
                assertContains(alert.message, "Sends 1000 SOL to")
                assertContains(alert.message, "someone else could take control of it")
            }
        }
        assertEquals(listOf(Level.WARNING), levels("sys.transferWithSeed", sendWithSeed(), createPrefunded(token, 165)))
        val limit = Squads.SpendingLimitUse(multisig, me, key(33), vault, fresh, system, null, null, null, null, big.toULong(), 9u, null).toInstruction()
        assertEquals(listOf(Level.WARNING), levels("squads.spendingLimitUse", limit, createPrefunded(token, 165)))
        assertEquals(listOf(Level.INFO), levels("squads.spendingLimitUse", limit))
        assertContains(check(send(), createPrefunded(token, 165), texts = GuardTexts.FR).first().message, "quelqu'un d'autre pourrait en prendre le contrôle")
    }

    @Test
    fun `SOL sent to an account set up for the one who pays stays calm`() {
        assertEquals(Level.INFO, payment(send()).level)
        assertEquals(Level.INFO, payment(send(), createPrefunded(token, 165), setUp(me)).level)
        assertEquals(Level.INFO, payment(createPrefunded(token, 165), send(), setUp(me)).level)
        assertEquals(Level.INFO, payment(createPrefunded(token, 165), setUp(me), send()).level)
        assertEquals(Level.INFO, payment(send(), allocate(165), assign(token), setUp(me)).level)
        // Of another account.
        assertEquals(Level.INFO, payment(send(to = key(42)), createPrefunded(token, 165)).level)
        // It was closed before: an ordinary address again.
        assertEquals(Level.INFO, payment(create(token, 165), setUp(me), close(), send()).level)
        // Nothing but an ordinary address, as it was.
        assertEquals(Level.INFO, payment(send(), createPrefunded(system, 0)).level)
    }

    @Test
    fun `an account created empty then given to a program is a warning too`() {
        val alert = first(create(system, 0), ix(system, le(9, 4) + me.bytes + seed + le(165, 8) + token.bytes, fresh, me))
        assertEquals(Level.WARNING, alert.level, alert.message)
        assertContains(alert.message, "(program Token)")
        assertEquals(Level.INFO, first(create(system, 0)).level)
    }

    @Test
    fun `in a proposal the SOL sent apart is the vault's`() {
        val alert = check(proposal(send(vault), createPrefunded(token, 165))).first { it.action == "sol.send" }
        assertEquals(Level.WARNING, alert.level, alert.message)
        assertContains(alert.message, "only the vault will control")
        assertEquals(Level.INFO, check(proposal(send(vault), createPrefunded(token, 165), setUp(vault))).first { it.action == "sol.send" }.level)
        // The copy from a table may be the very account that gets the SOL.
        assertEquals(Level.WARNING, check(proposal(send(vault), createPrefunded(token, 165, table))).first { it.action == "sol.send" }.level)
        assertEquals(Level.WARNING, check(proposal(send(vault, table), createPrefunded(token, 165))).first { it.action == "sol.send" }.level)
    }

    @Test
    fun `a mint that someone else can close is not in my name`() {
        assertEquals(Level.WARNING, first(create(token2022, 202), closableBy(thief), setUpMint(me)).level)
        assertEquals(Level.INFO, first(create(token2022, 202), closableBy(me), setUpMint(me)).level)
        assertEquals(Level.INFO, first(create(token2022, 202), closableBy(null), setUpMint(me)).level)
        assertEquals(Level.WARNING, first(create(token2022, 202), closableBy(me), setUpMint(thief)).level)
        // Of another mint.
        assertEquals(Level.INFO, first(create(token2022, 202), closableBy(thief, key(42)), setUpMint(me)).level)
        // Any other extension leaves the SOL alone.
        assertEquals(Level.INFO, first(create(token2022, 234), ix(token2022, byteArrayOf(39, 0) + me.bytes + fresh.bytes, fresh), setUpMint(me)).level)
        // In a batch.
        val batch = ix(token2022, byteArrayOf(-1, 1, 34, 25, 1) + thief.bytes + byteArrayOf(1, 35, 20, 6) + me.bytes + 0, fresh, fresh)
        assertEquals(Level.WARNING, first(create(token2022, 202), batch).level)
    }

    @Test
    fun `in a proposal a copy from a table can be the account itself`() {
        // The thief sets the first one up through the copy, closes it, and leaves a small one to the vault.
        val small = 2_039_280L
        for (hidden in listOf(
            listOf(closableBy(thief, table), setUpMint(thief, table), close(thief, table, token2022)),
            listOf(setUp(thief, token2022, table), close(thief, table, token2022)),
            listOf(ix(table, byteArrayOf(18) + thief.bytes, fresh, mint)),
            listOf(ix(key(77), byteArrayOf(1), fresh)),
            emptyList(),
        )) {
            val content = listOf(create(token2022, 202, vault)) + hidden + create(token2022, 82, vault, small) + setUpMint(vault)
            val alert = first(proposal(*content.toTypedArray()))
            assertEquals(Level.WARNING, alert.level, alert.message)
            assertContains(alert.message, "1000 SOL")
        }
        assertEquals(Level.WARNING, first(proposal(create(token, 165, vault), create(token, 165, vault, small, table), setUp(vault))).level)
        // Another account of the vault, from a table, changes nothing.
        assertEquals(Level.INFO, first(proposal(create(token, 165, vault), setUp(vault, account = table), setUp(vault))).level)
    }

    @Test
    fun `an account passed to an unknown program before it is set up is a warning`() {
        assertEquals(Level.WARNING, first(create(token, 165), ix(key(77), byteArrayOf(1), fresh), setUp(me)).level)
        // Not after, nor when it does not get the account.
        assertEquals(Level.INFO, first(create(token, 165), setUp(me), ix(key(77), byteArrayOf(1), fresh)).level)
        assertEquals(Level.INFO, first(create(token, 165), ix(key(77), byteArrayOf(1), key(42)), setUp(me)).level)
    }

    private fun setUpStake(withdrawer: SolanaPublicKey) = ix(stake, le(0, 4) + me.bytes + withdrawer.bytes + ByteArray(48), fresh, rent)
    private val given = "stake.withdrawer"

    @Test
    fun `a stake account set up with InitializeChecked`() {
        fun checked(vararg accounts: SolanaPublicKey) = ix(stake, le(9, 4), fresh, *accounts)
        // With the rent account of the older layout, then without.
        assertEquals(Level.INFO, first(create(stake, 200), checked(rent, thief, me)).level)
        assertEquals(Level.INFO, first(create(stake, 200), checked(thief, me)).level)
        assertEquals(Level.WARNING, first(create(stake, 200), checked(rent, me, thief)).level)
        assertEquals(Level.WARNING, first(create(stake, 200), checked(me, thief)).level)
        assertEquals(Level.WARNING, first(create(stake, 200), checked(me)).level)
        // Without a server, an address that is not known can be the rent account or the one who delegates: both count.
        assertEquals(Level.INFO, first(create(stake, 200), checked(table, me, me)).level)
        assertEquals(Level.WARNING, first(create(stake, 200), checked(table, thief, me)).level)
        // Emptied by the thief in between, the account can be set up again.
        assertEquals(Level.WARNING, first(create(stake, 200), checked(thief, thief), send(thief), setUpStake(me)).level)
        // It takes the SOL and the owners of another stake account.
        assertEquals(Level.WARNING, first(create(stake, 200), ix(stake, le(3, 4) + le(5, 8), key(70), fresh, thief), setUpStake(me)).level)
    }

    @Test
    fun `giving away the right to withdraw a stake is a warning`() {
        val staker = le(0, 4)
        val withdrawer = le(1, 4)
        fun all(kind: ByteArray, to: SolanaPublicKey) = listOf(
            ix(stake, le(1, 4) + to.bytes + kind, fresh, clock, me),
            ix(stake, le(1, 4) + to.bytes + kind, fresh, me),
            ix(stake, le(8, 4) + to.bytes + kind + seed + system.bytes, fresh, me, clock),
            ix(stake, le(10, 4) + kind, fresh, clock, me, to),
            ix(stake, le(10, 4) + kind, fresh, me, to),
            ix(stake, le(11, 4) + kind + seed + system.bytes, fresh, me, clock, to),
            ix(stake, le(11, 4) + kind + seed + system.bytes, fresh, me, to),
        )
        for (give in all(withdrawer, thief)) {
            val alert = check(give).single()
            assertEquals(Level.WARNING to given, alert.level to alert.action, alert.message)
            assertEquals(listOf(thief, fresh), alert.addresses)
        }
        assertContains(check(all(withdrawer, thief).first(), texts = GuardTexts.FR).single().message, "cette adresse pourra prendre ses SOL")
        // The rest is said as before: not checked in detail.
        for (other in all(staker, thief) + all(withdrawer, me)) assertEquals("unknown.program.named", check(other).single().action)
        assertEquals("unknown.program.named", check(ix(stake, le(1, 4) + thief.bytes + withdrawer, fresh, clock, key(50))).single().action)
        assertEquals("unknown.program.named", check(ix(stake, le(10, 4) + withdrawer, fresh, me)).single().action)
        assertEquals("unknown.program.named", check(ix(stake, byteArrayOf(1), fresh, me)).single().action)
        // The vault's, the second time through a copy from a table that stands where the clock may be.
        assertEquals(listOf(Level.WARNING), levels(given, proposal(ix(stake, le(1, 4) + thief.bytes + withdrawer, fresh, clock, vault))))
        assertEquals(listOf(Level.WARNING), levels(given, proposal(ix(stake, le(10, 4) + withdrawer, fresh, table, thief, vault))))
    }

    @Test
    fun `a stake account emptied before it is set up in my name is a warning`() {
        // Until it is set up, the key of the account is enough to take what it holds.
        fun checked() = ix(stake, le(9, 4), fresh, me, me)
        for (tag in listOf(3L, 4L)) for (setUp in listOf(checked(), setUpStake(me))) {
            val emptied = ix(stake, le(tag, 4) + le(big - 1, 8), fresh, thief, fresh)
            assertEquals(Level.WARNING, first(create(stake, 200), emptied, setUp).level)
            assertEquals(Level.WARNING, payment(send(), createPrefunded(stake, 200), emptied, setUp).level)
            // Afterwards my signature is needed; and another stake account does not matter.
            assertEquals(Level.INFO, first(create(stake, 200), setUp, emptied).level)
            assertEquals(Level.INFO, first(create(stake, 200), ix(stake, le(tag, 4) + le(5, 8), key(70), key(71), me), setUp).level)
        }
        // Another one set up in between, with the rent account from a table.
        val other = ix(stake, le(0, 4) + vault.bytes + vault.bytes + ByteArray(48), key(42), table)
        val mine = ix(stake, le(0, 4) + vault.bytes + vault.bytes + ByteArray(48), fresh, table)
        assertEquals(Level.INFO, first(proposal(create(stake, 200, vault), other, mine)).level)
    }

    @Test
    fun `an account set up for the vault does not hide another one left open`() {
        val open = createPrefunded(token, 165)
        val good = arrayOf(createPrefunded(token, 165, key(42)), setUp(vault, account = key(42)))
        val pay = send(vault, table)
        val limit = Squads.SpendingLimitUse(key(6), vault, key(33), key(34), table, system, null, null, null, null, big.toULong(), 9u, null).toInstruction()
        for (paid in listOf(pay, limit)) for (content in listOf(arrayOf(open, *good, paid), arrayOf(paid, *good, open), arrayOf(*good, open, paid))) {
            val alert = check(proposal(*content)).single { it.action == "sol.send" || it.action == "squads.spendingLimitUse" }
            assertEquals(Level.WARNING, alert.level, alert.message)
            // It is not known to be that account.
            assertContains(alert.message, "which may be an account opened for the program Token")
        }
        assertEquals(Level.INFO, check(proposal(*good, pay)).single { it.action == "sol.send" }.level)
    }

    @Test
    fun `the sentences name the right program and whose SOL it is`() {
        assertContains(payment(send(), allocate(165), assign(token)).message, "opened for the program Token")
        assertContains(payment(allocate(165), assign(token), send()).message, "opened for the program Token")
        fun limit(member: SolanaPublicKey = me) =
            Squads.SpendingLimitUse(multisig, member, key(33), vault, fresh, system, null, null, null, null, big.toULong(), 9u, null).toInstruction()
        fun said(vararg ixs: TransactionInstruction) = check(*ixs).single { it.action == "squads.spendingLimitUse" }
        val open = said(limit(), createPrefunded(token, 165))
        assertContains(open.message, "Spends 1000 SOL from the vault")
        assertEquals(said(limit()).values, open.values.take(2))
        for (owner in listOf(me, vault)) assertEquals(Level.INFO, said(limit(), createPrefunded(token, 165), setUp(owner)).level)
        assertEquals(Level.WARNING, said(limit(), createPrefunded(token, 165), setUp(thief)).level)
        val seeded = check(sendWithSeed(), createPrefunded(token, 165)).first()
        assertEquals(check(sendWithSeed()).first().values, seeded.values.take(4))
    }
}
