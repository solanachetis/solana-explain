// The System program (SOL).
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.littleEndian
import io.github.solanachetis.explain.squads.VaultMessage
import io.github.solanachetis.explain.u64

// https://github.com/anza-xyz/solana-sdk/blob/master/address/src/lib.rs (MAX_SEED_LEN)
private const val MAX_SEED_LENGTH = 32uL

private const val STAKE = "Stake11111111111111111111111111111111111111"

// Layouts and account order: https://github.com/anza-xyz/solana-sdk/blob/master/system-interface/src/instruction.rs
// The program ignores bytes after what it reads, so only missing bytes or accounts make an instruction
// unreadable: https://github.com/anza-xyz/agave/blob/master/programs/system/src/system_processor.rs
internal fun Run.systemRules(ix: TransactionInstruction, me: SolanaPublicKey, out: Findings) {
    val d = ix.data
    fun unreadable() = out.say(Level.WARNING, "system.unreadable")
    if (d.size < 4) return unreadable()
    fun has(bytes: Int, accounts: Int) = d.size >= bytes && ix.accounts.size >= accounts
    fun account(i: Int) = ix.accounts[i].publicKey
    fun key(at: Int) = SolanaPublicKey(d.copyOfRange(at, at + 32))
    fun lamports(at: Int) = u64(d, at)

    when (littleEndian(d, 0, 4).toLong()) {
        0L -> if (has(52, 2)) created(account(0), account(1), lamports(4), lamports(12), key(20), null, me, out) else unreadable()
        1L -> if (has(36, 1)) {
            val owner = key(4)
            val account = account(0)
            if (out.isMe(account, me)) out.say(Level.DANGER, "assign.mine", short(owner))
            else out.say(Level.WARNING, "assign.other", short(account), short(owner))
        } else out.say(Level.WARNING, "assign.malformed")
        2L -> if (has(12, 2)) {
            val from = account(0)
            val amount = number(lamports(4), 9)
            if (out.isMe(from, me)) out.say(Level.INFO, "sol.send", amount, short(account(1)))
            else out.say(Level.INFO, "sol.move", amount, short(from), short(account(1)))
        } else out.say(Level.WARNING, "sol.malformed")
        3L -> { // base, seed, lamports, space, owner
            val end = seedEnd(d, 36)
            if (end != null && has(end + 48, 2)) {
                created(account(0), account(1), lamports(end), lamports(end + 8), key(end + 16), key(4), me, out)
            } else unreadable()
        }
        // Whoever the authority is, the transaction that starts with this one can be sent at any later time.
        4L -> out.say(Level.WARNING, "sys.nonce.advance")
        5L -> if (has(12, 2)) {
            val to = account(1)
            if (to.same(me)) out.say(Level.INFO, "sys.nonce.withdraw", number(lamports(4), 9), short(to))
            else out.say(Level.WARNING, "sys.nonce.withdraw.elsewhere", number(lamports(4), 9), short(to), action = "sys.nonce.withdraw")
        } else unreadable()
        // Silent when the wallet is the authority: it only sets the account up, under its own control.
        6L -> if (has(36, 1)) {
            val authority = key(4)
            val account = account(0)
            when {
                authority.same(me) -> Unit
                out.isMe(account, me) -> out.say(
                    Level.DANGER, "sys.nonce.initialize.mine", short(account), short(authority), yours(out),
                    action = "sys.nonce.initialize",
                )
                else -> out.say(Level.INFO, "sys.nonce.initialize", short(account), short(authority))
            }
        } else unreadable()
        7L -> if (has(36, 1)) {
            val authority = key(4)
            if (authority.same(me)) {
                out.say(Level.INFO, "sys.nonce.authority.kept", short(account(0)), short(authority), action = "sys.nonce.authority")
            } else out.say(Level.WARNING, "sys.nonce.authority", short(account(0)), short(authority))
        } else unreadable()
        // Silent unless space is reserved on the wallet's own account.
        8L -> if (has(12, 1)) {
            if (out.isMe(account(0), me) && lamports(4) != 0uL) allocated(account(0), out)
        } else unreadable()
        // Also gives the account to a program. Said only if it is the wallet's account or derived from its key.
        9L -> { // base, seed, space, owner
            val end = seedEnd(d, 36)
            if (end == null || !has(end + 40, 1)) return unreadable()
            val account = account(0)
            val owner = key(end + 8)
            val stays = owner.base58() == SYSTEM
            when {
                stays && lamports(end) == 0uL -> Unit // no space and the same owner: nothing changes
                key(4).same(me) -> out.say(
                    Level.WARNING, "sys.allocateWithSeed.mine", short(account), programName(owner), you(key(4), out),
                    action = "sys.allocate",
                )
                !out.isMe(account, me) -> Unit
                stays -> allocated(account, out)
                else -> out.say(Level.DANGER, "assign.mine", programName(owner))
            }
        }
        10L -> { // base, seed, owner
            val end = seedEnd(d, 36)
            if (end == null || !has(end + 32, 1)) return unreadable()
            val account = short(account(0))
            val owner = programName(key(end))
            if (key(4).same(me)) out.say(
                Level.WARNING, "sys.assignWithSeed.mine", account, owner, you(key(4), out), action = "sys.assignWithSeed",
            ) else if (out.isMe(account(0), me)) out.say(Level.DANGER, "assign.mine", owner)
            else out.say(Level.WARNING, "sys.assignWithSeed", account, owner)
        }
        11L -> { // lamports, seed, owner; accounts: from, base, to
            val end = seedEnd(d, 12)
            if (end == null || !has(end + 32, 3)) return unreadable()
            val amount = number(lamports(4), 9)
            // The source is derived from the base: if the wallet is the base, this is its money.
            if (out.isMe(account(1), me)) out.say(
                Level.INFO, "sys.transferWithSeed.mine", amount, short(account(2)), short(account(0)), you(account(1), out),
                action = "sys.transferWithSeed",
            ) else out.say(Level.INFO, "sys.transferWithSeed", amount, short(account(2)), short(account(0)))
        }
        // Silent: only moves a nonce account to the current nonce format; neither its SOL nor its authority change.
        12L -> if (!has(4, 1)) unreadable()
        // Create account that accepts an account already holding SOL. lamports, space, owner; the accounts are the new
        // one then the funder (only if something is paid): the reverse of create account.
        // https://github.com/anza-xyz/agave/blob/master/programs/system/src/system_processor.rs
        13L -> {
            if (!has(52, 1)) return unreadable()
            val amount = lamports(4)
            if (amount != 0uL && !has(52, 2)) return unreadable()
            val new = account(0)
            val owner = key(20)
            val space = lamports(12)
            when {
                out.isMe(new, me) && owner.base58() != SYSTEM -> out.say(Level.DANGER, "assign.mine", programName(owner))
                out.isMe(new, me) && space != 0uL -> allocated(new, out)
                amount != 0uL -> created(account(1), new, amount, space, owner, null, me, out)
                else -> out.say(
                    if (knownProgramName(owner) == null) Level.UNCHECKED else Level.INFO,
                    "sys.createAccount", number(amount, 9), short(new), programName(owner),
                )
            }
        }
        else -> unreadable()
    }
}

