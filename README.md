# ZH Code

**Phone-only AI coding workbench** — an Android app plus a Termux host that
runs a coding engine on the phone behind a guarded egress lane.

ZH Code is a clean-room project named by its owner after studying how the
ZappCode app worked. It keeps the architecture that matters and makes the
fragile parts explicit, bounded and testable.

```
Termux: opencode serve :4097  ──HTTPS_PROXY──▶  zh_lane :41989  ──▶  tun0 (WireGuard/64)  ──▶  provider
        ▲                                                                   ▲
        │ RUN_COMMAND + per-install token                                   │ guard policy
        └──────────────────────── Android app (Compose UI, tunnel, guard) ──┘
```

## What is in the repo

| Path | What it is | State |
|---|---|---|
| [`docs/01-zappcode-teardown.md`](docs/01-zappcode-teardown.md) | How the reference product works, from its APK and releases | verified notes |
| [`docs/02-architecture.md`](docs/02-architecture.md) | ZH Code component map, ports, control files, flow | design |
| [`docs/03-guard-policy.md`](docs/03-guard-policy.md) | Wall types, rotation limits, wait ladder | spec |
| [`docs/04-roadmap.md`](docs/04-roadmap.md) | Build order from 0 to 100 | living |
| [`docs/05-upgrade-progress.md`](docs/05-upgrade-progress.md) | Upgrade checkpoint against ZappCode with verified evidence | living |
| [`lane/`](lane/) | `zh_lane.cpp` — C++17 HTTP CONNECT lane with `/__zh/status`, strict mode, control files, half-close relay | **15 tests pass** + fuzz |
| [`guard/`](guard/) | `zh_guard.py` — executable guard policy + unit tests | **18 tests pass** |
| [`host/`](host/) | `serve.sh`, `up.sh`, `install.sh`, `control.sh`, `verify.sh` — Termux bootstrap and route proof | **21 host/release tests pass** |
| [`app/`](app/) | Android app (Kotlin, Compose, WireGuard tunnel, WARP registration with spare pool and burn book, guard policy/event loop and solid/parked/runway guard card, automatic hop orchestration, one-tap fail-closed repair, bounded engine/lane restart and handshake keeper recovery, authenticated WebView, session backup, verified update download/install handoff) | **154 JVM tests pass locally; compiled, unit-tested and linted in CI** |
| [`release/`](release/) | Tag-to-version mapping and strict `latest.json` manifest generator for signed GitHub Releases | **7 tests pass** |

## Quickstart (Termux)

```sh
# 1. Build the lane
make -C lane            # produces lane/zh_lane (C++17, no deps)

# 2. Run the lane tests (and optional 2000-request parser fuzz)
make -C lane test      # status route + real CONNECT tunnel + failure path
make -C lane fuzz      # deterministic malformed-request fuzz against live lane

# 3. Run guard and host tests (including route-proof and bootstrap tests)
python3 guard/tests/test_guard.py
python3 -m unittest discover -s host/tests -p 'test_*.py' -v

# 4. Install host pieces into ~/.zh
sh host/install.sh

# 5. Start the host (the app normally does this with the per-install device token)
OPENCODE_SERVER_PASSWORD="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')" \
  sh ~/.zh/serve.sh
```

`serve.sh` uses the isolated ports `127.0.0.1:4097` (engine) and
`127.0.0.1:41989` (lane). It downloads the pinned `opencode-linux-arm64`
v2.4.1 archive, verifies its SHA-256 before extracting only the `opencode`
member, runs it through `glibc-runner` (`grun`, never `proot`), and reports
ready only after an authenticated `/api/info` call returns version `2.4.1`.
The lane binds egress sockets to the `tun*` IPv6 source when WARP mode is
selected; `verify.sh` checks the actual bound socket, not just a proxy port.

The Android module (`app/`) builds with the committed Gradle 8.11.1 wrapper
(JDK 17, compileSdk 36). GitHub Actions compiles debug/release APKs, runs the
JVM unit tests, and runs release lint. An opt-in real-engine contract check is
available with `python3 host/tests/smoke_engine.py --engine <path>`.

## The guard in one paragraph

The provider's free tier is metered by egress IPv6 `/64`, so a fresh WARP
registration buys a fresh allowance. ZH Code classifies each provider limit:
only a free-tier limit is address-scoped. On a free-limit wall it allows at
most **two** `/64` hops per window with a 75 s cooldown, then pauses on an
escalating ladder. A stated retry ≥ 10 min is treated as account-wide; after
two tries the guard stops rotating and waits for the reset (00:00 UTC if not
stated). Subscription, per-model budget, workspace and rate limits never
rotate. Every decision is returned with a reason the UI can display.

