// SPL Token and Token-2022: what an instruction of theirs can do to the wallet.
// The layouts read by hand here were checked against the program sources:
// https://github.com/solana-program/token/tree/a33cf713bb4372a7fdfd530deb43d72db6c5b939/pinocchio/program/src
// https://github.com/solana-program/token-2022/blob/23050008d15d60009e59f751df398b20ee801fa8/program/src/processor.rs
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.generated.token.instructions.parseTokenInstruction
import io.github.solanachetis.explain.generated.token.types.AuthorityType

// The first data byte of a batch, in both programs.
private const val BATCH: Byte = -1

internal fun isTokenBatch(ix: TransactionInstruction) =
    ix.data.firstOrNull() == BATCH && ix.programId.base58().let { it == TOKEN || it == TOKEN_2022 }

/**
 * Whether [ix] is a token instruction that can never take anything from an account, or give a permission over it:
 * setting up what holds nothing yet (the program refuses an account already in use), returning a value, or SyncNative,
 * which only records as tokens the SOL already in a wrapped SOL account.
 * https://github.com/solana-program/token/blob/a33cf713bb4372a7fdfd530deb43d72db6c5b939/pinocchio/program/src/processor/sync_native.rs
 * https://github.com/solana-program/token-2022/blob/23050008d15d60009e59f751df398b20ee801fa8/program/src/processor.rs
 */
internal fun canMoveNothing(ix: TransactionInstruction): Boolean = when (parseToken(ix)) {
    is Token.SyncNative, is Token.InitializeImmutableOwner,
    is Token.InitializeAccount, is Token.InitializeAccount2, is Token.InitializeAccount3,
    is Token.InitializeMint, is Token.InitializeMint2, is Token.InitializeMultisig, is Token.InitializeMultisig2,
    is Token.GetAccountDataSize, is Token.AmountToUiAmount, is Token.UiAmountToAmount,
    -> true
    else -> false
}

/** In whose name [ix] sets up a token account or a mint. Null for anything else, a group of signers included. */
internal fun tokenSetUpFor(ix: TransactionInstruction): SolanaPublicKey? = when (val t = parseToken(ix)) {
    is Token.InitializeAccount -> t.owner
    is Token.InitializeAccount2 -> t.owner
    is Token.InitializeAccount3 -> t.owner
    is Token.InitializeMint -> t.mintAuthority
    is Token.InitializeMint2 -> t.mintAuthority
    else -> null
}

/** Who will be able to close the Token-2022 mint that [ix] prepares (InitializeMintCloseAuthority), if anyone. */
internal fun mintCloseAuthority(ix: TransactionInstruction): SolanaPublicKey? {
    val d = ix.data
    if (ix.programId.base58() != TOKEN_2022 || d.size < 34 || d[0].toInt() != 25 || d[1].toInt() == 0) return null
    return SolanaPublicKey(d.copyOfRange(2, 34))
}

