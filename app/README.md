# ZH Code Android app (scaffold)

Kotlin + Jetpack Compose app module. It is a starting point, not yet compiled:

- `MainActivity.kt` — dashboard with lane/engine status, Termux relay and guard
  controls.
- `lane/LaneClient.kt` — loopback probes of `127.0.0.1:41988/__zh/status` and
  the engine on `127.0.0.1:4096`.
- `termux/TermuxRelay.kt` — sends `sh ~/.zh/serve.sh` to Termux through its
  `RUN_COMMAND` service. Termux needs `allow-external-apps=true` in
  `~/.termux/termux.properties`, and the app needs the
  `com.termux.permission.RUN_COMMAND` permission (already in the manifest).
- `guard/Wall.kt` — wall model + parser (mirror of `guard/zh_guard.py`).
- `guard/GuardService.kt` — foreground watchdog service with notification.

## Building

Needs JDK 17 and the Android SDK (compileSdk 36, AGP 8.7.3, Kotlin 2.0.21).
Open the repo root in Android Studio or run:

```sh
./gradlew :app:assembleDebug
```

The Gradle wrapper is not committed yet; generate it once with a local Gradle
installation (`gradle wrapper --gradle-version 8.9`) or let Android Studio
create it.

## Next

The VPN service (WireGuard-Go), WARP registration client, pool persistence and
rotation engine are the next pieces — see `docs/04-roadmap.md`.
