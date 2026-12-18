# ZH Code guard policy

The guard exists because the free tier is metered per egress IPv6 `/64`. A new
address is valuable but scarce: every hop costs a WARP registration, and
Cloudflare rate-limits registrations per source. The policy therefore treats
rotation as a bounded, measured action.

Executable spec: `guard/zh_guard.py` (tests: `python3 guard/tests/test_guard.py`).
Kotlin mirror: `app/src/main/java/dev/zhcode/app/guard/Wall.kt` (parser,
classifier, JSON response/list handling) and `GuardPolicy.kt` (constants,
state machine, time helpers), with aligned JVM tests in `app/src/test`.

## 1. Wall types

| Kind | Example trigger | Address-scoped? | Response |
|---|---|---|---|
| `FREE` | `FreeUsageLimitError`, "Free usage limit reached." | yes | hop (max 2), then pause |
| `GO` | `GoUsageLimitError` | no | pause / switch model |
| `BUDGET` | "You've reached the spend limit for this model." | no | switch model (per-model flag) |
| `WORKSPACE` | "Workspace usage limit reached." | no | pause until reset |
| `RATE` | "rate limit" | no | back off, wait |
| `CHATGPT` | ChatGPT-specific limit | no | pause |
| `OTHER` | "requires more credits", generic quota text | no | pause |

A `FREE` wall with a stated `retryAfter` ≥ 10 minutes is **account-wide**:
the provider is signalling an account-level allowance, not just this address.

## 2. Decision flow for a wall at time `now`

```
if paused(now):                    WAIT  until pause_until
if FREE and account_wide:
    if free_hops_spent >= 2:       PAUSE min(account_reset, now + ladder[rungs])
    if cooldown not elapsed:       WAIT
    free_hops_spent += 1           HOP   ("trying fresh address N of 2")
if FREE (address-scoped):
    if free_hops_spent >= 2:       PAUSE now + ladder[rungs]
    if cooldown not elapsed:       WAIT
    free_hops_spent += 1           HOP   ("hopping N of 2")
else (not address-scoped):         PAUSE (no reset time; rotation does not help)
```

All decisions return a human-readable reason so the UI can display it.

## 3. Constants

| Constant | Value | Meaning |
|---|---|---|
| `COOLDOWN_MS` | 75 s | minimum spacing between hops |
| `ROTATION_RETRY_MS` | 120 s | wait after a failed hop |
| `BACKOFF_MS` | 120 s | wait after 5 failed hops |
| `FAILED_HOPS_MAX` | 5 | failure streak before backoff |
| `FREE_WALL_HOPS_MAX` | 2 | address hops per free-limit window |
| `FREE_WALL_REBUILDS_MAX` | 2 | rebuild attempts per window |
| `FREE_WALL_LADDER_MS` | 15 s, 60 s, 120 s, 180 s, 300 s | escalating pauses once hops are spent |
| `FREE_WALL_PAUSE_CAP_MS` | 5 min | cap on a single ladder pause |
| `FREE_LIMIT_MAX_WAIT_MS` | 3 h | cap on a stated free-limit retry |
| `ACCOUNT_WIDE_RETRY_MS` | 10 min | retry threshold that marks account-wide |
| `HANDSHAKE_GRACE_MS` | 15 s | floor for stated retry and ladder start |
| `REWALL_MS` | 180 s | re-wall window |

## 4. Window reset

- Without a stated retry-after, a free-limit window is assumed to reopen at
  **00:00 UTC** (`ms_until_utc_midnight`, clamped to at least 60 s).
- `GuardPolicy.on_new_free_window()` resets hop counts, rebuild counts, ladder
  rung and pause state.
- An actual successful request after a new address is proof; proof only
  increments counters when the address really changed.

## 5. Hop outcome

- `on_hop_ok(now)`: clears the failure streak, records the time.
- `on_hop_failed()`: increments the streak; at 5 consecutive failures the
  policy backs off for 120 s.
- The guard's rotation orchestrator counts a hop only once a fresh egress
  proof shows traffic on the new `/64` (within 45 s); failed/timed-out hops
  increment the failure streak, and a reused IPv6 never counts as a hop.
- A `HOP` rotates only while the engine is ready, lane idle/unpaused in WARP
  mode, tunnel up and no engine session is active; it disconnects, invalidates
  the old proof, registers a fresh identity, installs/connects the new config
  and requests verification. Failure paths reconnect or leave the tunnel
  fail-closed without claiming success.

## 6. What the guard will never do

- Rotate on `GO`, `BUDGET`, `WORKSPACE`, `RATE` or generic credit errors.
- Hop more than twice for one free-limit window.
- Report a made-up number: every displayed status is a measurement.
- Kill a live request to rotate: rotations wait for idle.
- Replay attachments, agents or skills; malformed prompt/attachment fields are
  treated as non-resumable.
- Resume on re-verification of the same address or on a proof that is not
  newer than the wall.
- Rotate while a resume POST or just-resumed turn holds the route lease, or
  resume a held prompt while a hop is pending.
