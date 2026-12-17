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
  source matches the imported tunnel's IPv6 address, `warp=on|plus`, and a
  public IPv6 egress. A bare handshake, open port, or `warp=on` alone is not
  treated as proof. Proofs expire after 120 seconds and are invalidated on
  route changes.
- **Android app**: setup/guard/workbench UI, per-install 64-hex device token,
  encrypted WireGuard config import (Termux-only, MTU 1280), hardened
  authenticated engine WebView via `/api/pair`, engine session export/import
  UI (≤ 32 MB), loopback-only cleartext policy, backup/transfer exclusions,
  debug off in release, and a foreground watchdog.
- **CI**: `.github/workflows/verify.yml` runs lane, host and guard tests, plus
  Android unit tests, release lint, and debug/release APK builds.

## Evidence

- `make -C lane test`: 11/11 passing, including the previously failing
  `test_duplex_and_half_close`.
- `python3 -m unittest discover -s host/tests -p 'test_*.py'`: 13/13 passing.
- `python3 guard/tests/test_guard.py`: 15/15 passing.
- `python3 host/tests/smoke_engine.py --engine <opencode v2.4.1>` passed:
  pinned engine version, wrong-password rejection, browser pairing page,
  session creation/list/export/import against the real engine, with no model
  calls or provider credentials.
- GitHub Actions run `50141730979` (`cb00473`): both `host` and `android`
  jobs passed — lane/host/guard tests, Android JVM unit tests, release lint,
  and debug/release APK builds.

## Remaining before a complete ZappCode replacement

- Automatic WARP registration, identity pool, `/64` rotation, and handshake
  keeper (currently config import only).
- Kotlin guard loop consuming real engine limit events and resuming held turns
  after a proven route change.
- Signed release APK and update feed; physical-device end-to-end test with
  Termux and WireGuard-Go (this environment has no Android device/SDK).
