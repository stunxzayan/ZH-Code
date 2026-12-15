# ZH Code roadmap (0 → 100)

Status legend: `[x]` in repo and tested here · `[~]` scaffold or source only ·
`[ ]` planned.

## 0. Foundations (done)
- [x] Teardown notes of the reference product (`docs/01-zappcode-teardown.md`)
- [x] Architecture + port/control-file contract (`docs/02-architecture.md`)
- [x] Guard policy specification and tests (`docs/03-guard-policy.md`, `guard/`)
- [x] Clean-room repo, license, structure

## 1. Host lane (done)
- [x] `lane/zh_lane.cpp`: HTTP CONNECT proxy, `/__zh/status`, strict flag,
  egress mode file, loopback bind
- [x] Build with clang++ (bionic-safe, C++17, pthread)
- [x] Smoke test: status route, real CONNECT tunnel, failure path
- [x] `host/up.sh` idempotent launcher with atomic lock
- [x] `host/serve.sh` engine bootstrap (password, lock, lane, grun, prewarm)
- [x] `host/install.sh`

## 2. Android shell (skeleton in repo)
- [~] Gradle/Compose project, manifest with Termux relay permission
- [~] `MainActivity` dashboard: lane + engine status, relay, guard toggle
- [~] `TermuxRelay` via `RUN_COMMAND`
- [~] `LaneClient` loopback probes
- [~] `GuardService` foreground watchdog
- [ ] Network security config: cleartext only for 127.0.0.1
- [ ] Bundled Termux install/check flow + onboarding wizard

## 3. Tunnel (WireGuard-Go)
- [ ] Add WireGuard-Go dependency and `VpnService`
- [ ] `includeApplication("com.termux")` only, MTU 1280,
  DNS `2606:4700:4700::1111` / `1.1.1.1`
- [ ] Config builder from registration (v6 + optional v4 /32, peer key,
  endpoint edge, allowed IPs `::/0`, `0.0.0.0/0`)
- [ ] Hot swap: rebuild config without tearing down the TUN; rekey budget
- [ ] Keeper loop: handshake/tx-rx counters, proof before rotation counts

## 4. WARP registration + pool
- [ ] X25519 keygen (Android Keystore or in-memory libsodium/BouncyCastle)
- [ ] `POST https://api.cloudflareclient.com/v0a2302/reg` client
- [ ] Registration delete when retiring identities
- [ ] Pool persistence: proven slots (5), parked spares (10), spend entries,
  `/64` burn list and `/48` family poisoning with expiry
- [ ] Edge list (AAAA pool) + edge pins/reroll control file

## 5. Guard engine
- [ ] Port `zh_guard.py` policy to Kotlin and add instrumented/unit tests
- [ ] Wall ledger: parse engine SSE/JSON errors + status codes, persist queue
- [ ] 10 s guard loop: cooldown, live-turn lease, idle wait, rotate
- [ ] Free-limit deadline: stated retry clamp 15 s–3 h, else 00:00 UTC
- [ ] Account-wide detection (retry ≥ 10 min) and ladder pauses
- [ ] Hold/retry queue: resume the prompt after a proven hop

## 6. Lane policy parity
- [ ] AAAA-only dialing for pinned provider hosts
- [ ] Strict fail-closed flag for pinned hosts
- [ ] Mode switching: `warp` / `direct` / `tor` / `custom` (SOCKS5)
- [ ] Control files written by the app, read by the lane
- [ ] Totals: per-host connection counters in status (no payload logging)

## 7. UI polish
- [ ] Guard card: solid/parked/runway, wall type, reason, next action
- [ ] Repair (one tap): disconnect → new keys → reconnect → refresh → verify
- [ ] Doctor panel: last probe, tunnel verdict, lane status
- [ ] Shell/terminal tab, Projects, chat via engine web UI
- [ ] Settings: protections (WARP keeper, Zen Guard, strict, auto-repair)

## 8. Update & release
- [ ] Signed release APK + changelog JSON feed on GitHub Releases
- [ ] SHA-256 verification and Android installer flow
- [ ] Engine tarball pinned SHA-256 check in `serve.sh`
- [ ] CI: build lane + run `make -C lane test`, `python3 guard/tests/test_guard.py`

## 9. Hardening
- [ ] `debuggable=false`, cleartext restricted to loopback
- [ ] No secrets in assets; runtime-generated per-install device token
- [ ] Fuzz the lane request parser; cap header size and concurrent connections
- [ ] Battery/Doze tests for the foreground service
- [ ] Threat model: no hidden telemetry, no third-party analytics
