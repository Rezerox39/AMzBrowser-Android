# Rust migration plan: AMzBrowser-Android (Kotlin)

2 packages, 31 source files (6440 lines), 0 test files, 0 UI files, grouped into 10 units.

| Ready | Caution | Blocked | Keep in source language |
| ---: | ---: | ---: | ---: |
| 1 | 1 | 8 | 0 |

## Start here

No unit is a safe first port yet. See the blocked units and dependencies below.

## Order by package

Packages come after the workspace packages they use. Inside a package, port by wave: a unit's imports are in earlier waves.

### 1. app (`app`, portable, 0 test files)

| Wave | Unit | Status | Lines | Readiness | Bridge | Main risks |
| ---: | --- | --- | ---: | ---: | --- | --- |
| 0 | `app/src/main/java/com/amz/browser/search/` | ready | 103 | 80 | JNI | String offsets and slicing (1); Concurrency (3) |
| 0 | `app/src/main/java/com/amz/browser/ui/theme/` | blocked | 171 | 78 | JNI | - |
| 0 | `app/src/main/java/com/amz/browser/shield/` | blocked | 273 | 14 | JNI | String offsets and slicing (6); Hash iteration order (1) |
| 0 | `app/src/main/java/com/amz/browser/download/engine/` | caution | 1656 | 0 | JNI | String offsets and slicing (25); Hash iteration order (1) |
| 1 | `app/src/main/java/com/amz/browser/data/` | blocked | 189 | 49 | JNI | Concurrency (12); Callback-shaped APIs (10) |
| 1 | `app/src/main/java/com/amz/browser/download/` | blocked | 485 | 0 | JNI | Hash iteration order (1); Concurrency (12) |
| 1 | `app/src/main/java/com/amz/browser/ui/components/` | blocked | 656 | 0 | JNI | Integer width and overflow (47); Concurrency (13) |
| 2 | `app/src/main/java/com/amz/browser/browser/` | blocked | 584 | 0 | JNI | Null references (38); Callback-shaped APIs (11) |
| 3 | `app/src/main/java/com/amz/browser/` | blocked | 99 | 0 | JNI | Callback-shaped APIs (5); Null references (3) |
| 3 | `app/src/main/java/com/amz/browser/ui/screens/` | blocked | 2224 | 0 | JNI | String offsets and slicing (9); Callback-shaped APIs (55) |

## Maven dependencies

| Package | Units | Rust | Fit | Note |
| --- | ---: | --- | --- | --- |
| `android.content` | 7 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `android.net` | 4 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `android.os` | 4 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `android.webkit` | 4 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `androidx.compose` | 4 | - | none | UI and lifecycle: an application rewrite, not a port. |
| `androidx.lifecycle` | 4 | - | none | UI and lifecycle: an application rewrite, not a port. |
| `android.view` | 3 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `androidx.webkit` | 3 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `androidx.activity` | 2 | - | none | UI and lifecycle: an application rewrite, not a port. |
| `android.annotation` | 1 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `android.graphics` | 1 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `android.hardware` | 1 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `android.provider` | 1 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `androidx.core` | 1 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `androidx.datastore` | 1 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `dev.chrisbanes` | 2 | ? | unknown |  |
| `okhttp3.Call` | 1 | ? | unknown |  |
| `okhttp3.ConnectionPool` | 1 | ? | unknown |  |
| `okhttp3.Dispatcher` | 1 | ? | unknown |  |
| `okhttp3.OkHttpClient` | 1 | ? | unknown |  |
| `okhttp3.Protocol` | 1 | ? | unknown |  |
| `okhttp3.Request` | 1 | ? | unknown |  |
| `kotlinx.coroutines` | 9 | tokio, rayon | partial | suspend functions stay in Kotlin in phase 1 |
| `kotlinx.serialization` | 2 | serde, serde_json | good | Kotlinx serialization maps to serde |

## Blocked

