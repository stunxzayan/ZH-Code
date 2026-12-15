# ZappCode teardown (verified notes)

These are the notes ZH Code was designed from. They describe **ZappCode**
(`github.com/urzappy/ZappCode`, Android package `com.zapp.net`) as observed in
its public releases and in the release APK `v1.0.521`, not ZH Code itself.

- Repository: downloads-only. `README.md` plus 9 GitHub releases; no source
  tree, no license.
- Latest APK analysed: `1.0.521`, 142,703,593 bytes,
  SHA-256 `ae3ba732e224b226a9427544ed6f0c097a01bd7a2c625127df617cff1bcdeb89`.
- Manifest: `versionCode=521`, `minSdk=26`, `targetSdk=36`, one activity
  (`MainActivity`), `application` class `ZappApp`.
- The README shipped in the repo documents roughly v1.0.174; the APK is far
  ahead (Tor lane, custom proxy pool, Shizuku keep-alive, ADB pairing, relay
  dial, MCP server, multi-account allowance, engine backup). The APK is the
  authoritative source.

## 1. What the product is

An Android "phone-only AI coding workbench":

1. The app bundles **Termux 0.118.3** as a raw asset
   (`assets/termux/termux.apk`, 113,880,067 bytes) so the user does not have
   to install it from F-Droid.
2. On first run the Termux side downloads the **OpenCode** engine
   (`opencode-linux-arm64`, release v2.4.1: tarball 128,876,799 bytes,
   unpacked binary 269,536,248 bytes) and runs it with **glibc-runner**
   (`grun`, not `proot`) on `127.0.0.1:4096`.
3. The app renders the OpenCode web UI in a WebView (the chat, projects,
   settings screens in the recordings) and talks to the engine on loopback.
4. The differentiator is a **guard** subsystem: when the provider reports a
   free-tier usage limit, the guard rotates the device's Cloudflare WARP
   registration to obtain a fresh IPv6 `/64` and therefore a fresh free
   allowance, within strict limits. It also carries Termux traffic through a
   WireGuard tunnel that it builds itself in-process.

## 2. APK anatomy

- **Code**: 15 dex files (`classes.dex` 43.7 MB + `classes2..14.dex`), Kotlin,
  Jetpack Compose Material 3, single-activity UI. `classes6.dex` holds the
  guard engine (`com.zapp.net.guard`, ~40 classes), `classes8.dex` holds
  `termux`, `vpn`, `backup`, `classes7.dex` the UI/onboarding.
- **Native**: `libwg-go.so`, `libwg-quick.so`, `libwg.so` (WireGuard-Go),
  plus bundled glibc `libocld.so` and `liboclibc.so` for the engine.
- **Assets**:
  - `lane/zapp_lane` (420,120 B): arm64 PIE HTTP CONNECT proxy, compiled
    with Android clang 18.0.1 from `/sdcard/Documents/ZAPP/lane/zapp_lane.cpp`.
  - `lane/proxy.bin` (61,159 B), `lane/serve.bin` (40,422 B),
    `lane/skills.bin` (127,074 B): AES-256-GCM encrypted payloads.
  - `zapp_proxy_restart.sh`: plaintext installer for a legacy Python proxy.
  - `termux/termux.apk` (113,880,067 B): bundled Termux.
- **Packaging flags**: `debuggable=true` (0xffffffff), `usesCleartextTraffic=true`,
  `extractNativeLibs=true` — the README's claim that the release is not
  debuggable is false in 1.0.521.

### 2.1 Manifest components

- Permissions: INTERNET, ACCESS_NETWORK_STATE, FOREGROUND_SERVICE
  (+SPECIAL_USE), POST_NOTIFICATIONS, WAKE_LOCK, RECEIVE_BOOT_COMPLETED,
  REQUEST_INSTALL_PACKAGES, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
  `com.termux.permission.RUN_COMMAND`, `moe.shizuku.manager.permission.API_V23`.
- `com.zapp.net.vpn.ZappVpnService` (VPN service; special-use subtype says
  "rotating Cloudflare /64 identities") and `com.wireguard.android.backend.GoBackend$VpnService`.