internal fun Run.tokenRules(ix: TransactionInstruction, me: SolanaPublicKey, out: Findings) {
    if (ix.data.firstOrNull() == BATCH) return batch(ix, me, out)
    // A transfer of a mint with a hook takes more accounts than the four of its own, and runs the mint's program:
    // https://github.com/solana-program/token-2022/blob/23050008d15d60009e59f751df398b20ee801fa8/program/src/processor.rs
    // The confidential transfers run it too; they are already said unchecked, as extensions.
    fun sayHook() {
        if (ix.programId.base58() == TOKEN_2022 && ix.accounts.size > 4) out.say(Level.UNCHECKED, "t22.hook")
    }
    val t = parseToken(ix) ?: return when (ix.programId.base58()) {
        TOKEN_2022 -> when (val extension = parseToken2022Extension(ix)) {
            null -> out.say(Level.UNCHECKED, "token2022.unreadable")
            else -> {
                if (extension is Token2022Ix.TransferCheckedWithFee) sayHook()
                extension(extension, me, out)
            }
        }
        else -> out.say(Level.WARNING, "token.unreadable")
    }
    fun signs(authority: SolanaPublicKey, signers: List<SolanaPublicKey>) = out.signs(me, authority, signers)
    // A token account set up in another name: what goes into it belongs to that name.
    fun setUp(account: SolanaPublicKey, owner: SolanaPublicKey) {
        if (!owner.same(me)) out.say(Level.WARNING, "account.init.other", short(account), short(owner))
    }
    // Every type is listed, so that a new generated one does not compile until someone decides what it says.
    when (t) {
        is Token.SetAuthority -> if (signs(t.owner, t.multiSigners)) {
            val to = t.newAuthority
            when {
                to == null -> out.say(Level.WARNING, "auth.removed", authority(t.authorityType), short(t.owned))
                to.same(me) -> out.say(Level.INFO, "auth.kept", authority(t.authorityType), short(t.owned))
                t.authorityType == AuthorityType.ACCOUNT_OWNER ->
                    out.say(Level.DANGER, "auth.owner.given", short(t.owned), short(to))
                t.authorityType == AuthorityType.CLOSE_ACCOUNT ->
                    out.say(Level.WARNING, "auth.close.given", short(to), short(t.owned))
                else -> out.say(Level.WARNING, "auth.given", authority(t.authorityType), short(t.owned), short(to))
            }
        }
        is Token.Approve -> if (signs(t.owner, t.multiSigners)) approve(t.delegate, t.source, t.amount, null, out)
        is Token.ApproveChecked -> if (signs(t.owner, t.multiSigners)) approve(t.delegate, t.source, t.amount, t, out)
        is Token.Revoke -> out.say(Level.INFO, "revoke", short(t.source))
        is Token.CloseAccount -> if (signs(t.owner, t.multiSigners)) {
            if (t.destination.same(me)) out.say(Level.INFO, "close.back", short(t.account))
            else out.say(Level.WARNING, "close.elsewhere", short(t.account), short(t.destination))
        }
        is Token.Transfer -> if (signs(t.authority, t.multiSigners)) {
            out.say(Level.INFO, "transfer", units(t.amount, null), short(t.source), short(t.destination))
        }
        is Token.TransferChecked -> {
            sayHook()
            if (signs(t.authority, t.multiSigners)) {
                out.say(Level.INFO, "transfer.checked", tokens(t.amount, t.mint, t.decimals.toInt()), short(t.destination))
            }
        }
        is Token.Burn -> if (signs(t.authority, t.multiSigners)) {
            out.say(Level.WARNING, "burn", units(t.amount, null), short(t.account))
        }
        is Token.BurnChecked -> if (signs(t.authority, t.multiSigners)) {
            out.say(Level.WARNING, "burn.checked", tokens(t.amount, t.mint, t.decimals.toInt()))
        }
        is Token.MintTo -> if (signs(t.mintAuthority, t.multiSigners)) {
            out.say(Level.WARNING, "mint.to", units(t.amount, null), short(t.token))
        }
        is Token.MintToChecked -> if (signs(t.mintAuthority, t.multiSigners)) {
            out.say(Level.WARNING, "mint.to", tokens(t.amount, t.mint, t.decimals.toInt()), short(t.token))
        }
        is Token.FreezeAccount -> if (signs(t.owner, t.multiSigners)) out.say(Level.WARNING, "freeze", short(t.account))
        is Token.ThawAccount -> if (signs(t.owner, t.multiSigners)) out.say(Level.INFO, "thaw", short(t.account))
        is Token.UnwrapLamports -> if (signs(t.authority, t.multiSigners)) {
            val amount = t.amount?.let { sol(it) } ?: tx.t("unwrap.all")
            if (t.destination.same(me)) out.say(Level.INFO, "unwrap.back", amount, short(t.source))
            else out.say(Level.WARNING, "unwrap.elsewhere", amount, short(t.source), short(t.destination))
        }
        is Token.WithdrawExcessLamports -> if (signs(t.authority, t.multiSigners)) {
            if (t.destination.same(me)) out.say(Level.INFO, "lamports.excess.back", short(t.source))
            else out.say(Level.WARNING, "lamports.excess.elsewhere", short(t.source), short(t.destination))
        }
        is Token.InitializeAccount -> setUp(t.account, t.owner)
        is Token.InitializeAccount2 -> setUp(t.account, t.owner)
        is Token.InitializeAccount3 -> setUp(t.account, t.owner)
        // Quiet: a new mint or signer group holds nothing of the wallet's yet.
        is Token.InitializeMint, is Token.InitializeMint2, is Token.InitializeMultisig, is Token.InitializeMultisig2 -> Unit
        // Quiet: they restrict an account being set up, update a recorded amount, or only return a value.
        is Token.InitializeImmutableOwner, is Token.SyncNative, is Token.GetAccountDataSize,
        is Token.AmountToUiAmount, is Token.UiAmountToAmount,
        -> Unit
        // Read by [batch] before the parser is called; if it ever gets here, it was not checked.
        is Token.Batch -> out.say(Level.WARNING, "token.batch.unreadable")
    }
}

private fun Run.batch(ix: TransactionInstruction, me: SolanaPublicKey, out: Findings) {
    val (inner, whole) = readBatch(ix)
    inner.forEach { guarded(out) { tokenRules(it, me, out) } }
    if (!whole) out.say(Level.WARNING, "token.batch.unreadable")
}

/**
 * The instructions of a batch run one after the other under the same program id: for each, its number of accounts,
 * its data length, its data; the accounts are taken in turn from the batch's list. Both programs refuse an empty
 * one and a batch inside a batch. Returns what could be read, and whether that was all of it.
 */