/** CreateAccount and CreateAccountWithSeed ([base] is the address the new one is derived from, with a seed). */
private fun Run.created(
    funder: SolanaPublicKey, account: SolanaPublicKey, lamports: ULong, space: ULong, owner: SolanaPublicKey,
    base: SolanaPublicKey?, me: SolanaPublicKey, out: Findings,
) {
    val mine = out.isMe(account, me)
    // The wallet's own account handed to a program: the same as an assignment.
    if (mine && owner.base58() != SYSTEM) return out.say(Level.DANGER, "assign.mine", short(owner))
    if (mine && space != 0uL) return allocated(account, out)
    val level = if (mine || knownProgramName(owner) == null) Level.UNCHECKED else Level.INFO
    val amount = number(lamports, 9)
    if (!out.isMe(funder, me)) return out.say(
        level, "sys.createAccount.other", amount, short(account), programName(owner), short(funder),
        action = "sys.createAccount",
    )
    // A program lets anyone set up an account it owns and that nobody has set up yet, even one derived from the wallet's
    // key: whoever does it first controls the SOL. The same goes for space reserved under System, see [allocated].
    if ((owner.base58() != SYSTEM || space != 0uL) && steps.none { it.programId.same(owner) && setsUp(it, account, me) }) {
        return out.say(Level.WARNING, "sys.createAccount.open", amount, short(account), programName(owner), action = "sys.createAccount")
    }
    // Derived from the wallet's own key: the SOL stays under its control.
    if (account.same(me) || base?.same(me) == true) {
        return out.say(level, "sys.createAccount", amount, short(account), programName(owner))
    }
    // Otherwise this is a payment, and the sentence has to say who controls the SOL afterwards.
    val variant = when {
        owner.base58() != SYSTEM -> "program"
        base != null -> "base"
        else -> "keyholder"
    }
    out.say(
        level, "sys.createAccount.$variant", amount, short(account), programName(owner), base?.let(::short) ?: "",
        action = "sys.createAccount",
    )
}

