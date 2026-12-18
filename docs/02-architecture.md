# ZH Code architecture

ZH Code is a phone-only AI coding workbench built around the same split that
makes ZappCode work: an **Android app** for UI, tunnel and guard policy, and a
**Termux host** for the engine and egress lane. It is a clean-room
reimplementation: no ZappCode code or assets are used; only the architecture
and protocol shapes were studied (see `01-zappcode-teardown.md`).

## 1. Design goals

1. **Phone-only**: engine, tunnel and proxy all run on the phone; no PC, no
   root.
2. **Measured, not guessed**: every state shown in the UI comes from a real
   probe (lane status, authenticated engine version, tunnel counters, bound
   socket proof).
3. **Isolated**: engine port `4097`, lane port `41989`, data under `~/.zh/`
   and app-private storage; existing ZappCode/OpenCode installs are untouched.
4. **Fail visibly**: strict mode fails closed for pinned provider hosts;
   authentication failures and version mismatches never count as ready.
5. **No secret literals**: the engine password is a per-install 64-hex token
   handed over in the environment; tunnel configs are encrypted with Android
   Keystore.

## 2. Component map

```
┌──────────────────────────── Android app (dev.zhcode.app) ─────────────────────────────┐
│  MainActivity (Compose)                                                               │
│    ├─ EngineClient       loopback HTTP with device token: /api/info, /api/pair,       │
│    │                     session list/export/import; only exact v2.4.1 is READY       │
│    ├─ EngineWebView      hardened WebView around the engine's own UI via pairing URL   │
│    ├─ SessionTransfer    validated ≤ 32 MB JSON transcript export/import               │
│    ├─ LaneClient         reads http://127.0.0.1:41989/__zh/status                     │
│    ├─ TunnelController   WireGuard-Go backend, encrypted config import, Termux-only    │
│    ├─ WarpClient/Manager register/spare-pool, build config, authenticated delete │
│    ├─ WarpStore          encrypted WARP identity/spares/burn book/pending-delete  │
│    ├─ SecureConfig       JSON config encrypted with Android Keystore                   │
│    ├─ TermuxRelay        RUN_COMMAND → setup/start/control/verify/verify.sh            │
│    ├─ PayloadServer      nonce-protected loopback handoff of host bundle (SHA-256)     │
│    ├─ GuardService       foreground watchdog (3 s tick)                                │
│    └─ WallParser/Policy  wall classification + rotation policy (mirror of zh_guard.py) │
└───────────────────────────────────────────────────────────────────────────────────────┘
                 │ loopback HTTP + broadcasts                 ▲ status / stage / proof
                 ▼                                            │
┌──────────────────────────── Termux host ($HOME/.zh) ─────────────────────────────────┐
│  serve.sh   token check, flock, authenticated /api/info, lane start, pinned engine     │
│  up.sh      lane launcher: one zh_lane on 127.0.0.1:41989, flock, no process scans     │
│  control.sh pause/resume, strict flags, route mode, proof invalidation                │
│  verify.sh  trace probe through the lane + route_proof.py socket-source check          │
│  zh_lane    C++17 HTTP CONNECT proxy: /__zh/status, strict mode, tunnel source bind    │
│  opencode   pinned v2.4.1 arm64 engine via grun, serve --port 4097 --hostname 127.0.0.1│
└───────────────────────────────────────────────────────────────────────────────────────┘
                 │ CONNECT (HTTPS_PROXY=http://127.0.0.1:41989)
                 ▼
        tun0 (WireGuard-Go, only com.termux)  ──▶  Cloudflare edge  ──▶  provider
```

### 2.1 Android side (Kotlin, `app/`)

