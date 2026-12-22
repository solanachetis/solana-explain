package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.test.Test
import kotlin.test.assertEquals

/** The associated token account program: who pays for the account, and whose it is. */
class AssociatedTokenTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val other = key(2)
    private val account = key(3)
    private val unknownMint = key(4)
    private val multisig = key(5)
    private val vault = vaultOf(multisig)
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val program = SolanaPublicKey.from("ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL")

    private val create = byteArrayOf(0)
    private val createIdempotent = byteArrayOf(1)

    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }

    private fun ix(
        payer: SolanaPublicKey, owner: SolanaPublicKey, mint: SolanaPublicKey = usdc, data: ByteArray = createIdempotent, accounts: Int = 6,
    ) = TransactionInstruction(
        program,
        listOf(
            AccountMeta(payer, true, true), AccountMeta(account, false, true), AccountMeta(owner, false, false),
            AccountMeta(mint, false, false), AccountMeta(system, false, false), AccountMeta(token, false, false),
        ).take(accounts),
        data,
    )

    private fun inVault(ix: TransactionInstruction) = Squads.VaultTransactionCreate(
        multisig, key(41), me, me, system,
        VaultTransactionCreateArgs(0u, 0u, VaultMessage.compile(vault, listOf(ix)).encode(), null),
    ).toInstruction()

    private fun one(ix: TransactionInstruction, texts: GuardTexts = GuardTexts.EN): Alert =
        TransactionGuard.check(listOf(ix), me, texts).single()

    @Test
    fun `says who pays and whose account it is`() {
        for ((payer, owner) in listOf(me to other, me to me, other to me, other to key(6))) {
            fun name(k: SolanaPublicKey, you: String) = if (k == me) you else short(k)
            for (data in listOf(ByteArray(0), create, createIdempotent)) {
                val alert = one(ix(payer, owner, data = data))
                val unless = if (data.contentEquals(createIdempotent)) ", unless it already exists" else ""
                assertEquals(
                    "Creates a token account for ${name(owner, "YOU")}, to hold USDC$unless. The SOL deposit it needs is " +
                        "paid by ${name(payer, "YOU")} and goes to the owner of that account.",
                    alert.message,
                )
                assertEquals(Level.INFO to "ata.create", alert.level to alert.action)
                assertEquals(listOf(owner, usdc, payer), alert.addresses)
            }
        }
        assertEquals(
            "Crée un compte de jetons pour ${short(other)}, qui contiendra des jetons non reconnus (${short(unknownMint)}). " +
                "La caution en SOL qu'il demande est payée par TOI et revient au propriétaire de ce compte.",
            one(ix(me, other, unknownMint, create), GuardTexts.FR).message,
        )
    }

    @Test
    fun `a vault that pays is said`() {
        val alert = one(inVault(ix(vault, other)))
        assertEquals(
            "If approved, the vault: Creates a token account for ${short(other)}, to hold USDC, unless it already exists. " +
                "The SOL deposit it needs is paid by the vault itself and goes to the owner of that account.",
            alert.message,
        )
    }

    @Test
    fun `anything else of this program is unchecked`() {
        fun others(who: SolanaPublicKey) = listOf(
            ix(who, who, data = byteArrayOf(2)), // RecoverNested
            ix(who, who, data = byteArrayOf(3, 1, 0, 0, 40, 0, 0)), // CreateWithArgs
            ix(who, who, data = byteArrayOf(9)), ix(who, who, data = byteArrayOf(1, 0)), ix(who, who, accounts = 5),
        )
        for (alert in others(me).map { one(it) } + others(vault).map { one(inVault(it)) }) {
            assertEquals(Level.UNCHECKED to "ata.unchecked", alert.level to alert.action)
        }
    }
}
