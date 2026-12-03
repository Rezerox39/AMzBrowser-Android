# AMz Browser (Android — Rust core + classic Android host)

Single-module Android browser. The browser policy and persistent state live in a
Rust crate (`rust/amz-core`); the Android layer is a deliberately small classic
View host around the platform WebView. There is no Compose UI, no ads, no
analytics and no extra permissions.

## Architecture

| Layer | Responsibility |
| --- | --- |
| `rust/amz-core` | Tabs, bookmarks, history, settings, omnibox resolution, suggestions, Ad Shield matching and navigation policy. Persists one atomic JSON snapshot. |
| `app/.../MainActivity.kt` | Classic View toolbar, start page, panels and WebView lifecycle. |
| `app/.../browser/` | WebView client/chrome client, Shield interception and external-scheme handling. |
| `app/.../download/` | Proven segmented, resumable download engine plus the Android MediaStore publisher. |
| `app/.../rust/` | Typed Kotlin facade, Java JNI shim and one-time import of v1.0.16 DataStore data. |

The only native entry point is:

```text
Java_com_amz_browser_rust_RustBridge_dispatch(String json) -> String json
```

`RustApi` wraps every command in typed Kotlin so no Android UI type crosses the
JNI boundary.

## Build locally

Requirements: JDK 17, Android SDK 35, NDK `27.2.12479018`, Rust, `cargo-ndk`.

```bash
# 1. Host tests for the Rust core
cargo test --manifest-path rust/amz-core/Cargo.toml

# 2. Cross-compile the native core into app/src/main/jniLibs
rust/build-android.sh

# 3. Build the APK
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The APK ships `arm64-v8a`, `armeabi-v7a` and `x86_64` builds of
`libamz_core.so`, linked with 16 KB page alignment for newer Android devices.

## Build in the cloud

Push to `main` or `rust-rewrite`, or run **Build AMz Browser APK** from the
Actions tab. The workflow installs the SDK/NDK, runs the Rust tests, builds the
native core for all three ABIs, checks the injected JavaScript and uploads
`AMzBrowser-debug-apk`. Pushing a `v*` tag also publishes a GitHub Release.

## Upgrade behaviour

On the first launch after upgrading from v1.0.16, the app reads the old
`amz_browser_prefs` DataStore once and imports bookmarks, history, tabs, Shield
counters and settings into the Rust core. The old snapshot is left untouched so
a rollback to 1.0.16 still works. Private tabs are never written to disk.

The import only happens for an in-place update, which requires both APKs to be
signed with the same key. The public CI artifacts are debug-signed with a
per-run key, so installing the rewrite over a released v1.0.16 APK usually
requires an uninstall first (and that removes the old app data). Sign both
builds locally with the same keystore if you want to exercise the import.

## Deliberate limits

- WebView rendering, file pickers, downloads publishing and lifecycle stay in
  Kotlin because they are Android platform APIs.
- Network suggestions and blocklist refresh run in Rust on background threads.
- `main` and tags through `v1.0.16` are kept untouched; the rewrite lives on the
  `rust-rewrite` branch until device verification is complete.
