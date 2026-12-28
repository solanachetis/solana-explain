# solana-explain

[![CI](https://github.com/solanachetis/solana-explain/actions/workflows/ci.yml/badge.svg)](https://github.com/solanachetis/solana-explain/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/solanachetis/solana-explain)](https://github.com/solanachetis/solana-explain/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

A Kotlin library that says in plain words what a Solana transaction does, before the user signs it. English and French. For Android apps (with a ready-made Compose sheet) and for plain Kotlin/JVM.

Real output, for two sample transactions:

```
INFO: Sends 0.5 SOL to Gw37…Lxdd.
DANGER: Lets 816F…1b9r spend ALL your USDC in J5Pg…Zvds, with no limit, without asking you again.
```

It never says a transaction is safe. It says what it can read, and says so when it cannot.

Its sentences are tested on real mainnet and devnet transactions, with the people's addresses replaced.

## Install

Your app needs Kotlin 2.1+. Plain Kotlin/JVM: Java 17+. For the sheet: `compileSdk` 36+, `minSdk` 24+.

In `settings.gradle.kts`, add JitPack to the repositories:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

In your module's `build.gradle.kts`, add **one** of these lines:

```kotlin
dependencies {
    // Android, with the sheet. Brings the two others and Mobile Wallet Adapter.
    implementation("com.github.Solanachetis.solana-explain:compose:0.1.2")

    // Or: reading and simulation, no Android.
    // implementation("com.github.Solanachetis.solana-explain:simulation:0.1.2")

    // Or: reading only, no network.
    // implementation("com.github.Solanachetis.solana-explain:core:0.1.2")
}
```

## Read a transaction, offline

Works with any of the three lines. `transaction` is a **whole transaction** (with its signature slots, even empty). For message bytes alone, use `explainMessage`.

`wallet` is the account that will sign: everything is told from its side. If the transaction does not need its signature, a `WARNING` line says so.

The `main` below runs in a plain Kotlin project. In an Android app, use [the complete screen](#a-complete-screen) below.

```kotlin
import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.TransactionExplainer

fun describe(transaction: ByteArray, wallet: SolanaPublicKey): List<String> =
    TransactionExplainer.explain(transaction, wallet).lines.map { "${it.level}: ${it.text}" }

fun main() {
    // A sample: 0.5 SOL from a made-up address that nobody has a key for. It can never be signed.
    val transaction = java.util.Base64.getDecoder().decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDDqZsM6FmMBJFDymiVp18oNLawoO9GFZrIx9C19WYj/3stxC5dmk7HtZlUgkXDKWnxhUfYPT5pr56kAxkLEMkEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAgIAAQwCAAAAAGXNHQAAAAA=")
    val wallet = SolanaPublicKey.from("zBtnRyvkk446twV43a2mYv7nLztYD8Ui9f4QG3TdatC")
    describe(transaction, wallet).forEach(::println) // prints "INFO: Sends 0.5 SOL to Gw37…Lxdd."
}
```

`explain` never throws: bytes it cannot read give a `WARNING` line. Pass `Language.FR` as third argument for French.

`text` and `values` are for people to read. In your code, use `action` and `addresses`: the full address behind each one the sentence shows. Compare those: two different addresses can share their first and last 4 characters.

## Also simulate it

Needs `simulation` or `compose`. You bring the RPC server.

```kotlin
import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.Explanation
import io.github.solanachetis.explain.simulation.OnlineExplainer

suspend fun describeOnline(transaction: ByteArray, wallet: SolanaPublicKey): Explanation =
    OnlineExplainer("https://api.devnet.solana.com").explainAndSimulate(transaction, wallet)
```

The result can have more lines and the balance changes. If the server fails, you get the lines found by reading, with `simulation = UNAVAILABLE`.

## Show the sheet, then sign

`ExplainGate` shows what the transaction does, with Cancel and Continue. Only Continue opens the wallet, which signs **and sends**.

`Sent` does **not** mean confirmed: look up the signature with `SolanaRpc(rpcUrl).status(signature)`, off the main thread. It answers `null` while the transaction is unknown, then `processed`, `confirmed`, `finalized` or `failed: …`. `Failed` with `mayHaveBeenSent = true` means check the chain before trying again, or the user could pay twice.

Tried on a Solana Seeker with its own wallet, on devnet: connect, refuse, sign and send.

### A complete screen

Your app needs Compose, plus these (the library does not pass them on to your code):

```kotlin
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
}
```

And the network permission, in `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.INTERNET" />
```

`MainActivity.kt` (keep your own `package` line above it):

```kotlin
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.ConnectionIdentity
import com.solana.mobilewalletadapter.clientlib.MobileWalletAdapter
import com.solana.mobilewalletadapter.clientlib.Solana
import com.solana.mobilewalletadapter.clientlib.TransactionResult
import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.compose.ExplainGate
import io.github.solanachetis.explain.compose.ExplainGateHost
import io.github.solanachetis.explain.compose.SendOutcome
import io.github.solanachetis.explain.compose.rememberExplainGate
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// What `transact` answers, or null if it fails or has not answered after 150 s. Copied from the demo.
private suspend fun <T : Any> answerWithin(transact: suspend () -> T): T? {
    // Same thread, but not a child: a caller cannot end before its children.
    val beside = CoroutineScope(coroutineContext.minusKey(Job)).async { transact() }
    return try {
        withTimeoutOrNull(150_000) { beside.await() }
    } catch (e: Exception) {
        coroutineContext.ensureActive() // our own cancellation goes on
        null
    } finally {
        beside.cancel()
    }
}

class PayViewModel : ViewModel() {
    // Set it to the same network as the gate's rpcUrl.
    private val adapter = MobileWalletAdapter(
        ConnectionIdentity(Uri.parse("https://example.com"), Uri.parse("favicon.ico"), "My app"),
    ).apply { blockchain = Solana.Devnet }

    // The account the wallet authorized.
    private var wallet: SolanaPublicKey? = null

    fun connect(sender: ActivityResultSender) = viewModelScope.launch {
        val result = answerWithin {
            adapter.transact(sender) { auth -> SolanaPublicKey(auth.accounts.first().publicKey) }
        }
        if (result is TransactionResult.Success) wallet = result.payload
    }

    fun pay(
        gate: ExplainGate,
        sender: ActivityResultSender,
        transaction: ByteArray,
        account: SolanaPublicKey? = wallet, // the one that has to sign
    ) = viewModelScope.launch {
        if (account == null) return@launch // not connected
        when (val outcome = gate.signAndSend(adapter, sender, transaction, account)) {
            is SendOutcome.Sent -> Unit // not confirmed yet: look up outcome.signature with SolanaRpc.status
            is SendOutcome.Failed -> if (outcome.mayHaveBeenSent) {
                Unit // check the chain before anything else, or it could be paid twice
            } else {
                Unit // the wallet never got it: offer to try again
            }
            else -> Unit // cancelled, declined, no wallet, or another account
        }
    }
}

class MainActivity : ComponentActivity() {
    private val viewModel: PayViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sender = ActivityResultSender(this) // here: it must exist before the activity starts
        setContent {
            val gate = rememberExplainGate(rpcUrl = "https://api.devnet.solana.com")
            ExplainGateHost(gate)
            Column(Modifier.safeDrawingPadding()) { // or the first button is under the status bar
                Button(onClick = { viewModel.connect(sender) }) { Text("Connect") }
                // `sampleWallet` goes with the sample transaction below.
                Button(onClick = { viewModel.pay(gate, sender, transactionToSign(), sampleWallet) }) { Text("Pay") }
            }
        }
    }

    // Put your own transaction here. Then delete `sampleWallet`, here and in Pay, or the sheet reads it for the
    // wrong wallet. Press Connect first.
    private val sampleWallet = SolanaPublicKey.from("zBtnRyvkk446twV43a2mYv7nLztYD8Ui9f4QG3TdatC")

    private fun transactionToSign(): ByteArray = Base64.decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDDqZsM6FmMBJFDymiVp18oNLawoO9GFZrIx9C19WYj/3stxC5dmk7HtZlUgkXDKWnxhUfYPT5pr56kAxkLEMkEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAgIAAQwCAAAAAGXNHQAAAAA=", Base64.DEFAULT)
}
```

`connect` needs `answerWithin` because `withTimeout` alone is not enough: the adapter blocks a thread inside its own scope, where no cancellation reaches, so the timeout would wait too. It comes from [the demo](demo/src/main/kotlin/io/github/solanachetis/explain/demo/DemoViewModel.kt), a complete example app on devnet.

**Press Pay** to see the sheet: it says "Sends 0.5 SOL to Gw37…Lxdd." and, the address being made up, that the transaction would fail. This sample cannot be signed. After Continue, the result is `WalletMismatch` once the wallet app has authorized you, `DeclinedInWallet` if you refuse there, or `NoWalletFound` without a wallet app. The screen shows none of this: the `when` above is yours to fill.

## Levels

From least to most serious. `explanation.verdict` is the highest one, and `UNCHECKED` if there is no line.

| Level | Meaning |
|---|---|
| `INFO` | Something that happens. Not a promise that it is harmless. |
| `UNCHECKED` | The library could not check this part. It could do anything. |
| `WARNING` | Look twice. |
| `DANGER` | This can take funds or control away from the user. |

## Safety rules

1. Programs checked by hand (Token, System, Squads) always win over any description taken from an IDL.
2. A description from an IDL (not built yet) will be shown as coming from the program, `UNCHECKED` at best. It can never make a transaction look safe or lower a level.
3. What cannot be read gives a `WARNING` or `UNCHECKED` line, never a crash. A server failure adds **no line**: check `simulation` (the sheet says it by itself).
4. No API key in the library. No logs of addresses or transactions.
5. Recognized program addresses come from official sources, noted in the code.

Also: simulation never removes a line or lowers a level, and a token is called by name (USDC, USDT, wSOL, SKR) only for its exact mainnet address.

## Limits

**What is not covered**
- Unknown programs stay `UNCHECKED`. That includes most swaps.
- SOL put in an account that nobody controls yet is a `WARNING` only when that account is opened in the same transaction, or in the same transaction of a Squads proposal. Nothing is known of an account opened before, in another transaction of a Squads batch, or by a program that is not read: the payment is then a plain `INFO`.
- Of the Stake program, only who can withdraw is read. Everything else in it stays `UNCHECKED`, withdrawals and lockups included.
- v1 transactions are read, not simulated.
- Descriptions from IDLs ("Phase B") are not done.
- The sheet only signs **and sends**, one transaction at a time. No message signing.
- The sheet tells what happens to one account. If another account that the wallet app authorized also pays the fee or signs, nothing is signed and you get `WalletMismatch`. So an app where two accounts of the same person sign together cannot use the sheet.
- The sheet exists in English and French only. `core` and `simulation` take other languages through `GuardTexts.of`: a sentence you leave out is said in English.
- A plain `Transfer`, `Approve`, `Burn` or `MintTo` of the Token program does not give the decimals of the token: the sentence gives base units, even with a server. That number comes from the transaction alone, so no server can make it look smaller. The balances, and what the simulation says of a permission, have the units.
- The `generated.*` packages, and what is marked `@InternalExplainApi`, are not part of the stable API: they can change in any version.

**The RPC server**
- You bring the URL. It is inside your app, where anyone can read it: **no secret API key in it**.
- You must trust the server. It decides the balances, the simulation and what lookup tables contain.
- Balances before and after come from two calls. A transaction landing in between can show up as a change.
- Without a server, many tiny payments can come before a big one, so read the list to its end. With a server that answers, and if the transaction would succeed, the sheet shows the changes of SOL, USDC, USDT, wSOL and SKR right after the most serious line. A token the library does not know is listed lower, below every `WARNING` and `DANGER` line.
- Without a server, addresses from lookup tables are shown as "(an address from a lookup table)". The tables used **inside** a Squads proposal are never looked up, even with a server.

**What the simulation can miss: no simulation line does not mean nothing is wrong**
- A hostile program can behave well when simulated and differently once sent, even with an honest server. The lines found by reading do not have this limit.
- **Do not only react from `WARNING` up.** A plain send is `INFO` whatever the amount, even everything in the wallet.
- "The simulation shows funds leaving your wallet, with none of your balances really going up." only appears when reading left something open: a part it could not check or recognize, or a token instruction without a line that can write to your token account.
- It is also not said when any token comes in, even a worthless one. Read the balances.
- A stake or nonce account other than the wallet itself, whose authority passes to someone else, is not seen.
- An account that ends up frozen is not reported.
- Staking shows that warning, although the SOL is only staked.
- A swap that brings back 0.01 SOL or less can get the "funds leaving your wallet" warning, even an honest one.
- Tokens with scaled or interest-bearing amounts: the sentences show raw amounts, and there is no before/after.
- Confidential balances are invisible.

**The wallet library**
- Mobile Wallet Adapter (`clientlib-ktx` 2.1.1) has two bugs that can make `transact` never return, both still on its main branch in December 2026: a newer version does not fix them yet. The sheet gives up 240 s after Continue, and `mayHaveBeenSent` says whether the transaction may have gone.
- Your own Connect is **not** covered: use `answerWithin`, as above.
- If the screen is recreated (rotation, theme change) while the sheet waits, you get `CancelledByUser`.

## If you declare Mobile Wallet Adapter yourself

This applies to any app using `mobile-wallet-adapter-clientlib-ktx` 2.1.1, with or without solana-explain. It asks for test libraries at run time, which add three exported test activities and the `REORDER_TASKS` permission to your release app. `compose` leaves them out, but your own line brings them back. Write it like this:

```kotlin
dependencies {
    implementation("com.solanamobile:mobile-wallet-adapter-clientlib-ktx:2.1.1") {
        exclude(group = "androidx.test")
        exclude(group = "androidx.test.ext")
    }
}
```

## Contributing

You need JDK 21 and Android SDK 36.

```
.\gradlew.bat build   # Windows
./gradlew build       # Mac, Linux
```

The first run of the `compose` tests downloads an Android image (Robolectric), so it needs the network once.

At each release, check these against their official sources:
- `LAST_KNOWN_EXTENSION` in `simulation/…/Balances.kt` (Token-2022 extensions);
- `KnownTokens` and `KnownPrograms` in `core/…/guard/`.

Then:
- write the new version in the install lines above, **before** tagging;
- tag with the version written in `gradle.properties`, with no `v`;
- after the first JitPack build, check the versions inside the served `.pom` and `.module`.

## License

[MIT](LICENSE), except the parsers generated from the descriptions of other projects: see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

---

## SolanaChetis Seeker Toolkit

Part of a modular set of open-source tools for building and testing Solana Seeker apps:

- [`mwa-test-kit`](https://github.com/solanachetis/mwa-test-kit) — Fake MWA 2.0 / Seeker Connect wallet for JVM & Android tests
- [`solana-explain`](https://github.com/solanachetis/solana-explain) — Plain-language Solana transaction explainer (EN/FR + Compose sheet)
- [`sgt-kotlin`](https://github.com/solanachetis/sgt-kotlin) — Seeker Genesis Token (SGT) & Sign-In With Solana (SIWS) verification
- [`jupiter-kotlin`](https://github.com/solanachetis/jupiter-kotlin) — Typed Kotlin client for Jupiter APIs with MWA signing bridge
- [`skr-kotlin`](https://github.com/solanachetis/skr-kotlin) — Read-only `.skr` Seeker domain resolver
- [`codama-kotlin`](https://github.com/solanachetis/codama-kotlin) & [`codama-kotlin-gradle-plugin`](https://github.com/solanachetis/codama-kotlin-gradle-plugin) — Codama-to-Kotlin client generator
- [`seeker-preflight`](https://github.com/solanachetis/seeker-preflight) — Pre-submission CLI & GitHub Action for the Solana dApp Store
