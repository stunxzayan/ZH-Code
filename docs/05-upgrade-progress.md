# ZH Code upgrade checkpoint

Work branch: `feat/rea-workbench`. This checkpoint turns the earlier scaffold
into a tested Android + Termux app while keeping `main` untouched.

## Reference study

Reviewed both supplied recordings (209 s and 80 s), the ZappCode downloads
repository (`github.com/urzappy/ZappCode`, which contains no application
source and whose README drifts from the shipped version), and APK `1.0.521`.

REA and local Android tools recorded the APK's identity and packaging:

- SHA-256 `ae3ba732e224b226a9427544ed6f0c097a01bd7a2c625127df617cff1bcdeb89`
- package `com.zapp.net`, target API 36, 428 ZIP entries, v2-only signing
- `debuggable=true` and cleartext permitted — both avoided here

What ZH Code keeps: the Android/Termux split, a local coding engine behind a
Termux egress lane, and a phone-only workflow. What it changes: isolated ports
and data, per-install authentication, verified engine acquisition, explicit
control files, bounded lane parsing/concurrency, and no blind process killing.

## Implemented in this checkpoint

- **Host isolation and acquire**: `serve.sh` on port `4097`, lane `41989`,
  pinned OpenCode `v2.4.1` with archive SHA-256
  `cb28cf94541aeb62a4b2ea5997a99b5dd6bae595a772f36fbe279299f2032a4f`,
  authenticated `/api/info` version check, `serve.lock` via `flock`, no scans
  or kills of unrelated processes. `control.sh` provides bounded pause/resume,
  strict mode, route mode, and proof invalidation.
- **Lane hardening** (`lane/zh_lane.cpp`): bounded headers and timeouts,
  admission cap 64, pipelined CONNECT payload preservation, duplex relay with
  proper half-close propagation, strict-mode fail-closed behavior for pinned
  hosts, and tunnel-source (`tun*` IPv6) socket binding in WARP mode.
- **Tunnel proof**: the lane records the actual bound IPv6 source for a
  Cloudflare trace probe; `host/route_proof.py` requires a fresh proof whose
  source matches the imported tunnel's IPv6 address by value (not string
  spelling), `warp=on|plus`, and a public IPv6 egress. A bare handshake, open
  port, or `warp=on` alone is not treated as proof. Proofs expire after 120
  seconds and are invalidated on route changes.
- **Android app**: setup/guard/workbench UI, per-install 64-hex device token,
  encrypted WireGuard config import (Termux-only, MTU 1280), hardened
  authenticated engine WebView via `/api/pair`, engine session export/import
  UI (≤ 32 MB), loopback-only cleartext policy, backup/transfer exclusions,
  debug off in release, and a foreground watchdog.
- **Automatic WARP registration**: `WarpClient` calls the pinned
  `POST /reg` endpoint with bounded responses and validates id, token,
  payload/key shapes, IPv6/IPv4 literals and endpoints. `WarpConfig` builds a
  wg-quick config with IPv6 `/128`, optional IPv4 `/32`+DNS, WARP DNS, MTU
  1280 and allowed IPs. `WarpStore` keeps the current identity and a bounded
  pending-delete queue encrypted via Android Keystore (`SecureConfig` now
  supports separate file/alias). `WarpManager` persists before use, deletes a
  new identity if validation/save fails, and retries deletion of replaced
  identities with bearer auth (`204`/`404` = gone). A bounded encrypted spare pool (max 2) and
  24 h exact-IPv6/`/64` burn book reject reused addresses, and a keeper parks
  one validated spare only while the engine is ready, the WARP lane is idle
  and the tunnel is up with no active session. The guard tab can register
  automatically when idle/disconnected and shows saved, spare and burn status.
  `TunnelController.snapshot()` now reads the peer's last WireGuard handshake
  timestamp and connect time; `TunnelKeeper` classifies the route card state
  as fresh (≤ 135 s), stale, no handshake since connect (≥ 180 s) or
  handshaking without ever treating it as egress proof. `TunnelKeeperPolicy`
  bounded reconnect backs off 60 s → 120 s → 600 s max and retries a failed
  connect only while its own recovery is pending.
