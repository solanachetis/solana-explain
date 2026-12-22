package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.ConfigAction
import io.github.solanachetis.explain.generated.squads.types.Member
import io.github.solanachetis.explain.generated.squads.types.Period
import io.github.solanachetis.explain.generated.squads.types.Permissions
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.generated.token.types.AuthorityType
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.squads.VaultMessage
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The full addresses behind what a line shows. */
class AddressesTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val account = key(2)
    private val third = key(3)
    private val multisig = key(4)
    private val other = key(66)
    private val vault = vaultOf(multisig)
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val stake = SolanaPublicKey.from("Stake11111111111111111111111111111111111111")
    private val none = emptyList<SolanaPublicKey>()

    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }
    private fun le(value: ULong, size: Int) = ByteArray(size) { (value shr (8 * it)).toByte() }
    private fun sys(tag: Int, data: ByteArray, vararg accounts: SolanaPublicKey) =
        TransactionInstruction(system, accounts.map { AccountMeta(it, false, true) }, le(tag.toULong(), 4) + data)

    private fun inVault(ix: TransactionInstruction) = Squads.VaultTransactionCreate(
        multisig, key(41), me, me, system,
        VaultTransactionCreateArgs(0u, 0u, VaultMessage.compile(vault, listOf(ix)).encode(), null),
    ).toInstruction()

    private fun lines(ix: TransactionInstruction, language: Language = Language.EN) =
        TransactionExplainer.explain(LegacyTransaction.compile(me, key(9), listOf(ix)), me, language).lines

    /** What [owner], the wallet or a vault, would do, with the addresses its line has to give. */
    private fun cases(owner: SolanaPublicKey): List<Pair<TransactionInstruction, List<SolanaPublicKey>>> {
        val seeded = owner.bytes + le(1uL, 8) + "a".encodeToByteArray()
        return listOf(
            Token.Approve(account, other, owner, ULong.MAX_VALUE, none).toInstruction() to listOf(other, account),
            Token.ApproveChecked(account, usdc, other, owner, ULong.MAX_VALUE, 6u, none).toInstruction() to listOf(other, usdc, account),
            Token.Approve(account, other, owner, 5uL, none).toInstruction() to listOf(other, account),
            Token.ApproveChecked(account, usdc, other, owner, 5uL, 6u, none).toInstruction() to listOf(other, usdc, account),
            Token.ApproveChecked(account, third, other, owner, 5uL, 6u, none).toInstruction() to listOf(other, third, account),
            Token.TransferChecked(account, usdc, other, owner, 1uL, 6u, none).toInstruction() to listOf(usdc, other),
            Token.Transfer(account, other, owner, 1uL, none).toInstruction() to listOf(account, other),
            Token.SetAuthority(account, owner, AuthorityType.ACCOUNT_OWNER, other, none).toInstruction() to listOf(account, other),
            Token.CloseAccount(account, other, owner, none).toInstruction() to listOf(account, other),
            sys(1, other.bytes, owner) to listOf(other),
            sys(2, le(1uL, 8), owner, other) to listOf(other),
            sys(2, le(1uL, 8), third, other) to listOf(third, other),
            sys(0, le(1uL, 8) + le(0uL, 8) + system.bytes, third, account) to listOf(third, account, system),
            sys(8, le(80uL, 8), owner) to listOf(owner),
            sys(9, seeded + le(80uL, 8) + other.bytes, account, owner) to listOf(account, owner, other),
            sys(10, seeded + stake.bytes, account, owner) to listOf(account, owner, stake),
            sys(11, le(1uL, 8) + le(1uL, 8) + "a".encodeToByteArray() + system.bytes, account, owner, other) to listOf(other, account, owner),
            Squads.ConfigTransactionCreate(
                multisig, third, owner, owner, system, listOf(ConfigAction.RemoveMember(owner)), null,
            ).toInstruction() to listOf(owner),
            Squads.ConfigTransactionCreate(
                multisig, third, owner, owner, system,
                listOf(ConfigAction.AddSpendingLimit(third, 0u, usdc, 5uL, Period.DAY, listOf(other), emptyList())), null,
            ).toInstruction() to listOf(usdc),
            Squads.MultisigAddMember(multisig, other, null, null, Member(third, Permissions(7u)), null).toInstruction() to listOf(other, third),
            TransactionInstruction(stake, listOf(AccountMeta(owner, true, true)), byteArrayOf(9)) to listOf(stake),
            TransactionInstruction(other, listOf(AccountMeta(owner, true, true)), byteArrayOf(9)) to listOf(other),
        )
    }

    @Test
    fun `a line gives the full addresses it shows, in reading order, whatever the language`() {
        for ((ix, expected) in cases(me) + cases(vault).map { (ix, expected) -> inVault(ix) to expected }) {
            val line = lines(ix).single()
            assertEquals(expected, line.addresses, line.text)
            val french = lines(ix, Language.FR).single()
            assertEquals(expected, french.addresses, french.text)
            // The shortened ones stand in the sentence in that order, in both languages; the others have a name there.
            for (text in listOf(line.text, french.text)) {
                val shown = Regex("\\w{4}…\\w{4}").findAll(text).map { it.value }.toList()
                assertEquals(expected.map(::short).filter { it in shown }, shown, text)
            }
        }
    }

    @Test
    fun `both languages show the addresses in the same order`() {
        val placeholder = Regex("\\{\\d}")
        val values = Array<Any>(10) { "{$it}" }
        for (key in GuardTexts.EN.keys) {
            fun order(texts: GuardTexts) = placeholder.findAll(texts.t(key, *values)).map { it.value }.distinct().toList()
            assertEquals(order(GuardTexts.EN), order(GuardTexts.FR), key)
        }
    }

    @Test
    fun `an address of an unknown lookup table keeps its place`() {
        val message = byteArrayOf(1, 1, 0, 2) + vault.bytes + system.bytes +
            byteArrayOf(1, 1, 2, 0, 2, 12, 0) + byteArrayOf(2, 0, 0, 0) + le(1uL, 8) +
            byteArrayOf(1) + key(50).bytes + byteArrayOf(1, 7, 0)
        val ix = Squads.VaultTransactionCreate(
            multisig, key(41), me, me, system, VaultTransactionCreateArgs(0u, 0u, message, null),
        ).toInstruction()
        val line = lines(ix).single { it.action == "sol.send" }
        assertEquals(listOf(VaultMessage.FROM_LOOKUP_TABLE), line.addresses)
    }

    @Test
    fun `addresses that look the same are told apart`() {
        // 58^4 more leaves the last four characters as they are.
        val lookAlike = SolanaPublicKey((BigInteger(1, other.bytes) + BigInteger.valueOf(58).pow(4)).toByteArray())
        assertEquals(short(other), short(lookAlike))
        val (line, same) = listOf(other, lookAlike).map { lines(sys(2, le(1uL, 8), me, it)).single() }
        assertEquals(line.text, same.text)
        assertEquals(line.values, same.values)
        assertTrue(line.addresses != same.addresses)
    }

    @Test
    fun `a wallet that does not sign is given in full`() {
        val bytes = LegacyTransaction.compile(other, key(9), listOf(sys(2, le(1uL, 8), other, third)))
        val lines = TransactionExplainer.explain(bytes, me).lines
        assertEquals(listOf(listOf(me), listOf(other, third)), lines.map { it.addresses })
    }
}