| File | Role |
|---|---|
| `MainActivity.kt` | Setup, guard, tunnel and session-backup UI; chat tab hosts the workbench |
| `engine/EngineClient.kt`, `engine/EngineKeeper.kt` | Authenticated loopback HTTP and pairing URL creation; bounded outage-confirmation/backoff policy for restarting the Termux host via idempotent `serve.sh` |
| `engine/EngineEventStream.kt`, `engine/SseParser.kt` | Bounded loopback SSE stream/parser for real engine events |
| `engine/EngineWebView.kt` | Loopback-only WebView with HTTP auth for the device token |
| `engine/SessionTransfer.kt` | Session list, transcript validation, export/import API |
| `engine/DeviceIdentity.kt` | Per-install 64-hex token in app-private storage |
| `vpn/TunnelController.kt`, `vpn/TunnelKeeper.kt` | WireGuard-Go state, Termux-only config import, tx/rx + handshake counters and freshness evaluation |
| `vpn/SecureConfig.kt` | Android Keystore-encrypted storage (tunnel, WARP identity) |
| `vpn/WarpIdentity.kt` | Strict WARP identity validation and wg-quick config builder |
| `vpn/WarpClient.kt` | Bounded `POST /reg` and bearer-authenticated `DELETE /reg/{id}` client |
| `vpn/WarpPool.kt`, `vpn/WarpStoreData.kt`, `vpn/WarpStore.kt` | IPv6 `/64` burn book, encrypted store JSON codec, spare-pool data and Keystore store |
| `vpn/WarpManager.kt` | Identity lifecycle, validated spare consume/reserve, burn checks, cleanup |
| `termux/TermuxRelay.kt`, `termux/PayloadServer.kt` | Host bundle handoff and commands (setup, start, control, verify, lane restart) |
| `lane/LaneClient.kt`, `lane/LaneKeeper.kt` | Loopback-only lane status probe with canonical proof fields; bounded outage-confirmation and exponential-backoff policy for restarting the Termux lane |
| `guard/GuardPolicy.kt`, `guard/GuardCard.kt` | Pure bounded rotation policy and solid/parked/runway guard card projection (wall type, reason, next action) |
| `guard/GuardEventParser.kt`, `guard/GuardRuntime.kt` | Real/legacy engine event extraction, dedupe, policy state, hold wiring |
| `guard/WallLedger.kt`, `guard/GuardStateStore.kt`, `guard/ResumeQueue.kt` | Encrypted bounded ledger, policy state and held-prompt queue |
| `guard/PromptHistory.kt`, `guard/RouteProofGate.kt`, `guard/Ipv6Text.kt` | Text-only latest-prompt extraction, proof/idle/address gate, RFC 5952 normalization |
| `guard/RotationOrchestrator.kt` | Fail-closed automatic hop (disconnect, fresh WARP identity, reconnect, verify) and proof-timeout gate |
| `guard/GuardEngineActions.kt`, `guard/GuardService.kt` | Active-session/resume API checks, foreground SSE/status/resume, automatic-hop and one-tap repair workers, tunnel keeper, lane restart watchdog and engine host watchdog |
| `update/UpdateManifest.kt`, `update/UpdateClient.kt` | Strict release manifest validation, pinned GitHub fetch and bounded SHA-256-verified APK download |
| `WorkbenchViewModel.kt` | Setup/guard/tunnel actions, update check/download/install handoff to the Android package installer via private FileProvider cache |

