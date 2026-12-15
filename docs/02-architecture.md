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
   probe (lane status, engine HTTP code, tunnel handshake).
3. **Bounded rotation**: the free-tier `/64` rotation is a scarce resource.
   Hopping is capped, paced and never used for account-wide limits.
4. **Fail visibly**: strict mode fails closed for pinned provider hosts;
   non-strict mode falls back openly and says so.
5. **No secret literals**: the engine password is a per-install token passed
   through the environment.

## 2. Component map

```
┌──────────────────────────── Android app (dev.zhcode.app) ─────────────────────────────┐
│  MainActivity (Compose)                                                               │
│    ├─ LaneClient        reads http://127.0.0.1:41988/__zh/status + engine :4096       │
│    ├─ TermuxRelay       RUN_COMMAND → Termux: sh ~/.zh/serve.sh                       │
│    ├─ GuardService      foreground watchdog (3 s tick)                                │
│    ├─ WallParser        provider limit classification (Kotlin mirror of zh_guard.py)  │
│    └─ (planned) ZappVpnService equivalent: WireGuard-Go tunnel incl. com.termux only │
└───────────────────────────────────────────────────────────────────────────────────────┘
                 │ loopback HTTP + broadcasts                 ▲ status / stage / beat
                 ▼                                            │
┌──────────────────────────── Termux host ($HOME/.zh) ─────────────────────────────────┐
│  serve.sh   bootstrap: env, password, lock, lane, engine download/verify, prewarm     │
│  up.sh      lane launcher: one zh_lane on 127.0.0.1:41988, atomic lock, no blind rm   │
│  zh_lane    C++ HTTP CONNECT proxy: /__zh/status, egress control files                │
│  opencode   engine binary (glibc arm64 via grun), serve --port 4096 --hostname 127.0.0.1│
└───────────────────────────────────────────────────────────────────────────────────────┘
                 │ CONNECT (HTTPS_PROXY=http://127.0.0.1:41988)
                 ▼
        tun0 (WireGuard-Go, only com.termux)  ──▶  Cloudflare edge  ──▶  provider
```

### 2.1 Android side (Kotlin, `app/`)

| File | Role |
|---|---|
| `MainActivity.kt` | Compose dashboard: lane + engine status, host relay, guard toggle |
| `guard/Wall.kt` | `WallKind`, `Wall`, `WallParser.classify` |
| `guard/GuardService.kt` | Foreground service; polls lane, survives in background |
| `lane/LaneClient.kt` | Loopback-only status/engine probes |
| `termux/TermuxRelay.kt` | Sends commands to Termux via `RUN_COMMAND` |

Next Android modules (see roadmap): VPN service built on WireGuard-Go,
registration client for Cloudflare WARP (`/v0a2302/reg`), pool persistence,
rotation engine, onboarding, updater.

### 2.2 Termux side (`host/`, `lane/`)

| File | Role |
|---|---|
| `host/install.sh` | Copies scripts to `~/.zh`, builds/installs `~/zh_lane` |
| `host/up.sh` | Idempotent lane launcher with atomic `mkdir` lock |
| `host/serve.sh` | Engine bootstrap, liveness, proxy wiring, prewarm |
| `lane/zh_lane.cpp` | Working C++17 lane proxy (status + CONNECT + relay) |

### 2.3 Guard reference (`guard/`)

`guard/zh_guard.py` is the executable specification of wall classification
and rotation policy, with unit tests in `guard/tests/test_guard.py`.

## 3. Ports and control files

| Port | Owner | Purpose |
|---|---|---|
| `41988` | `zh_lane` (Termux uid) | primary egress lane, `HTTPS_PROXY` target |
| `41987` | app (planned) | alternate/Tor/custom lane, also app relay endpoint |
| `4096` | opencode engine | local API + web UI, loopback only |

Control files under `$HOME/.zh/`:

- `egress_mode.json` — `{"mode":"warp"}` (informational to the lane; the app
  will own the authoritative copy).
- `strict_proxy.flag` — when present, lane reports `strict:true` and refuses
  unreachable pinned targets rather than falling back.
- `status` — `stage|epoch|total_bytes|file` published by `serve.sh`.
- `beat` — epoch of last sign of life (every 3 s).
- `serve.log`, `lane.log`.

`GET /__zh/status`:

```json
{
  "ok": true,
  "name": "zh_lane",
  "mode": "warp",
  "strict": false,
  "uptime_s": 42,
  "connections": 9,
  "bytes_up": 18342,
  "bytes_down": 481203,
  "errors": 0
}
```

## 4. Request flow

1. User starts the app → app relays `sh ~/.zh/serve.sh` into Termux with the
   per-install `OPENCODE_SERVER_PASSWORD` in the environment.
2. `serve.sh` takes `$HOME/.zh/serve.lock`, runs `up.sh` to ensure `zh_lane`
   is alive, exports `HTTPS_PROXY=http://127.0.0.1:41988` and
   `NO_PROXY=127.0.0.1,localhost,::1`.
3. If the engine is not answering on 4096, `serve.sh` downloads (pinned
   version), validates (`tar -tzf`), unpacks, installs `glibc-runner` if
   needed and starts `grun opencode serve --port 4096 --hostname 127.0.0.1`
   under `setsid`. It pre-warms `/api/agent`, `/api/session`, `/api/provider`,
   `/api/model`.
4. The app opens the engine UI; every provider request from the engine goes
   through the lane, whose socket enters `tun0` because it runs as Termux.
5. When the provider answers with a usage limit, the app classifies it
   (`WallParser`), persists the wall, and `GuardService`/guard loop decides:
   hop (bounded), wait (cooldown), or pause (account-wide).
6. A hop registers a new WARP identity, swaps the tunnel, proves egress, and
   only then lets the held prompt retry.

## 5. Security and correctness choices for ZH Code

- Release builds are **not** debuggable; no cleartext traffic except loopback
  (network security config in a later milestone).
- Engine archive is checked against a **pinned SHA-256** in addition to
  `tar -tzf`.
- Lane binds loopback only; no external interface exposure.
- All control files live in app-private storage or Termux `$HOME` with `0700`
  permissions.
- `zh_lane` never logs request contents; status exposes counters only.
- Guard stops rotating on account-wide / non-address walls; the UI states
  plainly when an address hop cannot help.
