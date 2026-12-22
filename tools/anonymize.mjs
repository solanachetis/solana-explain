// Takes the people out of real transactions before they become test samples. It holds no transaction itself.
//
//   node anonymize.mjs <in.json> <out.json>
//
// <in.json> is [{ "name": "...", "base64": "<whole transaction>" }], kept outside the repository. In <out.json> every
// signature and recent blockhash is zero; every address that is not a listed public program, a sysvar or a mint the
// library knows is replaced by a made-up one, the same everywhere; memos and seeds are replaced; and the data of
// programs the library does not read is zeroed, as it may hold anything.
// What it does not understand in the programs it does read (an unknown instruction, a byte too many) is refused, and
// nothing is written: it is never copied.
import fs from 'node:fs';
import { createHash } from 'node:crypto';
import { address, getAddressDecoder, getAddressEncoder, getProgramDerivedAddress } from '@solana/kit';

const SYSTEM = '11111111111111111111111111111111';
const TOKEN = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';
const TOKEN_2022 = 'TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb';
const SQUADS = 'SQDS4ep65T869zMMBKyuUq6aD6EgTu8psMjkvj52pCf';
const STAKE = 'Stake11111111111111111111111111111111111111';
const COMPUTE_BUDGET = 'ComputeBudget111111111111111111111111111111';
const ASSOCIATED_TOKEN = 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL';
const MEMOS = [
  'MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr', 'Memo1UhkJRfHyvLMcVucJwxXeuD728EqVDDwQDxFMNo',
  'Memo4c2pN8afCj432Lb7RMVKi9PbQnnW7ewFFaV3oAH',
];
// Public programs that many people call. Any other program could point to the one person who uses it.
const PUBLIC_PROGRAMS = [
  SYSTEM, TOKEN, TOKEN_2022, SQUADS, STAKE, COMPUTE_BUDGET, ...MEMOS,
  ASSOCIATED_TOKEN,
  'AddressLookupTab1e1111111111111111111111111',
  'BPFLoaderUpgradeab1e11111111111111111111111',
  'L2TExMFKdjpN9kozasaurPirfHy9P8sbXoAN1qA3S95', // Lighthouse
  'JUP6LkbZbjS1jKKwapdHNy74zcZ3tLUZoi5QNyVTaV4', // Jupiter v6
  '6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P', // pump.fun
  'pAMMBay6oceH9fJKBRHGP5D4bD4sWpmSwMn52FMfXEA', // PumpSwap
  'cpamdpZCGKUy5JxQXB4dcpGPiikHawvSWAd6mEn1sGG', // Meteora DAMM v2
];
// The mints of KnownTokens.
const KNOWN_MINTS = [
  'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v', 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB',
  'So11111111111111111111111111111111111111112', 'SKRbvo6Gf7GondiT3BbTfuRDPqLWei4j2Qy2NPGZhW3',
];

const toText = (bytes) => getAddressDecoder().decode(bytes);
const toBytes = (text) => Buffer.from(getAddressEncoder().encode(address(text)));
const isPublic = (key) => PUBLIC_PROGRAMS.includes(key) || KNOWN_MINTS.includes(key) || /^Sysvar.*1{7}$/.test(key);

const madeUp = new Map();
let count = 0;
const nextKey = () => toText(createHash('sha256').update(`solana-explain made-up key ${count++}`).digest());
function fake(key) {
  if (isPublic(key)) return key;
  if (!madeUp.has(key)) madeUp.set(key, nextKey());
  return madeUp.get(key);
}
const fakeKey = (bytes) => toBytes(fake(toText(bytes)));
/** Neutral text of the same length, for memos and seeds. */
const neutral = (length) => Buffer.alloc(length, 'a sample note written for this test. ');
const refuse = (what) => { throw new Error(`${what}: not handled`); };
const exactly = (d, length, what) => { if (d.length !== length) refuse(`${what} of ${d.length} bytes instead of ${length}`); };