Automatic WARP registration now builds a validated wg-quick config (IPv6
`/128`, optional IPv4 `/32`, advertised endpoint/ports, WARP DNS, MTU 1280),
stores the identity and token encrypted, and queues replaced identities for
bearer-authenticated deletion with bounded retries. A spare pool (max two,
with one parked while the route is healthy and idle) lets a hop consume a
validated identity immediately; a bounded encrypted burn book remembers used
addresses and their `/64` for 24 h, so a reused address is rejected rather
than counted. The foreground guard
consumes authenticated engine SSE events, dedupes one wall's retry/step/
execution variants by session and kind, persists encrypted ledger/policy/held
prompts, resumes at most one held text-only prompt only after fresh idle
lane proof for a different tunnel address while the session is inactive, and
executes a policy `HOP` while the lane is idle with no active session by
consuming a spare or registering a fresh WARP identity, reconnecting and
waiting for a fresh proof of the new address. The route card also evaluates
the backend's last WireGuard handshake timestamp and tx/rx counters
(`TunnelKeeper`), marking handshakes fresh, stale or missing since connect;
this never substitutes for egress proof. `TunnelKeeperPolicy` drives a bounded
same-identity reconnect when the handshake is stale or absent while the
engine is ready, the WARP lane is idle with no active session and no other
route transition owns the lock: it invalidates the old proof, reconnects,
requests verification and backs off exponentially (60 s, 120 s, then 600 s
max) without registering a new identity or counting a hop. A separate lane
watchdog confirms a lane outage while the engine is ready and no route
mutation is in flight, then asks Termux to run idempotent `up.sh` (which
takes `lane.lock` and checks `/__zh/status` identity) after invalidating the
old proof, with exponential backoff (30 s, 60 s, 120 s max) that resets after
30 s of stable health. Once the restarted lane answers, the guard requests
route verification for the current WARP tunnel address if the tunnel is up.
A separate engine host watchdog probes authenticated `/api/info`; only a
confirmed `UNAVAILABLE` engine (not token rejection or an unexpected server
on the port) asks Termux to run idempotent `serve.sh` with the per-install
token, backing off 30 s → 60 s → 120 s → 240 s → 300 s max and resetting
after 30 s of stable READY. `serve.sh` keeps its lock and fails closed on
auth/version conflicts without killing any process. Still planned: hot
swap without tearing down the TUN (WireGuard-Go's public `setState` tears the
old tunnel down when the config changes; see roadmap).

### 2.2 Termux side (`host/`, `lane/`)

| File | Role |
|---|---|
| `host/install.sh` | Builds lane; installs `serve.sh`, `up.sh`, `control.sh`, `verify.sh`, `route_proof.py` |
| `host/up.sh` | Idempotent lane launcher with `flock` and HTTP identity check |
| `host/serve.sh` | Token/lock checks, authenticated version probe, lane start, pinned engine install and launch |
| `host/control.sh` | Writes route/strict/pause control files and removes stale proofs |
| `host/verify.sh`, `host/route_proof.py` | Runs trace probe through lane and validates bound tunnel source |
| `lane/zh_lane.cpp` | C++17 lane proxy: status, CONNECT, bounded relay, strict mode, tunnel binding |

### 2.3 Guard reference (`guard/`)

`guard/zh_guard.py` is the executable specification of wall classification
and rotation policy, with unit tests in `guard/tests/test_guard.py`.

## 3. Ports and control files

| Port | Owner | Purpose |
|---|---|---|
| `4097` | opencode engine (Termux uid) | Local API + web UI, loopback only |
| `41989` | `zh_lane` (Termux uid) | Egress proxy, `HTTPS_PROXY` target |

Control files under `$HOME/.zh/` (created `0700`/`0600` under `umask 077`):

- `egress_mode.json` — `{"mode":"warp"}` or `{"mode":"direct"}`.
- `strict_proxy.flag` — when present, lane reports `strict:true` and blocks
  pinned hosts instead of silently using the direct route.
- `paused.flag` — stop admitting new connections while existing streams finish.
- `status` — `stage|epoch|total_bytes|file` published by `serve.sh`.
- `server.pw`, `serve.lock`, `lane.lock`, `status`, `serve.log`, `lane.log`.
- `lane-proof.json` — written by the lane with the actual bound IPv6 source
  for a `cloudflare.com:443` probe.
- `route-proof.json` — short-lived verified proof; expires after 120 seconds
  and is removed on route changes.

`GET /__zh/status` returns identity, mode, strict/paused state, active and
total connection counts, byte totals, error count, bounded per-host
connection/byte/error totals (hostname, no payloads logged), host stage/progress,
`proof_at`/`proof_source` (only while verified), and `tunnel_verified` (true
only while a valid, fresh `route-proof.json` has a checked timestamp and an
IPv6 source in WARP mode).

## 4. Request flow

1. The app generates/reuses a per-install 64-hex token. Setup starts a
   nonce-protected loopback `PayloadServer` serving the SHA-256-verified host
   bundle to Termux, then runs `install.sh` and `serve.sh`.
2. `serve.sh` validates the token, takes `serve.lock` with `flock`, probes
   `GET /api/info` with Basic auth, and treats only HTTP 200 with JSON version
   `2.4.1` as ready. A 401/403 is an auth conflict; HTML or another version is
   incompatible — no process is killed and no engine is replaced.