- `app/src/main/java/com/amz/browser/`: `android.content` has no Rust equivalent.
- `app/src/main/java/com/amz/browser/browser/`: `android.annotation` has no Rust equivalent.
- `app/src/main/java/com/amz/browser/data/`: `android.content` has no Rust equivalent.
- `app/src/main/java/com/amz/browser/download/`: `android.content` has no Rust equivalent.
- `app/src/main/java/com/amz/browser/shield/`: `android.content` has no Rust equivalent.
- `app/src/main/java/com/amz/browser/ui/components/`: `android.content` has no Rust equivalent.
- `app/src/main/java/com/amz/browser/ui/screens/`: `android.content` has no Rust equivalent.
- `app/src/main/java/com/amz/browser/ui/theme/`: `androidx.compose` has no Rust equivalent.

## Risk guide

- **String offsets and slicing** (High): Rust slices strings at UTF-8 byte offsets that fall on character boundaries. Convert offsets from the source's indexing units as needed and test with non-ASCII text.
- **Dynamic typing** (Medium): Values whose shape is checked at runtime need an explicit Rust enum or `serde_json::Value`.
- **Exceptions** (Low): Represent source exceptions with `Result`. Preserve the original exception type and message when errors cross the bridge.
- **Class inheritance** (Medium): Class hierarchies become traits plus composition; `instanceof` checks become enums.
- **Callback-shaped APIs** (Medium): Function-typed parameters and methods cross the bridge on every call. Keep boundaries coarse: pass data in, get data out.
- **Integer width and overflow** (Medium): Python ints never overflow; C, Go and Java ints wrap or are undefined on overflow. Pick i64, i128 or a bignum crate deliberately, and use wrapping_* where the source wraps.
- **Division and modulo** (Medium): Python `//` and `%` floor toward negative infinity (the remainder takes the sign of the divisor); Rust `/` and `%` truncate. `div_euclid` and `rem_euclid` equal the floor forms only for a positive divisor (`7.div_euclid(-2)` is -3, Python's `7 // -2` is -4): write `q = a / b; if a % b != 0 && (a < 0) != (b < 0) { q - 1 }` and `r = a % b; if r != 0 && (r < 0) != (b < 0) { r + b }`, and record negative divisors. C division by zero is undefined.
- **Hash iteration order** (High): Set and map iteration order comes from the source language's hash function. A port cannot reproduce it: sort before output, or make the order part of the contract.
- **Concurrency** (Medium): Threads, goroutines and locks need a design in Rust (channels, Send/Sync), not a line-by-line translation; keep concurrency in the caller where possible.
- **Null references** (Medium): Any reference may be null in the source: decide per parameter whether it is `Option` and what null means, instead of mapping every value to `Option`.
- **Clock and random numbers** (Low): Results that depend on the time or on random numbers differ on every run, so a plain recording cannot pin them down. Record with `record --pin-clock` (TS/JS with the napi bridge, Python): `Date.now()`, `new Date()` and `Math.random` (`time.time`, `datetime.now` and `random`) then return fixed values during record, diff and gate, and the port reads the same ones from `src/port/pinned.rs` (`now_ms()`, `random()`, a documented mulberry32). Or pass the time and the seed in as parameters.
- **Global and app state** (Medium): The result depends on state the running app owns: a singleton reached through a static accessor (`LocaleManager.instance()`, `getInstance()`) or a static field that changes. A port has no such state to read, so `bridge` keeps a function that reads it, directly or through the unit's other functions, in the original. Port the pure part with that state as parameters (the locale, the visitor id) and leave the read in the caller.

## Whole app

Shape: **library**.

| Entry point | Kind | Found from |
| --- | --- | --- |
| app: `app` | library | no main and no server: the package's public API |

### Every dependency

| Dependency | Declared | Used by | Rust | Fit | Note |
| --- | --- | --- | --- | --- | --- |
| `androidx.core:core-ktx` (also `android.annotation`, `android.content`, `android.graphics`, `android.hardware`, `android.net`, `android.os`, `android.provider`, `android.view`, `android.webkit`, `androidx.core`, `androidx.core:core-splashscreen`, `androidx.datastore`, `androidx.datastore:datastore-preferences`, `androidx.webkit`, `androidx.webkit:webkit`) | yes | 7 | - | none | The Android framework is the platform the port runs under, not a library it replaces. |
| `androidx.activity:activity-compose` (also `androidx.activity`, `androidx.compose`, `androidx.compose.material3:material3`, `androidx.compose.material:material-icons-extended`, `androidx.compose.ui:ui`, `androidx.compose.ui:ui-graphics`, `androidx.lifecycle`, `androidx.lifecycle:lifecycle-runtime-compose`, `androidx.lifecycle:lifecycle-viewmodel-compose`) | yes | 6 | - | none | UI and lifecycle: an application rewrite, not a port. |
| `dev.chrisbanes` | no | 2 | ? | unknown |  |
| `okhttp3.Call` | no | 1 | ? | unknown |  |
| `okhttp3.ConnectionPool` | no | 1 | ? | unknown |  |
| `okhttp3.Dispatcher` | no | 1 | ? | unknown |  |
| `okhttp3.OkHttpClient` | no | 1 | ? | unknown |  |
| `okhttp3.Protocol` | no | 1 | ? | unknown |  |
| `okhttp3.Request` | no | 1 | ? | unknown |  |
| `dev.chrisbanes.haze:haze` | yes | 0 | ? | unknown |  |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | yes | 0 | ? | unknown |  |
| `org.jetbrains.kotlinx:kotlinx-serialization-json` | yes | 0 | ? | unknown |  |
| `kotlinx.coroutines` | no | 9 | tokio, rayon | partial | suspend functions stay in Kotlin in phase 1 |
| `com.squareup.okhttp3:okhttp` | yes | 0 | axum, reqwest | partial |  |
| `kotlinx.serialization` | no | 2 | serde, serde_json | good | Kotlinx serialization maps to serde |

### Pieces, in port order

- wave 0: `app/src/main/java/com/amz/browser/download/engine/` (1656 lines)
- wave 0: `app/src/main/java/com/amz/browser/search/` (103 lines)
- wave 0: `app/src/main/java/com/amz/browser/shield/` (273 lines)
- wave 0: `app/src/main/java/com/amz/browser/ui/theme/` (171 lines)
- wave 1: `app/src/main/java/com/amz/browser/data/` (189 lines)
- wave 1: `app/src/main/java/com/amz/browser/download/` (485 lines)
- wave 1: `app/src/main/java/com/amz/browser/ui/components/` (656 lines)
- wave 2: `app/src/main/java/com/amz/browser/browser/` (584 lines)
- wave 3: `app/src/main/java/com/amz/browser/`, `app/src/main/java/com/amz/browser/ui/screens/`, tangled: one piece (2323 lines)

### Decisions for the user

**D1** (shape): The app is a library, entered through app (app). Port every entry point, in that shape?

> Yes: the Rust crate's public API becomes the library's front door

**D2** (blocked app/src/main/java/com/amz/browser/): app/src/main/java/com/amz/browser/ is blocked: `android.content` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D3** (blocked app/src/main/java/com/amz/browser/browser/): app/src/main/java/com/amz/browser/browser/ is blocked: `android.annotation` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D4** (blocked app/src/main/java/com/amz/browser/data/): app/src/main/java/com/amz/browser/data/ is blocked: `android.content` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D5** (blocked app/src/main/java/com/amz/browser/download/): app/src/main/java/com/amz/browser/download/ is blocked: `android.content` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D6** (blocked app/src/main/java/com/amz/browser/shield/): app/src/main/java/com/amz/browser/shield/ is blocked: `android.content` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D7** (blocked app/src/main/java/com/amz/browser/ui/components/): app/src/main/java/com/amz/browser/ui/components/ is blocked: `android.content` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D8** (blocked app/src/main/java/com/amz/browser/ui/screens/): app/src/main/java/com/amz/browser/ui/screens/ is blocked: `android.content` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D9** (blocked app/src/main/java/com/amz/browser/ui/theme/): app/src/main/java/com/amz/browser/ui/theme/ is blocked: `androidx.compose` has no Rust equivalent. Rework that part in Rust, or keep the unit outside?

> Research the blocker first; then port it with the piece that uses it

**D10** (dependency androidx.core:core-ktx): No crate does what androidx.core:core-ktx does (used by 7 units; The Android framework is the platform the port runs under, not a library it replaces). Reimplement what the app uses, or drop the feature?

> Reimplement only the part the app uses, proved by its recorded cases

**D11** (dependency androidx.activity:activity-compose): No crate does what androidx.activity:activity-compose does (used by 6 units; UI and lifecycle: an application rewrite, not a port). Reimplement what the app uses, or drop the feature?

> Reimplement only the part the app uses, proved by its recorded cases

**D12** (dependency dev.chrisbanes): Which crate replaces dev.chrisbanes (used by 2 units)?

> Research it against primary sources into rust/research/dev.chrisbanes.md before porting what uses it

**D13** (dependency okhttp3.Call): Which crate replaces okhttp3.Call (used by 1 unit)?

> Research it against primary sources into rust/research/okhttp3.Call.md before porting what uses it

**D14** (dependency okhttp3.ConnectionPool): Which crate replaces okhttp3.ConnectionPool (used by 1 unit)?

> Research it against primary sources into rust/research/okhttp3.ConnectionPool.md before porting what uses it

**D15** (dependency okhttp3.Dispatcher): Which crate replaces okhttp3.Dispatcher (used by 1 unit)?

> Research it against primary sources into rust/research/okhttp3.Dispatcher.md before porting what uses it

**D16** (dependency okhttp3.OkHttpClient): Which crate replaces okhttp3.OkHttpClient (used by 1 unit)?

> Research it against primary sources into rust/research/okhttp3.OkHttpClient.md before porting what uses it

**D17** (dependency okhttp3.Protocol): Which crate replaces okhttp3.Protocol (used by 1 unit)?

> Research it against primary sources into rust/research/okhttp3.Protocol.md before porting what uses it

**D18** (dependency okhttp3.Request): Which crate replaces okhttp3.Request (used by 1 unit)?

> Research it against primary sources into rust/research/okhttp3.Request.md before porting what uses it

**D19** (dependency dev.chrisbanes.haze:haze): Which crate replaces dev.chrisbanes.haze:haze (declared, no unit imports it)?

> Research it against primary sources into rust/research/dev.chrisbanes.haze-haze.md before porting what uses it

**D20** (dependency org.jetbrains.kotlinx:kotlinx-coroutines-android): Which crate replaces org.jetbrains.kotlinx:kotlinx-coroutines-android (declared, no unit imports it)?

> Research it against primary sources into rust/research/org.jetbrains.kotlinx-kotlinx-coroutines-android.md before porting what uses it

**D21** (dependency org.jetbrains.kotlinx:kotlinx-serialization-json): Which crate replaces org.jetbrains.kotlinx:kotlinx-serialization-json (declared, no unit imports it)?

> Research it against primary sources into rust/research/org.jetbrains.kotlinx-kotlinx-serialization-json.md before porting what uses it

**D22** (dependency kotlinx.coroutines): kotlinx.coroutines maps to tokio, rayon only in part (used by 9 units; suspend functions stay in Kotlin in phase 1). Use it?

> Use tokio, rayon, and record cases for the behavior it does not cover

**D23** (dependency com.squareup.okhttp3:okhttp): com.squareup.okhttp3:okhttp maps to axum, reqwest only in part (declared, no unit imports it). Use it?

> Use axum, reqwest, and record cases for the behavior it does not cover

**D24** (tangled units): app/src/main/java/com/amz/browser/, app/src/main/java/com/amz/browser/ui/screens/ import each other (2323 lines). Port them as one piece?

> Yes: one piece in wave 3, no glue between its parts