- `com.zapp.net.guard.GuardForegroundService`, `guard.BootReceiver`.
- Termux relays: `termux.CmdRelay` (`com.zapp.net.RELAY`),
  `termux.EgressReceiver` (`com.zapp.net.EGRESS`), `termux.TermuxProbeReceiver`,
  `guard.VpnRelay` (`com.zapp.net.VPN`).
- Shizuku provider/host for keeping Termux alive (disabling ROM auto-start
  and memory-killer kills).

## 3. The core trick: `/64`-scoped free tier

OpenCode's free tier meters by **egress IPv6 `/64`**, not by account. A fresh
`/64` gets a fresh allowance. Cloudflare WARP hands each registration its own
IPv6 address inside a `/64`, so a new WARP registration = a new `/64` = a new
free allowance.

That only works if provider traffic actually leaves on the rotated address.
Two problems had to be solved:

- **IPv4 leakage**: the provider has a shared WARP IPv4 NAT, so without a
  proxy the server dials IPv4 and the rotation is invisible. The legacy lane
  (`zapp_proxy.py`) resolved **AAAA only** for `opencode.ai`/`opencode.com`
  and connected to the tunnel prefix (`2606:4700:110:` or `2a09:bac5:`) with
  `HTTPS_PROXY` pointed at it.
- **The app's own sockets bypass its VPN**: on Android a `VpnService`'s own
  sockets do not enter the tunnel it built, and the tunnel only includes
  `com.termux`. A proxy running inside the app therefore saw the carrier
  (`warp=off`); the proxy must run with Termux's uid so its `connect()` enters
  `tun0`. That is why the lane is a binary in `$HOME` started by Termux, not a
  Kotlin object in the app.

## 4. Guard engine (`com.zapp.net.guard`)

### 4.1 Classes

- **`RotationEngine`** (6,237 decompiled lines): the orchestrator. Registration,
  proving, hopping, reserve fill, burn lists, account walls, edge supply.
- **`WarpPool` / `WarpReg` / `PoolData` / `SpendEntry`**: persisted pool of WARP
  identities with per-identity spend.
- **`CloudflareRegister`**: registers a new WARP identity against
  `https://api.cloudflareclient.com/v0a2302/reg` (X25519 key pair generated
  locally, peer public key, config returned). Deletes registrations when
  retiring an identity.
- **`WallGate`**: serialises wall rotation (mutex). `FREE_WALL_HOPS = 5`,
  `COOLDOWN_MS = 75 s`, `EGRESS_DEADLINE_MS = 40 s`; after a hop it waits for
  egress proof before advertising the new address.
- **`WallCore` / `WallPause` / `WallLedger`**: the wall state machine and
  persisted counters (`zapp_engine` SharedPreferences).
- **`QuotaWall`**: typed wall model and response parser.
- **`GuardLoop`**: ticks every 10 s (`TICK_MS = 10000`). Reads a queued wall,
  waits for cooldown, waits until no request is streaming and no rotation owns
  the tunnel, then calls `WallGate.rotateOnce`.
- **`ProxyKeeper`**: watchdog for the lane (every 3 s, port 41988), relays the
  lane launcher script to Termux, watches the engine on 4096 and sends boot
  relays when the engine stops answering.
- **`Reserve`**: `LIMITED_SLOTS = 5`, some parked spares; `WarpPool` has
  `POOL_LIMITED = 20`, budget `2,200,000` tokens, tired at 1.6 M, warm at
  1.1 M, window 1 h, stale after 2 h.
- **`AutoRepair`, `Repair`, `Recovery`, `FallbackLane`, `Doctor`, `HandOver`,
  `AddressCheck`, `AddressHeat`, `EdgePins`, `EdgeApply`, `KeyGen`,
  `BlacklistEntry`, `RegisterLadder`, `RouteStatus`, `TunnelGate`, `NetPulse`,
  `NetWatch`**.

### 4.2 Wall classification (`QuotaWall`)

Parses SSE/JSON error frames (`session.step.failed`, `session.error`,
`message.error`, `session.step.ended`) and plain error text:

| Type | Trigger | Scope |
|---|---|---|
| `FreeLimit` | `FreeUsageLimitError`, "Free usage limit reached.", message `provider.free-limit` | address-scoped |
| `GoLimit` | `GoUsageLimitError`, "OpenCode Go usage limit reached." | account |
| `BudgetLimit` | `BudgetLimitError`, "You've reached the spend limit for this model." (`coverage: models` → per-model), "Workspace usage limit reached." | account |
| `ChatGptLimit` | ChatGPT-specific text | account |
| `RateLimit` | rate-limit text | account |
| `Quota` / `Other` | other quota/credits wording | account |

