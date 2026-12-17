# ZH Code Android app

Kotlin + Jetpack Compose app module (compileSdk 36, minSdk 26). It is isolated
from ZappCode/OpenCode installs: engine port `4097`, lane port `41989`, data
under the app's private storage and the Termux user's `~/.zh/`.

## Modules

- `MainActivity.kt` — setup, guard, tunnel and session-backup cards plus the
  chat/workbench tab. The workbench is the engine's own web UI in a hardened
  WebView, opened with a short-lived pairing URL.
- `engine/EngineClient.kt` — authenticated loopback HTTP to `/api/info`,
  `/api/pair`, `/api/session`, and session export/import. Exact engine version
  `2.4.1` is the only ready state.
- `engine/EngineWebView.kt` — JavaScript-enabled WebView restricted to the
  loopback engine, third-party cookies off, HTTP auth supplied only to
  `127.0.0.1`, external links opened in the browser, downloads not saved
  silently.
- `engine/SessionTransfer.kt` — validates exported transcripts (≤ 32 MB,
  `ses…` identifiers) and strips unrelated options before import.
- `engine/DeviceIdentity.kt` — per-install 64-hex device token in app-private
  storage.
- `vpn/TunnelController.kt` — WireGuard-Go backend; imported configs are
  rewritten to include only `com.termux` with MTU 1280 and stored encrypted via
  Android Keystore (`SecureConfig.kt`).
- `lane/LaneClient.kt` — loopback probe of `127.0.0.1:41989/__zh/status`.
- `termux/TermuxRelay.kt` — sends bounded commands to Termux through its
  `RUN_COMMAND` service. Termux needs `allow-external-apps=true` in
  `~/.termux/termux.properties`; the app holds `com.termux.permission.RUN_COMMAND`.
- `termux/PayloadServer.kt` — one-shot nonce-protected loopback server that
  hands the host bundle to Termux (`SHA-256`-checked before extraction).
- `guard/Wall.kt`, `guard/GuardService.kt` — wall model/parser and foreground
  watchdog.

## Building

Needs JDK 17 and the Android SDK (compileSdk 36). The Gradle wrapper is
committed (Gradle 8.11.1):

```sh
./gradlew --no-daemon testDebugUnitTest lintRelease assembleDebug assembleRelease
```

CI runs the same command on every push and uploads APKs and lint reports.
Release builds are not debuggable; network security config permits cleartext
only for `127.0.0.1` and `localhost`.

## Not yet implemented

Automatic Cloudflare WARP registration, identity pool persistence, rotation,
and the Kotlin guard loop remain planned — see `docs/04-roadmap.md`.
