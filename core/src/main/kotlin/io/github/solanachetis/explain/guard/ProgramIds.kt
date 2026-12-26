// The programs whose instructions are read.
package io.github.solanachetis.explain.guard

// Each program id below was copied from the official source named above it.
// https://raw.githubusercontent.com/anza-xyz/solana-sdk/master/sdk-ids/src/lib.rs
internal const val SYSTEM = "11111111111111111111111111111111"
// https://www.solana-program.com/docs/token
internal const val TOKEN = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
// Token-2022 keeps the SPL Token instructions (same bytes) and adds its extensions.
// https://www.solana-program.com/docs/token-2022
internal const val TOKEN_2022 = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
// https://github.com/Squads-Protocol/v4/blob/main/README.md
internal const val SQUADS = "SQDS4ep65T869zMMBKyuUq6aD6EgTu8psMjkvj52pCf"
// https://www.solana-program.com/docs/associated-token-account
internal const val ASSOCIATED_TOKEN = "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL"
// https://raw.githubusercontent.com/anza-xyz/solana-sdk/master/sdk-ids/src/lib.rs
internal const val STAKE = "Stake11111111111111111111111111111111111111"
// The three memo ids (versions 4, 3 and 1): https://github.com/solana-program/memo/blob/main/interface/src/lib.rs
// Version 4 only checks the signatures of the accounts it gets and logs the text, as before:
// https://github.com/solana-program/memo/blob/c72a24525ceeef3bbe3eefc769e94a75a31fd9e2/program/src/entrypoint.rs
// Unlike version 3, which cannot change, version 4 can still be replaced by its upgrade authority, the same one as
// Token-2022 (read on mainnet with getAccountInfo, December 2026).
internal val MEMO = setOf(
    "Memo4c2pN8afCj432Lb7RMVKi9PbQnnW7ewFFaV3oAH", "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr",
    "Memo1UhkJRfHyvLMcVucJwxXeuD728EqVDDwQDxFMNo",
)
// Lighthouse: assertions some wallets (Seed Vault Wallet among them) add to make a transaction fail if it does more than shown.
// https://github.com/Jac0xb/lighthouse/blob/main/README.md
internal const val LIGHTHOUSE = "L2TExMFKdjpN9kozasaurPirfHy9P8sbXoAN1qA3S95"