Free-limit deadline: a stated retry-after is clamped to `[15 s, 3 h]`;
without one it waits until **00:00 UTC** (minimum 1 minute). A free-limit
retry ≥ 10 min is treated as **account-wide** (`isSharedBudget`).

### 4.3 Rotation policy

From `WallCore`, `WallPause`, `WallGate`:

- `COOLDOWN_MS = 75 s` between hops, `BACKOFF_MS = 120 s`, `FAILED_HOPS_MAX = 5`,
  `ROTATION_RETRY_SECONDS = 120`.
- `FREE_WALL_HOPS_MAX = 2` per free-limit window; `FREE_WALL_REBUILDS_MAX = 2`.
- Free-wall wait ladder: `{15 s, handshake grace, 60 s, 120 s, heartbeat
  stale}` capped at `FREE_WALL_PAUSE_CAP_MS = 5 min`.
- Account-wide free wall: if fewer than 2 fresh addresses have been tried, the
  policy still allows trying (`hop 1 of 2`, `hop 2 of 2`) with the note
  "a fresh /64 is still worth trying"; after 2 spent hops it pauses on the
  ladder instead of burning registrations.
- Non-address-scoped walls (Go, budget, workspace, rate) never rotate.
- `WallGate.rotateOnce` re-checks the cooldown, refuses after 5 free hops in a
  window ("the request itself is too big, not the address"), calls
  `RotationEngine.hop`, then `awaitEgress`; only a proven address is counted
  and published.
- `RotationEngine` tracks burned `/64`s and `/48` families (a burned `/64`
  poisons its `/48` for rebuilds; `BURNED64_MAX = 200`, `BURN_TRUST_MS = 10 min`,
  `BURNED64_DAY_MS = 24 h`), proves candidates by handshake, and keeps edge
  pins.

### 4.4 VPN layer (`ZappVpnService`)

- Built on WireGuard-Go (`GoBackend`), plus a custom `ZappVpnService` that
  assembles a WireGuard `Config` from a pool registration:
  - interface address = WARP IPv6, optionally an IPv4 `/32`;
  - DNS `2606:4700:4700::1111`, `1.1.1.1`;
  - **only `com.termux` is included** (`includeApplication("com.termux")`);
  - MTU 1280;
  - peer allowed IPs `::/0` and `0.0.0.0/0`, endpoint = chosen edge, public
    key = registration peer key.
- Actions: `START`, `START_USER`, `STOP`, `HOT_SWAP`, `FILL_POOL`; extras
  `reg_id`, `rotate_edge`, `force`, `idle_swap`.
- Keeper/proof constants: handshake verdict 6.5 s, stale 135 s, no handshake
  180 s, dead handshake grace 120 s, rekey budget 5 s / 4 attempts, proof
  restore max 10 min, `turnIsLive` (180 s in-flight / 60 s carry lease) so a
  live request is never interrupted by a rotation.

## 5. The encrypted lane payloads

`Vault.kt` (`com.zapp.net.termux.Vault`) decrypts `assets/lane/*.bin`:

- `key = SHA-256( XOR(P[i], 90) || "|com.zapp.net|lane-v1" )`
  with a 64-byte constant array `P`.
- Blob layout: `bytes[0..12)` = GCM IV; `bytes[12..28)` = displaced 16-byte
  block; ciphertext = `bytes[28..] || bytes[12..28]` (the tag ends up last).
- Cipher: `AES/GCM/NoPadding`, 128-bit tag, no AAD.

Decrypted contents:

- `zapp_proxy.py` — 61,147 B legacy Python lane: HTTP CONNECT proxy on
  41988, AAAA-only pinning for `opencode.ai`/`opencode.com`, edge pool and
  re-roll, strict fail-closed, modes `warp`/`tor`/`custom`, status JSON,
  tunnel carry clock (`TUNNEL_ALIVE_S = 30`, dead after 20 s, reprobe 45 s,
  pinned deadline 18 s / retry 4 s).
