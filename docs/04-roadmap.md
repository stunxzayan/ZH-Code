# ZH Code roadmap (0 → 100)

Status legend: `[x]` implemented and tested (locally or CI) · `[~]` partial /
source only · `[ ]` planned.

## 0. Foundations (done)
- [x] Teardown notes of the reference product (`docs/01-zappcode-teardown.md`)
- [x] Architecture + port/control-file contract (`docs/02-architecture.md`)
- [x] Guard policy specification and tests (`docs/03-guard-policy.md`, `guard/`)
- [x] Clean-room repo, license, structure

## 1. Host lane and bootstrap (done)
- [x] `lane/zh_lane.cpp`: HTTP CONNECT proxy, `/__zh/status`, strict flag,
  egress mode file, loopback bind
- [x] Build with clang++ (bionic-safe, C++17, pthread)
- [x] Lane tests: status identity, real CONNECT tunnel, pipelined payload,
  duplex/half-close, pause, strict mode, bounded headers/admission
- [x] `host/up.sh` idempotent launcher with `flock` and HTTP identity check
- [x] `host/serve.sh` isolated engine bootstrap (`:4097`, lane `:41989`),
  pinned v2.4.1 SHA-256, authenticated `/api/info` version check, no pkill
- [x] `host/install.sh`, `host/control.sh`, `host/verify.sh`,
  `host/route_proof.py`
- [x] Host unit tests (21) including bootstrap conflicts, checksum failure,
  lock, progress isolation, route proof, release manifest and tag versions

## 2. Android app (compiled and tested in CI)
- [x] Gradle 8.11.1 wrapper/Compose project, manifest with Termux relay
- [x] `MainActivity` setup/guard/chat tabs, lane + engine status, relay, guard
- [x] `TermuxRelay` via `RUN_COMMAND`; `PayloadServer` nonce handoff
- [x] `LaneClient` loopback probes
- [x] `GuardService` foreground watchdog
- [x] Network security config: cleartext only for `127.0.0.1`/`localhost`;
  backups/device transfer excluded
- [x] Bundled Termux install/check flow + setup card
- [x] `EngineClient` authenticated version probe, pairing URL, session list,
  export/import (`SessionTransfer`, ≤ 32 MB)
- [x] Hardened `EngineWebView` for the engine's chat/workbench UI
- [x] Per-install 64-hex device token (`DeviceIdentity`)
- [x] JVM unit tests (`SessionTransferTest`) and CI lint/build

## 3. Tunnel (WireGuard-Go)
- [x] WireGuard-Go dependency, `GoBackend`, VPN permission flow
- [x] `includeApplication("com.termux")` only, MTU 1280
- [x] Encrypted config import (`SecureConfig` via Android Keystore)
- [x] Route proof: lane binds `tun*` IPv6 source; trace proof matches it and
  expires after 120 s
- [x] Config builder from automatic WARP registration (v6 + optional v4 /32,
  peer key, endpoint edge, allowed IPs) — `WarpConfig`
- [x] Strict validation of registration response, keys, addresses and
  endpoints (no config injection); unit tests
- [x] Automatic WARP registration and replacement of the active tunnel config
  with encrypted identity/token storage, authenticated retirement queue and
  bounded cleanup retries
- [x] Guard-driven automatic hop: policy `HOP` waits for engine ready, idle
  WARP lane, no active session and tunnel up; disconnect → invalidate proof →
  fresh identity → import/connect → verify; counts success only on a fresh
  proof for the new IPv6 within 45 s and reports failures/timeouts to policy
- [ ] Hot swap: rebuild config without tearing down the TUN; rekey budget
  (public `GoBackend.setState(UP, newConfig)` tears down the old tunnel first;
  requires a backend-level safe path)
- [~] Keeper loop: tx/rx counters, handshake freshness diagnostics and bounded
  same-identity stale/missing-handshake reconnect with proof invalidation and
  verify request are wired; handshake events never trigger WARP registration
  or count a hop, and hot swap remains separate

## 4. WARP registration + pool
- [x] X25519 keygen via WireGuard-Go `KeyPair` (in-memory)
- [x] `POST https://api.cloudflareclient.com/v0a2302/reg` client with pinned
  production endpoint, loopback-only test exception, bounded responses
- [x] Registration delete when retiring identities (bearer auth, 204/404
  treated as gone, encrypted pending-delete queue, bounded cleanup retries)
- [x] Encrypted identity/token storage (`WarpStore` + `SecureConfig`)
- [x] Live JVM probe: registration succeeded and the identity was deleted
  with bearer auth (production endpoint)
