package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.ConfigAction
import io.github.solanachetis.explain.generated.squads.types.Member
import io.github.solanachetis.explain.generated.squads.types.Permissions
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.generated.token.types.AuthorityType
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a proposal would make the vault do is never told as if it were the wallet's own funds and accounts. */
class VaultWordingTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val vault = vaultOf(key(4))
    private val other = key(66)
    private val account = key(2)
    private val mint = key(3)
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val t22 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
    private val none = emptyList<SolanaPublicKey>()

    // "you", "your", "yours"; "tu", "te", "t'", "toi", "ton", "ta", "tes", "tien", "tienne" as whole words.
    private val secondPerson = Regex(
        "(?<!\\p{L})(you|your|yours|tu|te|toi|ton|ta|tes|tien|tienne|t(?=['’]))(?!\\p{L})",
        RegexOption.IGNORE_CASE,
    )

    private fun le(value: ULong, size: Int) = ByteArray(size) { (value shr (8 * it)).toByte() }
    private fun u32(v: Int) = le(v.toULong(), 4)
    private fun u64(v: ULong) = le(v, 8)
    private fun seed(s: String) = u64(s.length.toULong()) + s.encodeToByteArray()
    private fun sys(data: ByteArray, vararg accounts: SolanaPublicKey) =
        TransactionInstruction(system, accounts.map { AccountMeta(it, false, true) }, data)
    private fun ext(data: ByteArray, vararg accounts: SolanaPublicKey) =
        TransactionInstruction(t22, accounts.map { AccountMeta(it, false, true) }, data)

    private val tokenInstructions = listOf(
        Token.Transfer(account, other, vault, 1uL, none),
        Token.Approve(account, other, vault, 1uL, none),
        Token.Approve(account, other, vault, ULong.MAX_VALUE, none),
        Token.ApproveChecked(account, usdc, other, vault, ULong.MAX_VALUE, 6u, none),
        Token.Revoke(account, vault, none),
        Token.SetAuthority(account, vault, AuthorityType.ACCOUNT_OWNER, other, none),
        Token.SetAuthority(account, vault, AuthorityType.ACCOUNT_OWNER, vault, none),
        Token.SetAuthority(account, vault, AuthorityType.CLOSE_ACCOUNT, other, none),
        Token.SetAuthority(mint, vault, AuthorityType.MINT_TOKENS, other, none),
        Token.SetAuthority(mint, vault, AuthorityType.MINT_TOKENS, null, none),
        Token.MintTo(mint, account, vault, 1uL, none),
        Token.Burn(account, mint, vault, 1uL, none),
        Token.BurnChecked(account, mint, vault, 1uL, 6u, none),
        Token.CloseAccount(account, vault, vault, none),
        Token.CloseAccount(account, other, vault, none),
        Token.FreezeAccount(account, mint, vault, none),
        Token.ThawAccount(account, mint, vault, none),
        Token.TransferChecked(account, usdc, other, vault, 1uL, 6u, none),
        Token.InitializeAccount3(account, mint, other),
        Token.UnwrapLamports(account, vault, vault, null, none),
        Token.UnwrapLamports(account, other, vault, 1uL, none),
        Token.WithdrawExcessLamports(account, vault, vault, none),
        Token.WithdrawExcessLamports(account, other, vault, none),
    ).map { it.toInstruction() }

    private val extensionInstructions = listOf(
        ext(byteArrayOf(26, 1) + u64(5uL) + byteArrayOf(6) + u64(1uL), account, usdc, other, vault),
        ext(byteArrayOf(34, 0), account, vault),
        ext(byteArrayOf(34, 1), account, vault),
        ext(byteArrayOf(29, 11, 0), account, me, system, vault),
        ext(byteArrayOf(29, 11, 0), account, vault, system, other),
        ext(byteArrayOf(27, 0)),
    )

    private val systemInstructions = listOf(
        sys(u32(0) + u64(1uL) + u64(0uL) + system.bytes, vault, account),
        sys(u32(0) + u64(1uL) + u64(0uL) + other.bytes, vault, account),
        sys(u32(0) + u64(1uL) + u64(0uL) + system.bytes, other, account),
        sys(u32(0) + u64(1uL) + u64(0uL) + system.bytes, vault, vault),
        sys(u32(1) + other.bytes, vault),
        sys(u32(1) + other.bytes, account),
        sys(u32(2) + u64(1uL), vault, other),
        sys(u32(2) + u64(1uL), account, other),
        sys(u32(3) + other.bytes + seed("a") + u64(1uL) + u64(0uL) + system.bytes, vault, account, other),
        sys(u32(4), account, other, vault),
        sys(u32(5) + u64(1uL), account, vault, other, other, vault),
        sys(u32(5) + u64(1uL), account, other, other, other, vault),
        sys(u32(6) + other.bytes, vault, other, other),
        sys(u32(6) + other.bytes, account, other, other),
        sys(u32(7) + vault.bytes, account, vault),
        sys(u32(7) + other.bytes, account, vault),
        sys(u32(8) + u64(80uL), vault),
        sys(u32(9) + vault.bytes + seed("a") + u64(80uL) + other.bytes, account, vault),
        sys(u32(9) + other.bytes + seed("a") + u64(80uL) + other.bytes, vault, other),
        sys(u32(10) + vault.bytes + seed("a") + other.bytes, account, vault),
        sys(u32(10) + other.bytes + seed("a") + other.bytes, account, other),
        sys(u32(11) + u64(1uL) + seed("a") + system.bytes, account, vault, other),
        sys(u32(11) + u64(1uL) + seed("a") + system.bytes, account, other, vault),
        sys(u32(13) + u64(1uL) + u64(0uL) + system.bytes, account, vault),
        sys(u32(13) + u64(1uL) + u64(80uL) + system.bytes, vault, other),
        sys(u32(99)),
    )

    private val others = listOf(
        TransactionInstruction(other, listOf(AccountMeta(vault, true, true)), byteArrayOf(9)),
        TransactionInstruction(SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"), emptyList(), byteArrayOf(-1)),
        Squads.MultisigCreateV2(key(20), key(21), key(4), key(22), vault, system, null, 1u, listOf(Member(other, Permissions(7u))), 0u, null, null)
            .toInstruction(),
        Squads.ConfigTransactionCreate(key(4), key(30), vault, vault, system, listOf(ConfigAction.RemoveMember(vault)), null).toInstruction(),
        Squads.ProposalCreate(key(4), key(31), vault, vault, system, 1uL, false).toInstruction(),
        Squads.TransactionBufferClose(key(4), key(42), vault).toInstruction(),
        Squads.VaultTransactionAccountsClose(key(4), key(31), key(32), vault, system).toInstruction(),
        Squads.MultisigCreate(vault).toInstruction(),
    )

    private fun inVault(ix: TransactionInstruction) = Squads.VaultTransactionCreate(
        key(4), key(41), me, me, system,
        VaultTransactionCreateArgs(0u, 0u, VaultMessage.compile(vault, listOf(ix)).encode(), null),
    ).toInstruction()

    @Test
    fun `no sentence about a vault speaks of you or yours`() {
        for (texts in listOf(GuardTexts.EN, GuardTexts.FR)) {
            for (ix in tokenInstructions + extensionInstructions + systemInstructions + others) {
                val alerts = TransactionGuard.check(listOf(inVault(ix)), me, texts)
                assertTrue(alerts.isNotEmpty(), "${ix.data.toList()}")
                for (alert in alerts) {
                    assertTrue(alert.inVault, alert.message)
                    assertFalse(secondPerson.containsMatchIn(alert.message), alert.message)
                    assertFalse(alert.values.any { secondPerson.containsMatchIn(it) }, "${alert.values} in ${alert.message}")
                }
            }
        }
    }

    /** Catches a new sentence that would reach a vault without a wording of its own. */
    @Test
    fun `every sentence that speaks to the user has a vault wording`() {
        // Only ever said about the wallet or the transaction itself; who.* are swapped for who.vault by the code.
        val neverAboutAVault = setOf("tx.unreadable", "nothing.recognized", "fee.priority.high", "who.yours", "who.you", "squads.vault.yourSignature", "squads.wallet.prefix", "squads.proposal.prefix") +
            // What the simulation shows is only ever about the wallet's own accounts.
            setOf("sim.approve.unlimited", "sim.approve.limited", "sim.owner.changed", "sim.close.given", "sim.assign", "sim.assign.account", "sim.loss.only",
                "sim.approve.all", "sim.close.given.wsol", "sim.nonce", "sim.wallet.data")
        for (texts in listOf(GuardTexts.EN, GuardTexts.FR)) {
            for (key in texts.keys - neverAboutAVault) {
                val sentence = texts.t(key, "x", "x", "x", "x", "x")
                if (!secondPerson.containsMatchIn(sentence)) continue
                assertFalse(key.endsWith(".vault"), "${texts.lang} $key: $sentence")
                assertTrue("$key.vault" in texts.keys, "${texts.lang} $key: $sentence")
            }
        }
    }

    @Test
    fun `the same approve is told apart when it is the vault's`() {
        fun approve(owner: SolanaPublicKey) = Token.Approve(account, other, owner, ULong.MAX_VALUE, none).toInstruction()
        val direct = TransactionExplainer.explain(LegacyTransaction.compile(me, key(9), listOf(approve(me))), me).lines.single()
        val proposed = TransactionExplainer.explain(LegacyTransaction.compile(me, key(9), listOf(inVault(approve(vault)))), me)
            .lines.single()
        assertEquals("approve.unlimited", direct.action)
        assertEquals(direct.action, proposed.action)
        assertFalse(direct.inVault)
        assertTrue(proposed.inVault)
    }
}