The foreground guard consumes authenticated engine SSE events, dedupes the
retry/step/execution variants of one wall by session and kind, and encrypts
its ledger, policy state and held-prompt queue. Only a text-only free-limit
prompt is held. It is replayed only while the engine is ready, the lane is
idle with a fresh WARP proof matching the tunnel's IPv6 address, and that proof
is both newer than the wall and for a different address; attachments, agents
and skills are never silently replayed. Resume POSTs and hops are mutually
exclusive: a pending hop takes priority, and a successful resume holds a 30 s
live-turn lease. A policy `HOP` runs only while the
lane is healthy and idle with no active engine session: the guard disconnects
the tunnel, invalidates the old proof, prefers a validated parked WARP spare
or registers a fresh identity, installs and reconnects its config, requests
verification, and counts the hop only after a fresh proof for the new address
arrives. Every active address enters a bounded encrypted burn book (exact
IPv6 and `/64`, 24 h) so a reused address is rejected. A one-tap repair runs
the same fail-closed rotation under the shared route lock while idle, then
waits for a fresh proof; it never spends the policy hop budget.

## Principles

- **Measured, not guessed** — status comes from real probes (lane `/__zh/status`,
  engine HTTP code, tunnel counters), never from "process exists".
- **Bounded rotation** — two hops, cooldowns, backoff; a hop needs an idle
  lane and a fresh proof for the new address, never background hopping.
- **Fail visibly** — strict mode fails closed for pinned hosts; non-strict
  falls back openly.
- **No secrets in assets** — the engine password is a per-install token handed
  over in the environment; the lane is plain, auditable C++.
- **No proot** — the glibc engine runs through `glibc-runner` with real
  syscalls.

## Status

- Verified locally: lane 15 tests (including deterministic parser fuzzing),
  host 21 tests, guard 18 tests, 154 Kotlin
  JVM tests (WARP client/config/manager/spare pool/burn book/store codec,
  tunnel handshake health and keeper policy, lane and engine outage keeper
  policies, SSE
  and event parsing, guard policy, guard card projection, ledger/runtime/state store, resume queue,
  proof gate, IPv6 canonicalization, prompt filtering, lane proof fields and
  per-host totals, rotation orchestration, update manifest/download and
  pre-install re-verification), a live WARP
  registration + authenticated deletion probe, and an opt-in smoke run against
  the pinned engine 2.4.1 (auth rejection, browser pairing, session
  export/import).
- Verified in GitHub Actions: host/lane/guard tests, Android unit tests,
  release lint, debug and release APK builds.
- Implemented in the app: isolated setup, per-install device token, hardened
  authenticated WebView, encrypted WireGuard config import with Termux-only
  application selector, automatic Cloudflare WARP registration with encrypted
  identity/token storage, a bounded encrypted spare pool and 24 h
  used-address burn book, and authenticated retirement of replaced
  identities, Kotlin guard policy/classifier mirroring the executable spec,
  authenticated engine SSE ingestion with an encrypted deduped
  ledger/policy/held-prompt queue, proof-gated text-only prompt resume,
  authenticated lane status with
  canonical IPv6 proof fields, session backup UI, socket-bound tunnel proof,
  a solid/parked/runway guard card with next actions, one-tap route repair,
  bounded engine host and lane watchdogs that recover after a confirmed
  outage (with fail-closed conflict handling and automatic route
  re-verification), and a strict update
  check/download flow that opens the Android installer only after size and
  SHA-256 verification from the pinned release feed.
- The guard now also acts on `HOP` decisions automatically: only when the
  engine is ready, lane healthy/idle, no active session exists and the WARP
  tunnel is up, it disconnects, invalidates the old proof, consumes a parked
  spare or registers a fresh WARP identity, installs/connects the new config,
  requests verification and waits for a fresh proof for the new address. Failed or timed-out hops are
  counted against the bounded policy; a reused address never counts as a hop.
- The guard keeps one validated WARP spare parked while the engine is ready,
  the WARP lane is idle and the tunnel is up with no active session. A hop
  consumes that spare first and refills later; reserving never touches the
  tunnel or interrupts a turn. Reused IPv6 addresses or `/64` prefixes from
  the last 24 h are rejected and retired.
- The route card reports WireGuard handshake age and freshness (`fresh`,
  `stale`, `no handshake since connect`) alongside tx/rx counters; handshake
  freshness is never treated as egress proof on its own.
- A bounded keeper policy reconnects the same WARP identity when the handshake
  goes stale/missing while the engine is ready, the WARP lane is idle with no
  active session and no transition is in flight. It backs off 60 s → 120 s →
  600 s max, invalidates the old proof and requests verification after
  reconnect, and never registers a new identity or counts a hop.
- Still planned: hot swap without tearing down the TUN,
  signing-secret-backed release publication, and physical-device end-to-end
  verification (including exercising the update installer). The release
  workflow and signed-feed verifier are in place; the workflow needs
  repository signing secrets and a `v*` tag. See the
  [roadmap](docs/04-roadmap.md).

## License

MIT — see [LICENSE](LICENSE).

ZH Code is an independent project. It is not affiliated with ZappCode or
OpenCode; provider terms and local law apply to how you use it.