- **Tunnel keeper recovery**: `GuardService` runs a 15 s keeper worker that
  reads `tunnel.snapshot()` and only when the engine is ready, the WARP lane
  is idle/unpaused with no active engine session and no rotation, resume,
  spare reservation or live-turn lease owns the route, invalidates the old
  proof, reconnects the same identity and requests verification. It never
  registers a WARP identity or counts a hop; its decision appears in the
  guard status/UI. All route claims (`tryRotateOnce`, `maybeResume`,
  `maybeReserveSpare`, keeper) now check rotation, resume, spare and keeper
  flags under one lock before touching the tunnel.
- **Kotlin guard policy**: `GuardPolicy.kt` ports the Python constants,
  state, cooldown/backoff, account-wide/free ladder, per-model budget, free
  window deadline (`window_reset_at_ms`/`poll`) and UTC-midnight helpers;
  `Wall.kt` adds body-first provider adapter body classification
  (`FreeUsageLimitError`/`BudgetLimitError` coverage-models per-model/
  `GoUsageLimitError`), typed `provider.*` errors including narrowed
  `provider.quota`, `chatgpt` rule, bounded nested JSON/list classification
  and retry-after extraction. Python `classify_response` mirrors the same
  body-first/typed order and coverage-models rule.
- **Engine event ingestion and guarded resume**: `EngineEventStream` +
  `SseParser` consume authenticated loopback `/api/event` SSE with bounded
  lines/data and cancellation-safe disconnect. `GuardEventParser` extracts
  real 2.4.1 failure events (`session.step.failed`,
  `session.execution.failed`, `session.retry.scheduled`,
  `session.compaction.failed`, `session.step.ended`) plus legacy
  `session.error`/`message.error` and nested `data.error`/`properties.error`
  shapes. `WallLedger` dedupes by session+kind within 180 s; `GuardStateStore`,
  `ResumeQueue` and `WallLedger` persist encrypted bounded state via
  `EncryptedTextStore`. `GuardRuntime` wires ledger, policy and holds;
  `GuardService` runs SSE/status/wall/resume workers (resume POST isolated from
  health checks). `RouteProofGate`/`Ipv6Text` require canonical IPv6, fresh
  (≤ 120 s) verified WARP proof matching the current tunnel expected address,
  idle/unpaused lane, proof newer than the hold and a different proven
  address. `PromptHistory` allows only plain text with empty
  `files`/`agents`/`skills`; `GuardEngineActions` validates active sessions
  and admitted inbox responses, drops `400/404/409`/non-retryable 4xx and
  retries transient failures with bounded backoff. 154 Kotlin JVM tests pass
  locally.
- **Automatic hop orchestration**: `RotationOrchestrator` executes a policy
  `HOP` only after `GuardService` verifies engine ready, WARP lane healthy and
  idle, tunnel up and no active engine session. It disconnects, invalidates
  the old proof, registers a fresh identity, installs/connects the new config
  and requests verification. `HopProof` counts success only after a fresh
  proof matching the new IPv6 was checked after rotation began (within 45 s);
  failures/timeouts update persisted `failedHops`/pause state. Reused IPv6 and
  refused route probes fail closed; pending cleanup retries every 5 minutes.
  A shared route lock keeps resume POSTs and rotations mutually exclusive, a
  pending hop takes priority over resuming a held prompt, and a successful
  resume carries a 30 s live-turn lease so a rotation cannot interrupt the
  just-resumed turn. Manual one-tap repair uses the same lock and waits for
  proof, but does not spend the policy hop budget.
- **Engine host keeper**: `EngineKeeperPolicy` observes authenticated
  `/api/info` every 15 s. Only a confirmed `UNAVAILABLE` engine (15 s window)
  asks Termux to run `serve.sh` with the per-install token; token rejection
  and an unexpected server on the port never trigger auto-restart. Backoff is
  30 s → 60 s → 120 s → 240 s → 300 s max, reset after 30 s of stable READY.
  The keeper never touches the tunnel/route/WARP state or scans/kills
  processes; its state appears in the Watchdog card.