- Count a manual repair against the free-hop budget, or start one while a
  session is active or the lane is busy.

## 7. Event ingestion and guarded resume

- **Engine events**: the authenticated loopback SSE stream is parsed
  incrementally with bounded line/data sizes. Real 2.4.1 failure event types
  (`session.step.failed`, `session.execution.failed`, `session.retry.scheduled`,
  `session.compaction.failed`, `session.step.ended`) and legacy ZappCode shapes
  (`session.error`, `message.error`) are supported. Error structure is read
  from `data.error`, root `error` and `properties.error`, including provider
  adapter `response.body` strings and narrow `provider.quota` wrappers.
- **Dedupe**: the wall ledger claims one wall per session and wall kind within
  `REWALL_MS = 180 s`, so retry/step/execution variants of one wall count once
  while a distinct later wall or different wall kind counts again. Claims,
  policy counters and held prompts are encrypted and bounded.
- **Held prompt**: only a free-limit wall with a bounded session id while WARP
  and the tunnel are up captures the current tunnel IPv6 as the held address.
  Only the newest user message is eligible, and it must be plain text with any
  present `files`/`agents`/`skills` fields strictly empty.
- **Resume gate**: resume requires the engine ready, lane healthy, unpaused
  and idle (no connections other than the status probe itself,
  `busyConnections == 0`), tunnel up, and a fresh (≤ 120 s) verified WARP
  proof whose canonical IPv6 source matches the current tunnel expected IPv6.
  The proof must be newer than the hold and show an address different from
  the held address. The lane/proof/tunnel are re-checked immediately before
  the single POST per cycle, and the target session must be absent from
  `/api/session/active`. A `200` response is accepted only when the admitted
  inbox user shape matches the session; permanent `400/404/409` (and other
  non-retryable 4xx) discard the entry, while `401/403/408/425/429` and `5xx`
  retry with bounded backoff.

## 8. Tunnel keeper recovery

- `TunnelKeeper.evaluate` classifies the backend handshake timestamp as
  `FRESH` (≤ 135 s), `STALE`, `NEVER` (connected ≥ 180 s with no handshake),
  `HANDSHAKING` or `DOWN`. It is diagnostics only and never substitutes for
  egress proof.
- When `STALE` or `NEVER`, the keeper may reconnect the same WARP identity
  only if the engine is ready, the lane is healthy/WARP/idle/unpaused, there
  is no active engine session, the tunnel is up and no rotation, resume, spare
  reservation or live-turn lease owns the route. It first invalidates the old
  proof, then disconnects, reconnects and requests verification.
- Backoff is 60 s, 120 s, then 600 s maximum; the attempt count resets only
  after a fresh handshake is observed. A failed connect stays pending and is
  retried only while idle/eligible; a normal user disconnect is never
  auto-connected. Keeper recovery never registers a WARP identity, never
  touches the burn book or hop budget and never counts a hop.

## 9. Lane keeper recovery

- `LaneKeeperPolicy` observes the authenticated `/__zh/status` probe every
  10 s. A failed or missing status document must persist for a 10 s
  confirmation window before a restart is requested; one healthy probe resets
  the outage window.
- Restart requires the engine to be `READY` and no active route mutation
  (rotation, resume POST, spare reserve or tunnel repair). It sends one
  bounded Termux command: invalidate the route proof, then run `up.sh`.
  `up.sh` takes `lane.lock`, checks `/__zh/status` identity and launches the
  binary only if none is answering. It never scans for or kills processes.
- Attempts back off 30 s, 60 s, then 120 s maximum; attempts and backoff
  reset only after 30 s of stable healthy lane probes. A healthy lane that is
  paused or in direct mode is never restarted.
- After a requested restart answers, the guard clears the pending flag and,
  only if the lane is in WARP mode and the tunnel is up with a valid expected
  IPv6, asks Termux to run `verify.sh` for that address. Until that fresh
  proof arrives the route remains unverified and parked on the guard card.

## 10. Engine host keeper recovery

- The guard probes authenticated `/api/info` every 15 s. Only
  `EngineHealth.UNAVAILABLE` (connection failure) is recoverable; a token
  rejection (`UNAUTHORIZED`) or an unexpected server/version on the port
  (`INCOMPATIBLE`) is never auto-restarted because `serve.sh` itself fails
  closed on exactly those conflicts and never kills the other process.
- An unreachable engine must persist for a 15 s confirmation window before
  the guard calls `TermuxRelay.startHost` with the per-install device token,
  which runs `OPENCODE_SERVER_PASSWORD=<token> sh ~/.zh/serve.sh`. The host
  launcher keeps its `flock`, verifies the pinned engine archive SHA-256 if
  an install is needed, and exits without touching a healthy engine.
- Attempts back off 30 s → 60 s → 120 s → 240 s → 300 s maximum and reset
  only after 30 s of stable READY. A brief READY blip does not reset backoff;
  switching to `UNAUTHORIZED`/`INCOMPATIBLE` clears the outage window.
- The engine keeper never touches the tunnel, route proof, WARP identity,
  spare pool, burn book or hop budget, and is independent of lane recovery.
