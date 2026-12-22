package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.InternalExplainApi

/**
 * Mainnet programs that can be called by name. Being listed says which program it is, not that a call to it is
 * harmless: the guard does not read their instructions.
 */
@InternalExplainApi
public object KnownPrograms {
    private const val ANZA_IDS = "https://raw.githubusercontent.com/anza-xyz/solana-sdk/master/sdk-ids/src/lib.rs"

    // The ids the simulation module needs. The sources of the first three are in ProgramIds.kt.
    public const val SYSTEM_PROGRAM: String = SYSTEM
    public const val TOKEN_PROGRAM: String = TOKEN
    public const val TOKEN_2022_PROGRAM: String = TOKEN_2022
    public const val SQUADS_PROGRAM: String = SQUADS
    // https://raw.githubusercontent.com/anza-xyz/solana-sdk/master/sdk-ids/src/lib.rs
    public const val ADDRESS_LOOKUP_TABLE_PROGRAM: String = "AddressLookupTab1e1111111111111111111111111"

    /** Program id, name, and the official source the id was copied from. */
    internal val all: List<Triple<String, String, String>> = listOf(
        Triple(
            "JUP6LkbZbjS1jKKwapdHNy74zcZ3tLUZoi5QNyVTaV4", "Jupiter v6",
            "https://developers.jup.ag/docs/swap/routing/rfq/v2/streaming.md",
        ),
        Triple("Stake11111111111111111111111111111111111111", "Solana Stake", ANZA_IDS),
        Triple(ADDRESS_LOOKUP_TABLE_PROGRAM, "Solana Address Lookup Table", ANZA_IDS),
        Triple(
            "metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s", "Metaplex Token Metadata",
            "https://www.metaplex.com/docs/smart-contracts/token-metadata/llms-full.txt",
        ),
    )

    private val byId = all.associate { (id, name, _) -> id to name }

    /** The name of the program [programId], or null if it is not one of the listed ones. */
    internal fun name(programId: SolanaPublicKey): String? = byId[programId.base58()]
}
