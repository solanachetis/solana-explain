package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey

/** A mainnet token the library may call by name. [source] is the official page [mint] was copied from. */
internal data class KnownToken(val mint: String, val symbol: String, val decimals: Int, val source: String)

/**
 * The only tokens ever called by name, recognised by the exact address of their mint. Names that tokens give
 * themselves (their metadata) are never read: anyone can create a token called "USDC".
 */
public object KnownTokens {
    // Decimals were read from each mint account on mainnet.
    internal val all: List<KnownToken> = listOf(
        KnownToken(
            "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", "USDC", 6,
            "https://developers.circle.com/stablecoins/usdc-contract-addresses",
        ),
        KnownToken("Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB", "USDT", 6, "https://tether.to/en/supported-protocols/"),
        // Wrapped SOL: "wSOL", so that it is not mistaken for the SOL held directly by the wallet.
        KnownToken("So11111111111111111111111111111111111111112", "wSOL", 9, "https://www.solana-program.com/docs/token"),
        KnownToken(
            "SKRbvo6Gf7GondiT3BbTfuRDPqLWei4j2Qy2NPGZhW3", "SKR", 6,
            "https://docs.solanamobile.com/solana-mobile-stack/skr.md",
        ),
    )

    private val byMint = all.associateBy { it.mint }

    /** The name of the token [mint], or null if it is not one of the known ones. */
    public fun symbol(mint: SolanaPublicKey): String? = byMint[mint.base58()]?.symbol

    /** The decimals of the token [mint], or null if it is not one of the known ones. */
    public fun decimals(mint: SolanaPublicKey): Int? = byMint[mint.base58()]?.decimals
}
