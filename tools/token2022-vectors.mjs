// Writes core/src/test/resources/token2022-vectors.json: Token-2022 extension instructions built by the official JS
// client, so that the hand-written Kotlin parser is checked against it. Run: npm ci --ignore-scripts && npm run token2022-vectors
// Every address is made up from a repeated byte: no real wallet, no private key, same file on every run.
import { writeFileSync } from 'node:fs';
import { createNoopSigner, getAddressDecoder } from '@solana/kit';
import {
    ExtensionType,
    getDisableCpiGuardInstruction,
    getEnableCpiGuardInstruction,
    getReallocateInstruction,
    getTransferCheckedWithFeeInstruction,
} from '@solana-program/token-2022';

const fake = (n) => getAddressDecoder().decode(new Uint8Array(32).fill(n));
const source = fake(11);
const mint = fake(12);
const destination = fake(13);
const owner = fake(14);
const account = fake(15);
const payer = fake(16);
const signers = [fake(17), fake(18)];

const vector = (name, ix, expect) => ({
    name,
    programId: ix.programAddress,
    accounts: ix.accounts.map((meta) => meta.address),
    data: Buffer.from(ix.data).toString('base64'),
    expect,
});

// Amounts are strings: they are u64, beyond what a JSON number holds exactly.
const transfer = { amount: 18_000_000_000_000_000_000n, decimals: 9, fee: 123_456_789n };
const transferExpect = {
    type: 'transferCheckedWithFee',
    source,
    mint,
    destination,
    authority: owner,
    amount: String(transfer.amount),
    decimals: transfer.decimals,
    fee: String(transfer.fee),
};
const cpiGuard = (enable) => ({ type: 'cpiGuard', account, owner, enable });

const vectors = [
    vector(
        'transferCheckedWithFee',
        getTransferCheckedWithFeeInstruction({ source, mint, destination, authority: owner, ...transfer }),
        transferExpect,
    ),
    vector(
        'transferCheckedWithFee, multisig authority',
        getTransferCheckedWithFeeInstruction({
            source, mint, destination, authority: owner, ...transfer, multiSigners: signers.map(createNoopSigner),
        }),
        transferExpect,
    ),
    vector('enableCpiGuard', getEnableCpiGuardInstruction({ token: account, owner }), cpiGuard(true)),
    vector('disableCpiGuard', getDisableCpiGuardInstruction({ token: account, owner }), cpiGuard(false)),
    vector(
        'disableCpiGuard, multisig owner',
        getDisableCpiGuardInstruction({ token: account, owner, multiSigners: signers.map(createNoopSigner) }),
        cpiGuard(false),
    ),
    vector(
        'reallocate',
        getReallocateInstruction({
            token: account, payer: createNoopSigner(payer), owner, newExtensionTypes: [ExtensionType.CpiGuard],
        }),
        { type: 'reallocate', account, owner },
    ),
];

writeFileSync(
    new URL('../core/src/test/resources/token2022-vectors.json', import.meta.url),
    `${JSON.stringify(vectors, null, 2)}\n`,
);
