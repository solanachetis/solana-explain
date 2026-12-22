package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.generated.squads.pdas.findVaultPda
import kotlinx.coroutines.runBlocking

/** The address of the vault [index] of [multisig], derived by the generated client. */
internal fun vaultOf(multisig: SolanaPublicKey, index: Int = 0): SolanaPublicKey =
    runBlocking { SolanaPublicKey(findVaultPda(multisig, index.toUByte()).bytes) }