- `serve.sh` — 40,410 B Termux host bootstrap (see §6).
- `skills.tar.gz` — 127,062 B archive of 45 OpenCode agent skills
  (`android-cli`, `apk-reverse`, `kotlin`, `cpp-pro`, …) unpacked into
  `~/.config/opencode/skills` and `~/.agents/skills`.

## 6. Termux host bootstrap (`serve.sh`)

Adapted faithfully in `host/serve.sh` here. Key mechanics:

- **Environment**: `PATH`, `HOME`, `TMPDIR/TMP/TEMP` (missing `TMPDIR` breaks
  opencode with `EACCES: mkdir '/tmp/opencode'`); `termux-wake-lock` time-boxed
  to 5 s so Termux is not frozen while a turn streams.
- **Password**: `OPENCODE_SERVER_PASSWORD` is the app's per-install device
  token (64 hex). If absent, `serve.sh` generates a stable one in
  `$HOME/.zapp/server.pw`; the app authenticates with `-u opencode:<token>`.
- **Single instance**: atomic `mkdir $HOME/.zapp/serve.lock` with stale-pid
  recovery.
- **Stages published to the app**: `$HOME/.zapp/status` lines
  `stage|epoch|total_bytes|file` and `$HOME/.zapp/beat` rewritten every 3 s.
  Stages: `mirror`, `python`, `download`, `check`, `unpack`, `glibc`, `start`,
  `ready`, `lanefail`.
- **Package manager safety**: every apt/curl call strips proxy variables
  (`no_proxy_run`) because a dead lane port 41988 otherwise breaks apt; a
  fresh Termux has an empty `sources.list` so the script tries three known
  mirrors and proves the index with `apt-cache show python`; dpkg lock
  contention is retried.
- **Engine**: downloads
  `https://github.com/sst/opencode/releases/download/v2.4.1/opencode-linux-arm64.tar.gz`
  (pinned v2.4.1 because 2.3.2 silently dropped the 2.4 config shape; needs
  GLIBC 2.34, glibc-runner ships 2.44), verifies with `tar -tzf`, unpacks to
  `$HOME/.opencode/bin`, installs `glibc-repo` + `glibc-runner` when `grun`
  is missing, refuses to fall back to proot.
- **Lane**: calls `$HOME/.zapp/lane/up.sh`; retires any legacy Python lane
  because it builds a nested WARP inside the app's tunnel and fails closed;
  primary C++ lane is `$HOME/zapp_lane` (in 1.0.521 the launcher wants
  420,120 B fetched from the app's loopback relay `http://127.0.0.1:41987/__zapp/lane`;
  older builds fetched `tools-1/zapp_lane` from GitHub, 403,072 B).
- **Proxy wiring**: exports `HTTPS_PROXY/HTTP_PROXY` to
  `http://127.0.0.1:41988` (or `41987` when `~/.zapp/tor-lane` exists and
  answers), `NO_PROXY=127.0.0.1,localhost,::1`, and mirrors the same six keys
  into `~/.config/opencode/service.json`. Fails open if the lane is down.
- **Server liveness** (`answers()`): `GET http://127.0.0.1:4096/api/agent`
  with `-u opencode:$OPENCODE_SERVER_PASSWORD`; 200/403 = ours; 401 = stale
  password (a different server holds the port) → replace; 000 = wedged.
  Kills across SELinux domains with `run-as com.termux kill -9`.
- **Restart rule**: a live server is left alone unless its `/proc/pid/environ`
  lacks the current `HTTPS_PROXY` (a pre-lane server can never pick it up), so
  an in-flight turn is not killed needlessly.
- **Launch**: `cd "$HOME"` (the working directory is the OpenCode project
  key), `setsid "$GRUN" "$BIN" serve --port 4096 --hostname 127.0.0.1`, then
  pre-warms `/api/agent`, `/api/session`, `/api/provider`, `/api/model`.
- **Status docs**: `serve.sh` also writes `/sdcard/zapp_serve.log` or
  `$HOME/zapp_serve.log` depending on a real create-write probe, and mirrors
  lane decisions to logcat tag `ZAPP_LANE`.

## 7. Traffic path

