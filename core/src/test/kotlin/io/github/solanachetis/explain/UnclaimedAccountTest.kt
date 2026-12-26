package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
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
 * SOL put in a new account that a program owns and that nothing sets up: whoever sets it up first takes the SOL, even when
 * the address is derived from the wallet's own key. Every address is made up.
 */
class UnclaimedAccountTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val token2022 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
    private val stake = SolanaPublicKey.from("Stake11111111111111111111111111111111111111")
    private val me = key(1)
    private val vault = key(2)
    private val thief = key(9)
    private val fresh = key(40)
    private val mint = key(41)

    private fun le(n: Long, size: Int) = ByteArray(size) { (n shr (8 * it)).toByte() }
    private fun ix(program: SolanaPublicKey, data: ByteArray, vararg accounts: SolanaPublicKey) =
        TransactionInstruction(program, accounts.map { AccountMeta(it, it == me || it == vault, true) }, data)

    /** 1000 SOL put in [fresh], an address derived from the key of [payer]. */
    private fun create(owner: SolanaPublicKey, space: Long, payer: SolanaPublicKey = me) = ix(
        system, le(3, 4) + payer.bytes + le(1, 8) + "x".encodeToByteArray() + le(1_000_000_000_000, 8) + le(space, 8) + owner.bytes,
        payer, fresh, payer,
    )
    private fun setUp(owner: SolanaPublicKey, program: SolanaPublicKey = token, account: SolanaPublicKey = fresh) =
        ix(program, byteArrayOf(18) + owner.bytes, account, mint)
    private fun created(vararg ixs: TransactionInstruction, texts: GuardTexts = GuardTexts.EN): Alert =
        TransactionGuard.check(ixs.toList(), me, texts).single { it.action == "sys.createAccount" }
    private fun proposal(vararg ixs: TransactionInstruction) = vaultTransactionCreateInstruction(
        key(4), key(5), me, me,
        VaultTransactionCreateArgs(vaultIndex = 0u, ephemeralSigners = 0u, transactionMessage = VaultMessage.compile(vault, ixs.toList()).encode(), memo = null),
    )

    @Test
    fun `SOL put in an account that nothing sets up is a warning`() {
        // Token account, group of signers, mint, stake account, nonce account, and a program that is not known.
        for ((owner, space) in listOf(token to 165L, token to 355L, token2022 to 82L, stake to 200L, system to 80L, key(77) to 10L)) {
            val alert = created(create(owner, space))
            assertEquals(Level.WARNING, alert.level, alert.message)
            assertContains(alert.message, "Takes 1000 SOL out of your wallet")
            assertContains(alert.message, "someone else could take control of it")
        }
        assertContains(created(create(token, 165), texts = GuardTexts.FR).message, "quelqu'un d'autre pourrait en prendre le contrôle")
    }

    @Test
    fun `the same inside a proposal is about the vault`() {
        val alert = created(proposal(create(token, 165, vault)))
        assertEquals(Level.WARNING, alert.level, alert.message)
        assertContains(alert.message, "out of the vault")
        assertEquals(Level.INFO, created(proposal(create(token, 165, vault), setUp(vault))).level)
        // What the transaction itself sets up does not count for what the proposal would do later.
        assertEquals(Level.WARNING, created(proposal(create(token, 165, vault)), setUp(vault)).level)
    }

    @Test
    fun `an account set up in the same transaction for the one who pays stays calm`() {
        assertEquals(Level.INFO, created(create(token, 165), setUp(me)).level)
        assertEquals(Level.INFO, created(create(token, 165), ix(token, byteArrayOf(-1, 2, 33, 18) + me.bytes, fresh, mint)).level)
        assertEquals(Level.INFO, created(create(token, 82), ix(token, byteArrayOf(20, 6) + me.bytes + 0, fresh)).level)
        assertEquals(Level.INFO, created(create(system, 80), ix(system, le(6, 4) + me.bytes, fresh, key(50), key(51))).level)
        assertEquals(Level.INFO, created(create(stake, 200), ix(stake, le(0, 4) + key(60).bytes + me.bytes + ByteArray(48), fresh, key(51))).level)
        // Nothing is left to set up: it stays an ordinary account, under the wallet's own key.
        assertEquals(Level.INFO, created(create(system, 0)).level)
    }

    @Test
    fun `setting it up for someone else, elsewhere or with another program does not count`() {
        assertEquals(Level.WARNING, created(create(token, 165), setUp(thief)).level)
        assertEquals(Level.WARNING, created(create(token, 165), setUp(me, account = key(42))).level)
        assertEquals(Level.WARNING, created(create(token, 165), setUp(me, program = token2022)).level)
        assertEquals(Level.WARNING, created(create(token, 355), ix(token, byteArrayOf(19, 1), fresh, me)).level)
        // Of a stake account, who withdraws counts, not who delegates.
        assertEquals(Level.WARNING, created(create(stake, 200), ix(stake, le(0, 4) + me.bytes + thief.bytes + ByteArray(48), fresh, key(51))).level)
    }

    private fun small(payer: SolanaPublicKey = me) = create(token, 165, payer).let { big ->
        TransactionInstruction(big.programId, big.accounts, big.data.copyOf().also { le(2_039_280, 8).copyInto(it, 4 + 32 + 8 + 1) })
    }
    private fun close(owner: SolanaPublicKey = me) = ix(token, byteArrayOf(9), fresh, owner, owner)
    private fun all(vararg ixs: TransactionInstruction) = TransactionGuard.check(ixs.toList(), me).filter { it.action == "sys.createAccount" }

    @Test
    fun `an account closed and created again has to be set up again`() {
        // The first one was in the name of the wallet, not the second one, which holds the 1000 SOL.
        val both = all(small(), setUp(me), close(), create(token, 165))
        assertEquals(listOf(Level.INFO, Level.WARNING), both.map { it.level })
        assertContains(both.last().message, "Takes 1000 SOL out of your wallet")
        // It was already there before this transaction.
        assertEquals(Level.WARNING, created(setUp(me), close(), create(token, 165)).level)
        // Set up and closed in one batch.
        val inBatch = ix(token, byteArrayOf(-1, 2, 33, 18) + me.bytes + byteArrayOf(3, 1, 9), fresh, mint, fresh, me, me)
        assertEquals(Level.WARNING, created(inBatch, create(token, 165)).level)
        // The very same instruction twice: its place counts, not what it holds.
        val twice = create(token, 165)
        assertEquals(listOf(Level.INFO, Level.WARNING), all(twice, setUp(me), close(), twice).map { it.level })
        // Inside a proposal.
        assertEquals(Level.WARNING, all(proposal(small(vault), setUp(vault), close(vault), create(token, 165, vault))).last().level)
        // Set up again too: nothing to fear.
        assertEquals(listOf(Level.INFO, Level.INFO), all(small(), setUp(me), close(), create(token, 165), setUp(me)).map { it.level })
    }

    @Test
    fun `only the first one to set it up counts`() {
        // The thief takes the 1000 SOL, then leaves an empty account to the wallet.
        val stolen = all(create(token, 165), setUp(thief), close(thief), small(), setUp(me))
        assertEquals(listOf(Level.WARNING, Level.INFO), stolen.map { it.level })
        assertContains(stolen.first().message, "1000 SOL")
    }
}