/**
 * Whether [ix] sets up [account] so that [me] controls the SOL in it. Setting up works only once, so nobody else can
 * have done it in between. An address from a lookup table that is not known could be any other: it never counts.
 * Stake: https://github.com/solana-program/stake/blob/main/interface/src/instruction.rs (Initialize: who delegates, then
 * who withdraws).
 */
private fun Run.setsUp(ix: TransactionInstruction, account: SolanaPublicKey, me: SolanaPublicKey): Boolean {
    if (account.same(VaultMessage.FROM_LOOKUP_TABLE) || ix.accounts.firstOrNull()?.publicKey?.same(account) != true) return false
    val d = ix.data
    fun names(tag: Long, at: Int) = d.size >= at + 32 && littleEndian(d, 0, 4).toLong() == tag && SolanaPublicKey(d.copyOfRange(at, at + 32)).same(me)
    return when (ix.programId.base58()) {
        TOKEN, TOKEN_2022 -> tokenSetUpFor(ix)?.same(me) == true
        SYSTEM -> names(6, 4)
        STAKE -> names(0, 36)
        else -> false
    }
}

/**
 * Space reserved on the wallet's own [account], or the vault's. The System program sends nothing from an account that
 * holds data, and anyone can then turn 80 of these bytes into a nonce account of theirs, without a signature of the
 * wallet, and withdraw everything:
 * https://github.com/anza-xyz/agave/blob/master/programs/system/src/system_processor.rs
 * https://github.com/anza-xyz/agave/blob/master/programs/system/src/system_instruction.rs
 */
private fun Run.allocated(account: SolanaPublicKey, out: Findings) =
    out.say(Level.DANGER, "sys.allocate.mine", short(account), yours(out), action = "sys.allocate")

/** Whose an account is when it is the wallet's own, or the vault's in a sentence about a vault. */
private fun Run.yours(out: Findings) = tx.t(if (out.inVault) "who.vault" else "who.yours")

private fun Run.knownProgramName(program: SolanaPublicKey): String? = when (program.base58()) {
    SYSTEM -> "System"
    TOKEN -> "Token"
    TOKEN_2022 -> "Token-2022"
    else -> KnownPrograms.name(program)
}

private fun Run.programName(program: SolanaPublicKey) =
    knownProgramName(program)?.let { Phrase(it, listOf(program)) } ?: short(program)

/**
 * Where the seed starting at [at] (length on 8 bytes, then the text) ends, or null if it does not fit in the
 * data or is longer than the 32 bytes an address can be derived from.
 */
private fun Run.seedEnd(d: ByteArray, at: Int): Int? {
    if (d.size < at + 8) return null
    val length = u64(d, at)
    if (length > MAX_SEED_LENGTH || length.toInt() > d.size - at - 8) return null
    return at + 8 + length.toInt()
}
