# ZH Code

**Phone-only AI coding workbench** — an Android app plus a Termux host that
runs a coding engine on the phone behind a guarded egress lane.

ZH Code is a clean-room project named by its owner after studying how the
ZappCode app worked. It keeps the architecture that matters and makes the
fragile parts explicit, bounded and testable.

```
Termux: opencode serve :4096  ──HTTPS_PROXY──▶  zh_lane :41988  ──▶  tun0 (WireGuard/64)  ──▶  provider
        ▲                                                                   ▲
        │ RUN_COMMAND + per-install token                                   │ guard policy
        └──────────────────────── Android app (Compose UI, guard) ──────────┘
```

## What is in the repo

| Path | What it is | State |
|---|---|---|
| [`docs/01-zappcode-teardown.md`](docs/01-zappcode-teardown.md) | How the reference product works, from its APK and releases | verified notes |
| [`docs/02-architecture.md`](docs/02-architecture.md) | ZH Code component map, ports, control files, flow | design |
| [`docs/03-guard-policy.md`](docs/03-guard-policy.md) | Wall types, rotation limits, wait ladder | spec |
| [`docs/04-roadmap.md`](docs/04-roadmap.md) | Build order from 0 to 100 | living |
| [`lane/`](lane/) | `zh_lane.cpp` — C++17 HTTP CONNECT lane with `/__zh/status`, strict mode, control files | **builds and passes tests** |
| [`guard/`](guard/) | `zh_guard.py` — executable guard policy + unit tests | **15 tests pass** |
| [`host/`](host/) | `serve.sh`, `up.sh`, `install.sh` — Termux bootstrap | POSIX-sh checked |
| [`app/`](app/) | Android project skeleton (Kotlin, Compose, guard service, Termux relay, lane client) | scaffold, needs Android SDK |

## Quickstart (Termux)

```sh
# 1. Build the lane
make -C lane            # produces lane/zh_lane (C++17, no deps)

# 2. Run the lane tests
make -C lane test       # status route + real CONNECT tunnel + failure path

# 3. Run the guard policy tests
python3 guard/tests/test_guard.py

# 4. Install host pieces into ~/.zh
sh host/install.sh

# 5. Start the host (the app normally does this with the device token)
OPENCODE_SERVER_PASSWORD="$(head -c 32 /dev/urandom | base64 | tr -dc A-Za-z0-9 | cut -c1-64)" \
  sh ~/.zh/serve.sh
```

`serve.sh` downloads the pinned `opencode-linux-arm64` engine (v2.4.1),
validates the archive, runs it through `glibc-runner` (`grun`, never `proot`)
on `127.0.0.1:4096`, and wires provider traffic to the lane on `127.0.0.1:41988`.

The Android module (`app/`) is a Gradle/Compose scaffold. Build it with
Android Studio or the Android SDK (JDK 17, compileSdk 36); it was authored but
not compiled in the Termux-only environment this repo was created in.

## The guard in one paragraph

The provider's free tier is metered by egress IPv6 `/64`, so a fresh WARP
registration buys a fresh allowance. ZH Code classifies each provider limit:
only a free-tier limit is address-scoped. On a free-limit wall it allows at
most **two** `/64` hops per window with a 75 s cooldown, then pauses on an
escalating ladder. A stated retry ≥ 10 min is treated as account-wide; after
two tries the guard stops rotating and waits for the reset (00:00 UTC if not
stated). Subscription, per-model budget, workspace and rate limits never
rotate. Every decision is returned with a reason the UI can display.

## Principles

- **Measured, not guessed** — status comes from real probes (lane `/__zh/status`,
  engine HTTP code, tunnel counters), never from "process exists".
- **Bounded rotation** — two hops, cooldowns, backoff; no background hopping.
- **Fail visibly** — strict mode fails closed for pinned hosts; non-strict
  falls back openly.
- **No secrets in assets** — the engine password is a per-install token handed
  over in the environment; the lane is plain, auditable C++.
- **No proot** — the glibc engine runs through `glibc-runner` with real
  syscalls.

## Status

- Working and tested here: `lane/zh_lane.cpp`, `guard/zh_guard.py`.
- Reviewed for syntax only: `host/*.sh`.
- Scaffold: `app/` (Kotlin/Compose), tunnel and rotation engine are next per
  the [roadmap](docs/04-roadmap.md).

## License

MIT — see [LICENSE](LICENSE).

ZH Code is an independent project. It is not affiliated with ZappCode or
OpenCode; provider terms and local law apply to how you use it.