class Reader {
  constructor(bytes) { this.b = bytes; this.o = 0; }
  take(n) { if (this.o + n > this.b.length) throw new Error('short'); return this.b.subarray(this.o, (this.o += n)); }
  u8() { return this.take(1)[0]; }
  u16() { return this.take(2).readUInt16LE(); }
  u32() { return this.take(4).readUInt32LE(); }
  end(what) { if (this.o !== this.b.length) refuse(`bytes after ${what}`); }
  flag() { const x = this.u8(); if (x > 1) refuse(`flag ${x}`); return x === 1; }
  shortVec() { let v = 0; for (let s = 0; ; s += 7) { const x = this.u8(); v |= (x & 127) << s; if (x < 128) return v; } }
}
const shortVec = (n) => { const out = []; do { out.push((n & 127) | (n > 127 ? 128 : 0)); n >>= 7; } while (n); return Buffer.from(out); };
const u16 = (n) => Buffer.from([n & 255, n >> 8]);
const list = (r, n, item) => Array.from({ length: n }, () => item(r));

function parse(bytes) {
  const r = new Reader(bytes);
  if (bytes[0] === 0x81) {
    r.u8();
    const header = r.take(3), mask = r.take(4);
    r.take(32);
    const nInstructions = r.u8(), nKeys = r.u8();
    const keys = list(r, nKeys, () => r.take(32));
    if (mask.readUInt32LE() > 0b11111) refuse('a v1 setting');
    const config = r.take(4 * mask.readUInt32LE().toString(2).replace(/0/g, '').length);
    const heads = list(r, nInstructions, () => ({ program: r.u8(), accounts: r.u8(), length: r.u16() }));
    const instructions = heads.map((h) => ({ program: h.program, accounts: r.take(h.accounts), data: r.take(h.length) }));
    r.take(64 * header[0]);
    r.end('a v1 transaction');
    instructions.forEach((i) => { accounts([i.program], keys.length); accounts(i.accounts, keys.length); });
    return { v1: true, header, mask, keys, config, instructions, signatures: header[0] };
  }
  const signatures = r.shortVec();
  r.take(64 * signatures);
  const versioned = bytes[r.o] === 0x80;
  if (versioned) r.u8();
  const header = r.take(3);
  if (header[0] & 0x80) refuse('a message version');
  const keys = list(r, r.shortVec(), () => r.take(32));
  r.take(32);
  const instructions = list(r, r.shortVec(), () => ({ program: r.u8(), accounts: r.take(r.shortVec()), data: r.take(r.shortVec()) }));
  const lookups = versioned
    ? list(r, r.shortVec(), () => ({ table: r.take(32), writable: r.take(r.shortVec()), readonly: r.take(r.shortVec()) }))
    : [];
  r.end('a transaction');
  const loaded = lookups.reduce((n, l) => n + l.writable.length + l.readonly.length, 0);
  instructions.forEach((i) => { accounts([i.program], keys.length); accounts(i.accounts, keys.length + loaded); });
  return { v1: false, versioned, header, keys, instructions, lookups, signatures };
}

function write(t) {
  const zeros = (n) => Buffer.alloc(n);
  if (t.v1) {
    return Buffer.concat([
      Buffer.from([0x81]), t.header, t.mask, zeros(32), Buffer.from([t.instructions.length, t.keys.length]), ...t.keys, t.config,
      ...t.instructions.flatMap((i) => [Buffer.from([i.program, i.accounts.length]), u16(i.data.length)]),
      ...t.instructions.flatMap((i) => [i.accounts, i.data]),
      zeros(64 * t.signatures),
    ]);
  }
  return Buffer.concat([
    shortVec(t.signatures), zeros(64 * t.signatures), ...(t.versioned ? [Buffer.from([0x80])] : []), t.header,
    shortVec(t.keys.length), ...t.keys, zeros(32), shortVec(t.instructions.length),
    ...t.instructions.flatMap((i) => [Buffer.from([i.program]), shortVec(i.accounts.length), i.accounts, shortVec(i.data.length), i.data]),
    ...(t.versioned
      ? [shortVec(t.lookups.length), ...t.lookups.flatMap((l) => [l.table, shortVec(l.writable.length), l.writable, shortVec(l.readonly.length), l.readonly])]
      : []),
  ]);
}

// --- Instruction data ----------------------------------------------------------------------------------------------

/** Every byte of an instruction's account list is an account of the message, so it cannot carry anything else. */
function accounts(indexes, count) {
  if (indexes.some((i) => i >= count)) refuse('an account index out of range');
}

/** [d] with the address at [at] replaced. */
const swap = (d, at) => fakeKey(d.subarray(at, at + 32)).copy(d, at);