- [x] Pool persistence: parked spares (max 2, keeper parks one while healthy
  idle), exact IPv6 + `/64` burn book (24 h, max 200) and reuse rejection
- [ ] Proven-slot/spend statistics and edge list (AAAA pool) + pins/reroll
  control file; `/48` poisoning is deliberately avoided because WARP shares
  that prefix across clients

## 5. Guard engine
- [x] Wall parser/classifier in Kotlin (`guard/Wall.kt`) including nested
  JSON objects/lists, body-first provider errors, typed provider limits and
  account-wide retry detection
- [x] Foreground watchdog observes engine/lane health and consumes the
  authenticated engine SSE event stream
- [x] Port all `zh_guard.py` policy constants/state/time helpers to Kotlin
  (`GuardPolicy.kt`) with JVM tests aligned to the Python spec
- [x] Wall ledger: parse engine SSE/JSON errors + status codes, dedupe by
  session/kind, persist encrypted policy state and queue
- [x] Guard loop: 3 s status ticks with cooldown, live-turn lease, resume POST
  isolation, idle/active-session wait, automatic hop worker and proof timeout
- [x] Bounded lane watchdog: confirms a lane outage while engine is ready and
  no route mutation is in flight, invalidates proof, asks Termux to run
  idempotent `up.sh`, backs off 30 s → 120 s and re-verifies the tunnel route
  once the lane answers (never scans or kills processes)
- [x] Bounded engine host watchdog: confirms an unreachable engine for 15 s,
  asks Termux to run idempotent `serve.sh` with the device token, backs off up
  to 300 s, and never auto-restarts on token rejection or an unexpected
  server on the port (no process scans or kills)
- [x] Free-limit deadline: stated retry clamp 15 s–3 h, else 00:00 UTC
- [x] Account-wide detection (retry ≥ 10 min) and ladder pauses
- [x] Hold/retry queue: resume one text-only prompt after a proven hop to a
  newer, different address while idle and inactive; bounded retries

## 6. Lane policy parity
- [x] AAAA-only dialing for pinned provider hosts in WARP mode (connects
  AF_INET6 bound to the `tun*` IPv6 source and fails closed when no tunnel
  address exists)
- [x] Strict fail-closed flag for pinned hosts when mode is not WARP
- [~] Mode switching: `warp` / `direct` (Tor/custom SOCKS5 planned)
- [x] Control files written by the app via Termux, read by the lane
- [x] Totals: per-host connection counters in status (no payload logging)

## 7. UI polish
- [x] Full guard card: solid/parked/runway, wall type, reason, next action
  (`GuardCardBuilder`, pure JVM-tested projection shown in the Guard tab)
- [x] Repair (one tap): under the shared route lock, disconnect → fresh WARP
  keys → reconnect → request verification; waits for proof without spending
  policy hop budget
- [~] Diagnostics: engine/lane status, host stage and download progress,
  tunnel proof status
- [~] Chat/workbench via engine WebView; session export/import
- [~] Settings: strict mode, pause/new-request controls, tunnel import
- [ ] Shell/terminal tab and projects screen

## 8. Update & release
- [~] Signed release APK + changelog JSON feed on GitHub Releases (tag
  workflow builds a signed non-debuggable APK, verifies it with `apksigner`,
  generates `latest.json`, and publishes both; requires repository signing
  secrets and a `v*` tag; strict manifest/download verifier done)
- [x] SHA-256 verification and Android installer flow (bounded downloader
  refuses size/hash mismatch and untrusted redirects; the cached APK is
  re-verified for exact size and SHA-256 immediately before handoff; Setup
  card checks, downloads to app-private cache, requests unknown-source
  permission if needed and grants one read URI to the package installer;
  signature continuity is enforced by Android)
- [x] Engine tarball pinned SHA-256 check in `serve.sh`
- [x] CI: lane tests, all host tests, guard tests, Android unit tests, lint,
  debug/release APK builds

## 9. Hardening
- [x] `debuggable=false`, cleartext restricted to loopback
- [x] No secrets in assets; runtime per-install 64-hex device token
- [x] Lane request parser bounded by size/time, admission cap 64, half-close
  relay tests
- [x] Deterministic lane request-parser fuzz (`make -C lane fuzz`, 2000
  malformed/fragmented requests; 120 in the normal suite) and runs in CI
- [ ] Battery/Doze tests for the foreground service on a physical device
- [x] Threat model / isolation notes (`docs/02-architecture.md` §5)