internal fun readBatch(ix: TransactionInstruction): Pair<List<TransactionInstruction>, Boolean> {
    val data = ix.data
    val inner = ArrayList<TransactionInstruction>()
    var at = 1
    var account = 0
    do {
        if (at + 2 > data.size) return inner to false
        val accounts = data[at].toInt() and 0xFF
        val length = data[at + 1].toInt() and 0xFF
        if (length == 0 || at + 2 + length > data.size || account + accounts > ix.accounts.size || data[at + 2] == BATCH) {
            return inner to false
        }
        inner += TransactionInstruction(
            ix.programId, ix.accounts.subList(account, account + accounts), data.copyOfRange(at + 2, at + 2 + length),
        )
        at += 2 + length
        account += accounts
    } while (at < data.size)
    return inner to true
}

/** The generated parser wants every byte read; the programs often don't, so it is tried again without the rest. */
private fun parseToken(ix: TransactionInstruction): Token? {
    parseTokenInstruction(ix, programId = ix.programId)?.let { return it }
    val length = lengthRead(ix.data, ix.programId.base58() == TOKEN_2022) ?: return null
    if (length >= ix.data.size) return null
    return parseTokenInstruction(TransactionInstruction(ix.programId, ix.accounts, ix.data.copyOf(length)), ix.programId)
}

/**
 * How many bytes of [d] the program reads, when it accepts more after them; null when it does not. The Token program
 * always does (pinocchio/program/src/processor/mod.rs, `unpack_amount`). Token-2022 wants the exact length of the
 * instructions that carry only an amount, decimals, an address or a number of signers (`decode_instruction_data`):
 * https://github.com/solana-program/token-2022/blob/23050008d15d60009e59f751df398b20ee801fa8/interface/src/instruction.rs
 */
private fun lengthRead(d: ByteArray, token2022: Boolean): Int? {
    // An optional value: one byte saying whether it is there, then the value.
    fun option(at: Int, size: Int) = d.getOrNull(at)?.let { if (it.toInt() == 0) at + 1 else at + 1 + size }
    return when (d.firstOrNull()?.toInt()) {
        0, 20 -> option(34, 32)
        1, 5, 9, 10, 11, 17, 21, 22, 38 -> 1
        6 -> option(2, 32)
        45 -> option(1, 8)
        2, 19 -> 2.takeUnless { token2022 }
        3, 4, 7, 8, 23 -> 9.takeUnless { token2022 }
        12, 13, 14, 15 -> 10.takeUnless { token2022 }
        16, 18 -> 33.takeUnless { token2022 }
        else -> null
    }
}

private fun Run.extension(e: Token2022Ix, me: SolanaPublicKey, out: Findings) {
    fun signs(authority: SolanaPublicKey, signers: List<SolanaPublicKey>) = out.signs(me, authority, signers)
    when (e) {
        is Token2022Ix.TransferCheckedWithFee -> if (signs(e.authority, e.signers)) {
            val decimals = e.decimals.toInt()
            out.say(
                Level.INFO, "t22.transferWithFee",
                tokens(e.amount, e.mint, decimals), short(e.destination), tokens(e.fee, e.mint, decimals),
            )
        }
        is Token2022Ix.CpiGuard -> if (signs(e.owner, e.signers)) {
            if (e.enable) out.say(Level.INFO, "t22.cpiGuard.enabled", short(e.account))
            else out.say(Level.WARNING, "t22.cpiGuard.disabled", short(e.account))
        }
        is Token2022Ix.Reallocate -> {
            // Paying for an account that may be someone else's comes before an owner that may only be me.
            val mine = e.owner.same(me) || e.signers.any { it.same(me) }
            if (!mine && out.isMe(e.payer, me)) {
                out.say(Level.WARNING, "t22.reallocate.other", short(e.account), short(e.owner), action = "t22.reallocate")
            } else if (signs(e.owner, e.signers)) out.say(Level.INFO, "t22.reallocate", short(e.account))
        }
        is Token2022Ix.Other -> out.say(Level.UNCHECKED, "t22.extension.unchecked")
    }
}

/** [checked] is the instruction when it names the mint (ApproveChecked). */
private fun Run.approve(delegate: SolanaPublicKey, source: SolanaPublicKey, amount: ULong, checked: Token.ApproveChecked?, out: Findings) {
    if (amount < TransactionGuard.UNLIMITED) {
        val shown = if (checked == null) units(amount, null) else tokens(amount, checked.mint, checked.decimals.toInt())
        out.say(Level.WARNING, "approve.limited", short(delegate), shown, short(source))
    } else if (checked == null) {
        out.say(Level.DANGER, "approve.unlimited", short(delegate), short(source))
    } else {
        out.say(
            Level.DANGER, "approve.unlimited.token", short(delegate), short(source), tokenName(checked.mint),
            action = "approve.unlimited",
        )
    }
}

private fun Run.authority(type: AuthorityType) = tx.t(
    when (type) {
        AuthorityType.MINT_TOKENS -> "authority.mint"
        AuthorityType.FREEZE_ACCOUNT -> "authority.freeze"
        AuthorityType.ACCOUNT_OWNER -> "authority.owner"
        AuthorityType.CLOSE_ACCOUNT -> "authority.close"
    },
)