3. `up.sh` keeps one lane on `127.0.0.1:41989` (verified via `/__zh/status`).
   If the engine binary is absent, `serve.sh` checks architecture, downloads
   the pinned v2.4.1 archive, verifies its SHA-256, extracts only `opencode`,
   installs `glibc-runner` if needed and launches
   `grun opencode serve --port 4097 --hostname 127.0.0.1` with isolated
   `XDG_*` directories and `HTTPS_PROXY=http://127.0.0.1:41989`.
4. The app waits for the authenticated `/api/info` probe, opens the workbench
   with a one-time `/api/pair` URL, and loads the engine UI in the hardened
   WebView. Provider requests from Termux enter the WireGuard tunnel.
5. With an imported WireGuard config, the app connects only `com.termux`.
   `verify.sh` probes Cloudflare trace through the lane; `route_proof.py`
   requires the lane's recorded bound IPv6 source to equal the tunnel's IPv6
   address, `warp=on|plus`, and a public IPv6 trace address.
6. The foreground guard consumes authenticated engine SSE events and classifies
   them with `WallParser`/`GuardEventParser` (body-first provider errors, typed
   provider limits, real 2.4.1 failure events and legacy shapes). `GuardPolicy`
   decides hop/wait/pause; the deduped wall ledger and policy state are
   persisted encrypted. Only a text-only latest user prompt from a free-limit
   wall is held. It is replayed only after the lane is idle and a fresh WARP
   proof matching the current tunnel IPv6 shows an address different from the
   held address, the proof is newer than the hold, and the session is absent
   from `/api/session/active`. A `HOP` action runs automatically only when
   the engine is ready, lane healthy/idle/unpaused in WARP mode, the tunnel is
   up and no engine session is active. It disconnects, invalidates the old
   proof, registers a fresh WARP identity, installs/connects the new config
   and requests verification; the hop is marked successful only when a fresh
   proof for the new address arrives within 45 s. Failure or timeout counts
   against `failedHops` (backoff after 5). A reused IPv6 or failed route probe
   never counts as a successful hop. While the engine is ready, the WARP lane
   is idle and the tunnel is up with no active session, the guard may park one
   validated WARP spare; it never touches the tunnel. Used addresses and
   their `/64` stay in an encrypted 24 h burn book (max 200) and reused
   addresses are deleted instead of selected. A global `/48` poison is
   deliberately not used because WARP shares that prefix across clients.
   Handshake health and tx/rx counters are exposed in the route card. A
   stale/missing handshake triggers at most a bounded same-identity reconnect
   while engine, lane and active sessions are idle, with proof invalidation
   and re-verification; it never registers a new identity, never counts as a
   hop and never interrupts a live turn. Hot swap without a tunnel teardown
   remains planned (the public GoBackend API tears the tunnel down on a config
   change).

## 5. Security and correctness choices for ZH Code

- Release builds are **not** debuggable; cleartext traffic is permitted only
  for `127.0.0.1` and `localhost` (with backup/device-transfer excluded).
- Engine archive is checked against a **pinned SHA-256** before extraction.
- Engine readiness requires authenticated `/api/info` with the exact version.
- Lane binds loopback only; headers are size/time bounded; concurrency is
  capped at 64; pipelined CONNECT bytes are preserved; half-closed streams
  keep draining the other direction.
- Tunnel config import overrides app selectors to `com.termux` only, uses MTU
  1280, and is stored encrypted via Android Keystore.
- `zh_lane` never logs request contents; status exposes counters only.
- Simpler supervision: bounded lane and engine host watchdogs recover a
  confirmed outage by re-running the idempotent launchers, never by scanning
  for or killing processes; auth/version conflicts fail closed and stay
  visible.
- Guard stops rotating on account-wide / non-address walls; the UI states
  plainly when an address hop cannot help.
- Guard ingestion is loopback-only and bounded; malformed event/prompt/active
  session documents fail closed, attachments/agents/skills are never replayed,
  and resume re-checks health, tunnel state, current IPv6 identity and a fresh
  idle proof immediately before the POST.