- **Lane keeper**: `LaneKeeperPolicy` gates the lane watchdog loop: a
  missing/failed status probe must persist for 10 s while the engine is READY
  and no rotation/resume/spare/tunnel-keeper mutation is active, then the
  guard sends one Termux command to invalidate the proof and run idempotent
  `up.sh`. Backoff is 30 s → 60 s → 120 s max and resets after 30 s of stable
  health. After a restart answers, the guard requests `verify.sh` for the
  current WARP tunnel IPv6 when the tunnel is up. No process scan or kill is
  ever used; the lane keeper's state and recovery prompt appear on the guard
  card and Watchdog card.
- **Lane parser fuzz**: `test_request_parser_fuzz_keeps_lane_alive` drives the
  live lane with deterministic pseudo-random binary blobs, malformed request
  lines, out-of-range versions/targets and headers, checking every response is
  a bounded HTTP error/status and the lane remains healthy; a fragmented
  byte-by-byte status request exercises incremental header parsing. CI runs
  the normal suite and `make -C lane fuzz` (2000 iterations).
- **Guard card**: `GuardCardBuilder` projects measured status into one of
  three postures: `solid` (verified route, tunnel up, WARP lane healthy),
  `parked` (guard stopped, active wall pause/cooldown, or unverified route) or
  `runway` (hop queued/rotating/awaiting proof). The card carries the wall
  type label, the measured reason and an explicit next action, with countdowns
  for bounded waits; the Guard tab renders it above the route diagnostics.
  `GuardService` refreshes it on every status update (tunnel/lane/proof flags,
  decision deadline, queued hop state).
- **One-tap repair**: `GuardService.repair()` starts the foreground guard if
  needed and queues a conflated repair request. `manualRepair()` reuses
  `RotationOrchestrator` under the same route lock as automatic hops/resumes
  (disconnect, invalidate proof, fresh WARP identity or parked spare,
  install/connect, request verify) and waits for a fresh proof. It requires
  engine READY, a healthy idle WARP lane, tunnel up and no active session;
  repairs never consume or reset the free-hop budget, and failures are shown
  in the guard card.
- **Update verification primitives**: `UpdateManifest` strictly validates
  schema/package/integral version and size, version name, release notes and a
  pinned `github.com/stunxzayan/ZH-Code/releases/download/.../zh-code-*.apk`
  URL, SHA-256 and bounded size. `UpdateClient` fetches the pinned
  `releases/latest/download/latest.json`, follows only GitHub release hosts or
  a loopback test server, bounds redirects/responses and streams the APK to a
  `.part` file, refusing size overflow, size mismatch or SHA-256 mismatch and
  deleting partial output. Add `release/make_manifest.py` (validates tag,
  version, notes, APK name/size and emits atomic `latest.json`),
  `release/tag_version.py` and `.github/workflows/release.yml` (on a `v*` tag:
  requires signing secrets, builds a release APK with derived version fields,
  verifies it with `apksigner`, generates the manifest and publishes a GitHub
  Release). The Setup "About" card checks the pinned feed, shows a bounded
  update note, downloads to the app-private `cache/updates/` directory,
  requires Android's unknown-source setting when needed, and grants one
  read-only FileProvider URI to the package installer; Android enforces
  package/signature continuity. The cached APK is re-verified for exact size
  and SHA-256 immediately before the installer intent; a changed or missing
  file is deleted and the user must download again. Publishing needs repository
  signing secrets and a real tag, and the on-device install still needs a
  physical check.
- **Lane proof fields**: `zh_lane` validates the proof `checked_at` and IPv6
  `source` (via `inet_pton`) before exposing `proof_at`/`proof_source`; both
  reset when stale/invalid. Kotlin `LaneStatus` parses integral epoch seconds,
  canonicalizes the source via RFC 5952 normalization, and clears both when
  unverified. The lane also keeps bounded per-host connection/byte/error
  totals (max 32 named hosts plus an `_other` overflow bucket, no payload
  logging); `LaneStatus` validates and exposes at most 40 well-formed host
  entries, and the Android lane card shows the top three by connections.
- **CI**: `.github/workflows/verify.yml` runs lane tests and the 2000-iteration
  lane fuzz, host and guard tests, plus Android unit tests, release lint, and
  debug/release APK builds.

## Evidence

- `make -C lane test`: 15/15 passing, including `/__zh/status` proof
  freshness/IPv6 validation, per-host totals without payload logging, the
  previously failing `test_duplex_and_half_close`, deterministic
  malformed/fragmented request fuzzing and real CONNECT tests.