```
OpenCode engine (Termux, grun) ──HTTPS_PROXY──▶ zapp_lane :41988 (Termux uid)
                                                   │ CONNECT, AAAA for *.opencode.ai
                                                   ▼
                                      tun0 (WireGuard-Go, 172/10.x + WARP IPv6 /64,
                                            only com.termux included)
                                                   │
                                                   ▼
                                     Cloudflare edge (chosen from AAAA pool)
                                                   │
                                                   ▼
                                         api.opencode.ai
```

Tor lane: `~/.zapp/tor-lane` switches `HTTPS_PROXY` to `:41987`, Zapp's own
proxy that dials a Tor exit. Custom proxy mode: `egress_mode.json` can select
a user proxy (`custom_proxy`, `custom_type` socks5, pool count/current node).

## 8. App ↔ Termux relay and updates

- The app cannot write Termux's private `$HOME`. It runs a loopback
  `PayloadServer` (ephemeral port) and asks Termux, via `RUN_COMMAND`
  (`com.termux.RUN_COMMAND`, `RUN_COMMAND_PATH=.../bin/sh`,
  `RUN_COMMAND_BACKGROUND=true`), to fetch payloads with `curl`/`wget`. The
  only manual step is pasting `allow-external-apps=true` +
  `termux-reload-settings` into Termux once.
- Onboarding: 4 steps (Termux, identity/IPv6 read, account, guard), plus
  diagnostics (`Doctor`, `Repair one tap`).
- Update: `https://github.com/urzappy/ZappCode/releases/latest/download/latest.json`
  first, GitHub API `/repos/urzappy/ZappCode/releases/latest` fallback;
  verifies SHA-256, installs through the Android installer; data survives
  in-place updates. The in-app changelog modal shows per-version notes.

## 9. How ZappCode itself was built (reconstructed pipeline)

- Android app in **Kotlin + Jetpack Compose Material 3**, single activity,
  multidex (15 dex), R8/minify presumably on for library code.
- Native modules: WireGuard-Go prebuilt `.so`s; a custom **C++17 bionic**
  lane binary compiled with Android NDK clang 18.0.1 (built dynamically, not
  `-static`: a static bionic binary hit a TLS-segment alignment error and lost
  `getaddrinfo`).
- Host scripts and Python proxy authored as plain files, then encrypted into
  `assets/lane/*.bin` with the `Vault` scheme above and decrypted at runtime
  by `Vault.readBytes`.
- Bundled Termux APK shipped verbatim as an asset.
- Distribution through GitHub Releases: the repo holds only README and release
  assets (`latest.json`, APK, `tools-1/zapp_lane`). Release notes read like an
  engineering log ("Measured …", versions 1.0.95 → 1.0.521).
- Development method visible in the code comments: every fix cites a
  measurement (date, time, pid, log line) from the actual phone; comments are
  used as an incident log.

## 10. Engineering lessons encoded in the code

- Do not run the glibc engine under proot; use glibc-runner / real linker.
- Termux jobs need `TMPDIR`, wake lock, `setsid`, and a private copy of the
  engine binary; RunCommandService teardown reaps its process group.
- `apt` must never inherit a dead lane proxy; empty `sources.list` on fresh
  Termux must be replaced and verified with `apt-cache show`.
- `[ -w /sdcard ]` is not a create test; probe by creating a file.
- A port that answers is not a version check; compare a size/hash before
  keeping an old binary.
- Never `rm` the old binary before the replacement is downloaded; rename
  atomically.
- A 401 on the health probe may be a stale password, not a dead server.
- Different SELinux domains (`untrusted_app_27` vs `runas_app`) block `kill`;
  `run-as com.termux` fixes it.
- The VPN must include only `com.termux`; an app-side proxy never sees the
  tunnel.
- Rotations are expensive (Cloudflare rate-limits registrations per source):
  two free-wall hops, then wait/backoff, and stop when the wall is
  account-wide.
- Size walls are solved by compaction/switch model; time walls by waiting
  until 00:00 UTC; account walls are not solved by rotation.

## 11. Known inconsistencies

- README claims the release is not debuggable; the 1.0.521 manifest has
  `debuggable=true` and `usesCleartextTraffic=true`.
- README version (v1.0.174) lags the shipped feature set by hundreds of
  builds.
- The repo has no license and no source; all behaviour above is from APK
  inspection and decryption of shipped assets.