// https://github.com/anza-xyz/solana-sdk/blob/master/system-interface/src/instruction.rs
const SYSTEM_LENGTHS = { 0: 52, 1: 36, 2: 12, 4: 4, 5: 12, 6: 36, 7: 36, 8: 12, 12: 4, 13: 52 };
// With a seed: the length of the data besides the seed, and where the owner is after the seed.
const SEEDED = { 3: { besides: 92, owner: 16 }, 9: { besides: 84, owner: 8 }, 10: { besides: 76, owner: 0 } };

function systemData(d) {
  if (d.length < 4) refuse('a System instruction without a tag');
  const tag = d.readUInt32LE();
  const what = `System instruction ${tag}`;
  if (tag in SEEDED) {
    if (d.length < 44) refuse(`${what} of ${d.length} bytes`);
    const length = Number(d.readBigUInt64LE(36));
    if (length > 32) refuse(`a seed of ${length} bytes`);
    exactly(d, SEEDED[tag].besides + length, what);
    swap(d, 4);
    neutral(length).copy(d, 44);
    swap(d, 44 + length + SEEDED[tag].owner);
    return d;
  }
  // Transfer with seed (11) is among the unknown ones: none of the samples has it.
  if (!(tag in SYSTEM_LENGTHS)) refuse(what);
  exactly(d, SYSTEM_LENGTHS[tag], what);
  if (tag === 0 || tag === 13) swap(d, 20);
  if (tag === 1 || tag === 6 || tag === 7) swap(d, 4);
  return d;
}

// https://github.com/solana-program/token/blob/main/interface/src/instruction.rs
// Set authority (6) is apart: its length depends on whether there is a new authority.
const TOKEN_LENGTHS = {
  1: 1, 3: 9, 4: 9, 5: 1, 7: 9, 8: 9, 9: 1, 10: 1, 11: 1, 12: 10, 13: 10, 14: 10, 15: 10, 16: 33, 17: 1, 18: 33, 22: 1,
};

function tokenData(d) {
  const tag = d[0];
  const what = `token instruction ${tag}`;
  if (tag === 6) {
    if (d[1] > 3 || d[2] > 1) refuse('an authority type or option');
    exactly(d, d[2] === 1 ? 35 : 3, what);
    if (d[2] === 1) swap(d, 3);
    return d;
  }
  if (!(tag in TOKEN_LENGTHS)) refuse(what);
  exactly(d, TOKEN_LENGTHS[tag], what);
  if (tag === 16 || tag === 18) swap(d, 1);
  return d;
}

// https://github.com/solana-program/stake/blob/main/interface/src/instruction.rs
const STAKE_LENGTHS = { 0: 116, 2: 4, 3: 12, 4: 12, 5: 4, 7: 4 };

function stakeData(d) {
  if (d.length < 4) refuse('a stake instruction without a tag');
  const tag = d.readUInt32LE();
  if (!(tag in STAKE_LENGTHS)) refuse(`stake instruction ${tag}`);
  exactly(d, STAKE_LENGTHS[tag], `stake instruction ${tag}`);
  if (tag === 0) { swap(d, 4); swap(d, 36); swap(d, 84); }
  return d;
}

// https://github.com/anza-xyz/solana-sdk/blob/master/compute-budget-interface/src/lib.rs
const COMPUTE_BUDGET_LENGTHS = { 1: 5, 2: 5, 3: 9, 4: 5 };

function computeBudgetData(d) {
  if (!(d[0] in COMPUTE_BUDGET_LENGTHS)) refuse(`compute budget instruction ${d[0]}`);
  exactly(d, COMPUTE_BUDGET_LENGTHS[d[0]], `compute budget instruction ${d[0]}`);
  return d;
}

/** Create (nothing, or 0), create if missing (1), recover nested (2). */
function associatedTokenData(d) {
  if (d.length > 1 || d[0] > 2) refuse('a token account program instruction');
  return d;
}

const anchor = (name) => createHash('sha256').update(`global:${name}`).digest().subarray(0, 8);
const SQUADS_VOTES = ['proposal_approve', 'proposal_reject', 'proposal_cancel', 'proposal_cancel_v2'];

/** A memo at the end of Squads arguments: replaced in place. */
function memo(r) {
  if (r.flag()) { const length = r.u32(); neutral(length).copy(r.take(length)); }
}