- `make -C lane fuzz`: 2000 malformed requests against the live lane pass
  (~28 s); the lane rejects every input with a bounded HTTP status and stays
  healthy.
- `python3 -m unittest discover -s host/tests -p 'test_*.py'`: 21/21 passing
  (including IPv6 value-equivalence route proofs and release manifest/tag
  version validation/atomic-write tests).
- `python3 guard/tests/test_guard.py`: 18/18 passing (including body-first
  provider quota/budget wrappers, nested-list retry-after and ChatGPT
  classification).
- Kotlin JVM tests compiled with kotlinc 2.0.21 and run under JUnit 4: 154/154
  passing (`GuardPolicyTest`, `GuardCardTest`, `GuardEventParserTest`, `GuardEngineActionsTest`,
  `GuardRuntimeTest`, `GuardStateStoreTest`, `ResumeQueueTest`, `WallLedgerTest`,
  `RouteProofGateTest`, `PromptHistoryTest`, `Ipv6TextTest`, `LaneStatusTest`,
  `LaneKeeperTest`, `EngineKeeperTest`, `SseParserTest`, `RotationOrchestratorTest`,
  `WarpClientTest` with a fake
  loopback HTTP server, `WarpConfigTest`, `WarpManagerTest`, `WarpPoolTest`,
  `TunnelKeeperTest` with keeper health/policy/backoff/recovery tests,
  `UpdateManifestTest`/`UpdateClientTest` with a loopback redirect/asset
  server and pre-install re-verification, plus existing engine contract/session tests). Malformed persistence documents
  and attachment fields fail closed; legacy held entries without an address
  are retained but never resumable, and encrypted persistence boundaries are
  tested through in-memory fakes.
- Live WARP probe from the same JVM client against the production endpoint:
  registration returned id/token/config/endpoint; built config parsed;
  authenticated `DELETE /reg/{id}` returned success (probe identity deleted,
  no secrets stored in the repo).
- `python3 host/tests/smoke_engine.py --engine <opencode v2.4.1>` passed:
  pinned engine version, wrong-password rejection, browser pairing page,
  session creation/list/export/import against the real engine, with no model
  calls or provider credentials.
- GitHub Actions run `50359043667` / PR run `50359065559` (`43f6a99`): both
  `host` and `android` jobs passed — lane (13 tests), host (14) and guard (18)
  tests, Android JVM unit tests (125), release lint, and debug/release APK
  builds. Earlier increments were also green: `46b35a9` (runs `50355623463` /
  `50355631937`, keeper recovery) and `aecf0e3` (runs `50353500376` /
  `50353512220`, handshake diagnostics).
- Subsequent green runs: `1b2b0ed` push `50362420255` / PR `50362428571`
  (signed release workflow and manifest generator), `e2aa333` push
  `50363559439` / PR `50363569382` (solid/parked/runway guard card), `e0407ca`
  push `50364540913` / PR `50364547152` (lane parser fuzz in CI), and
  `685cbff` push `50365153237` / PR `50365160795` (one-tap repair and verified
  update install handoff, Android JVM 142), and `80f59d0` push
  `50367250218` / PR `50367259074` (bounded lane restart watchdog, Android
  JVM 148), and `769d317` push `50368205101` / PR `50368209225` (bounded engine
  host keeper, Android JVM 153). The intervening `7c0e75c` runs were cancelled
  when superseded by `e0407ca`. The pre-install update re-verification
  increment is verified locally (154 Kotlin tests) and will appear in the
  next CI run.
- `git diff --check` clean; lane build with `-Wall -Wextra` warning-free.

## Remaining before a complete ZappCode replacement

- Handshake-driven keeper recovery now reconnects the same identity with
  bounded backoff when idle (no new registration, no hop); hot swap without
  tearing down the TUN remains blocked on a safe backend path. Automatic
  registration/build/cleanup, spare pool with burn book, guard
  decision/ingestion/resume, policy-HOP rotation, route-card handshake
  diagnostics, guard card, one-tap repair, bounded engine host and lane
  restart watchdogs and verified update install handoff now exist.
- Signed release publication (workflow/verifier ready; needs repository
  signing secrets and a `v*` tag) and physical-device end-to-end test with
  Termux, WireGuard-Go and the update installer (this environment has no
  Android device/SDK).