/** The message a vault transaction holds: its addresses and, instruction by instruction, their data. */
function vaultMessage(bytes) {
  const r = new Reader(bytes);
  r.take(3);
  const keys = list(r, r.u8(), () => r.take(32));
  const programs = keys.map(toText);
  const indexes = [];
  for (let n = r.u8(); n > 0; n--) {
    const program = programs[r.u8()] ?? refuse('a program index out of range');
    // A vault message may load accounts from tables, listed after the instructions: checked once they are known.
    indexes.push(...r.take(r.u8()));
    const data = r.take(r.u16());
    instructionData(program, data).copy(data);
  }
  let loaded = 0;
  for (let n = r.u8(); n > 0; n--) {
    fakeKey(r.take(32)).copy(bytes, r.o - 32);
    loaded += r.take(r.u8()).length;
    loaded += r.take(r.u8()).length;
  }
  r.end('a vault message');
  accounts(indexes, keys.length + loaded);
  keys.forEach((k) => fakeKey(k).copy(k));
}

function squadsData(d) {
  const is = (name) => d.subarray(0, 8).equals(anchor(name));
  const r = new Reader(d);
  r.take(8);
  if (is('vault_transaction_create')) {
    r.take(2);
    vaultMessage(r.take(r.u32()));
    memo(r);
  } else if (is('config_transaction_create')) {
    for (let n = r.u32(); n > 0; n--) {
      const kind = r.u8();
      const key = () => fakeKey(r.take(32)).copy(d, r.o - 32);
      if (kind === 0) { key(); r.u8(); }
      else if (kind === 1) key();
      else if (kind === 2) r.u16();
      else if (kind === 3) r.u32();
      else refuse(`config action ${kind}`);
    }
    memo(r);
  } else if (SQUADS_VOTES.some(is)) {
    memo(r);
  } else if (is('proposal_create')) {
    r.take(8);
    r.flag();
  } else if (!is('proposal_activate')) {
    refuse('a Squads instruction');
  }
  r.end('a Squads instruction');
  return d;
}

function instructionData(program, data) {
  const d = Buffer.from(data);
  if (program === SYSTEM) return systemData(d);
  if (program === TOKEN || program === TOKEN_2022) return tokenData(d);
  if (program === STAKE) return stakeData(d);
  if (program === SQUADS) return squadsData(d);
  if (program === COMPUTE_BUDGET) return computeBudgetData(d);
  if (MEMOS.includes(program)) return neutral(d.length);
  if (program === ASSOCIATED_TOKEN) return associatedTokenData(d);
  return Buffer.alloc(d.length);
}

// --- Vaults --------------------------------------------------------------------------------------------------------

const vaultOf = async (multisig, index) => (await getProgramDerivedAddress({
  programAddress: address(SQUADS),
  seeds: ['multisig', toBytes(multisig), 'vault', new Uint8Array([index])],
}))[0];

/** The vault of a proposed message is derived from its multisig: the made-up one must be derived from the made-up one. */
async function vaults(t) {
  for (const i of t.instructions) {
    if (toText(t.keys[i.program]) !== SQUADS || !i.data.subarray(0, 8).equals(anchor('vault_transaction_create'))) continue;
    const multisig = toText(t.keys[i.accounts[0]]);
    const index = i.data[8];
    madeUp.set(await vaultOf(multisig, index), await vaultOf(fake(multisig), index));
  }
}

// -------------------------------------------------------------------------------------------------------------------

const [input, output] = process.argv.slice(2);
const samples = [];
async function anonymized(name, base64) {
  const bytes = Buffer.from(base64, 'base64');
  const t = parse(bytes);
  // The writer must give back a transaction of the same length before anything is changed.
  if (write(t).length !== bytes.length) refuse('a transaction that cannot be written back');
  await vaults(t);
  const programs = t.keys.map(toText);
  t.instructions = t.instructions.map((i) => ({ ...i, data: instructionData(programs[i.program], i.data) }));
  t.keys = t.keys.map(fakeKey);
  for (const l of t.lookups ?? []) l.table = fakeKey(l.table);
  return { name, base64: write(t).toString('base64') };
}
for (const { name, base64 } of JSON.parse(fs.readFileSync(input, 'utf8'))) {
  samples.push(await anonymized(name, base64).catch((e) => { throw new Error(`${name}: ${e.message}`); }));
}
fs.writeFileSync(output, JSON.stringify(samples, null, 1) + '\n');
// The mapping is printed for the person writing the expected sentences. It is private: never save it in the repository.
if (process.env.PRINT_MAPPING) console.log(JSON.stringify(Object.fromEntries(madeUp)));
