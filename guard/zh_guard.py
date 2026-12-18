"""ZH Code guard policy reference implementation.

This module is the executable specification of how ZH Code reacts when the
model provider answers with a usage limit ("wall"). The Android app implements
the same rules in Kotlin; this Python version exists so the policy can be
tested without a device.

The three ideas it encodes:

1. WALLS ARE TYPED. A free-tier address limit, an account-wide limit, a
   per-model spend limit, a rate limit and a subscription limit need different
   answers. Rotating the egress address only helps when the limit is scoped to
   the address.

2. ROTATION IS BOUNDED. Two address hops per free-limit window, a 75 s
   cooldown between hops, a 120 s backoff after repeated failures, and a pause
   until the next 00:00 UTC reset when the provider limit is account-wide.

3. NOTHING IS INVENTED. Every decision is a pure function of observed state
   and is returned together with a human-readable reason, so the UI can show
   exactly why it waited, hopped or paused.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Iterable, Optional
import calendar
import datetime as _dt
import re


# ---------------------------------------------------------------------------
# Constants (milliseconds unless stated otherwise)
# ---------------------------------------------------------------------------

COOLDOWN_MS = 75_000
BACKOFF_MS = 120_000
ROTATION_RETRY_MS = 120_000
REWALL_MS = 180_000
HANDSHAKE_GRACE_MS = 15_000

FAILED_HOPS_MAX = 5
FREE_WALL_HOPS_MAX = 2
FREE_WALL_REBUILDS_MAX = 2
FREE_WALL_PAUSE_CAP_MS = 300_000
FREE_WALL_LADDER_MS = (15_000, 60_000, 120_000, 180_000, 300_000)
FREE_LIMIT_MAX_WAIT_MS = 10_800_000  # 3 h
ACCOUNT_WIDE_RETRY_MS = 600_000       # a stated free-limit retry >= 10 min is account-wide

MSG_FREE = (
    "Free usage limit reached. Connect a provider or subscribe to OpenCode Go "
    "to keep going, or switch models."
)
MSG_WORKSPACE = "Workspace usage limit reached. Model use is paused until the limit resets."
MSG_BUDGET_MODEL = "You've reached the spend limit for this model. Switch models to keep going."


class WallKind(str, Enum):
    FREE = "free"
    GO = "go"
    BUDGET = "budget"
    WORKSPACE = "workspace"
    CHATGPT = "chatgpt"
    RATE = "rate"
    OTHER = "other"


@dataclass(frozen=True)
class Wall:
    kind: WallKind
    message: str = ""
    status: Optional[int] = None
    retry_after_ms: Optional[int] = None
    per_model: bool = False

    @property
    def address_scoped(self) -> bool:
        """Only a free-tier limit is expected to follow the egress /64."""
        return self.kind is WallKind.FREE

    @property
    def account_wide(self) -> bool:
        return (
            self.kind is WallKind.FREE
            and self.retry_after_ms is not None
            and self.retry_after_ms >= ACCOUNT_WIDE_RETRY_MS
        )


# ---------------------------------------------------------------------------
# Classification
# ---------------------------------------------------------------------------

_NEEDLES: tuple[tuple[str, WallKind, bool], ...] = (
    ("provider.free-limit", WallKind.FREE, False),
    ("free usage limit reached", WallKind.FREE, False),
    ("freeusagelimiterror", WallKind.FREE, False),
    ("provider.go-limit", WallKind.GO, False),
    ("gousagelimiterror", WallKind.GO, False),
    ("provider.workspace-limit", WallKind.WORKSPACE, False),
    ("workspace usage limit reached", WallKind.WORKSPACE, False),
    ("provider.model-budget-limit", WallKind.BUDGET, True),
    ("you've reached the spend limit for this model", WallKind.BUDGET, True),
    ("provider.budget-limit", WallKind.BUDGET, False),
    ("budgetlimiterror", WallKind.BUDGET, False),
    ("provider.rate-limit", WallKind.RATE, False),
    ("ratelimiterror", WallKind.RATE, False),
    ("rate limit", WallKind.RATE, False),
    ("provider.chatgpt-limit", WallKind.CHATGPT, False),
    ("provider.quota", WallKind.OTHER, False),
    ("requires more credits", WallKind.OTHER, False),
    ("can only afford", WallKind.OTHER, False),
    ("settings/credits", WallKind.OTHER, False),
    ("chatgpt", WallKind.CHATGPT, False),
)

_WALL_HINT_WORDS = (
    "usage limit",
    "rate limit",
    "quota",
    "spend limit",
    "credits",
)

_COVERAGE_MODELS = re.compile(r'"coverage"\s*:\s*"models"')


def classify_text(text: str, status: Optional[int] = None, retry_after_ms: Optional[int] = None) -> Optional[Wall]:
    """Return a Wall when *text* describes a provider usage limit, else None."""
    if not text:
        return None
    lowered = text.lower()
    for needle, kind, per_model in _NEEDLES:
        if needle in lowered:
            per_model = per_model or (kind is WallKind.BUDGET and _COVERAGE_MODELS.search(lowered) is not None)
            return Wall(kind=kind, message=text[:300], status=status, retry_after_ms=retry_after_ms, per_model=per_model)
    if any(word in lowered for word in _WALL_HINT_WORDS):
        return Wall(kind=WallKind.OTHER, message=text[:300], status=status, retry_after_ms=retry_after_ms)
    return None


def _retry_after_from(obj: Any) -> Optional[int]:
    if obj is None:
        return None
    if isinstance(obj, list):
        for item in obj:
            found = _retry_after_from(item)
            if found is not None:
                return found
        return None
    if not isinstance(obj, dict):
        return None
    for key in ("retryAfterMs", "retry_after_ms", "retryAfter", "retry_after"):
        if key in obj and isinstance(obj[key], (int, float)):
            val = int(obj[key])
            # bare seconds are small numbers; normalise to milliseconds
            if key in ("retryAfter", "retry_after") and val < 86_400:
                val *= 1000
            if val > 0:
                return val
    for value in obj.values():
        found = _retry_after_from(value)
        if found is not None:
            return found
    return None


def _iter_error_strings(node: Any) -> Iterable[str]:
    if isinstance(node, str):
        yield node
    elif isinstance(node, dict):
        for value in node.values():
            yield from _iter_error_strings(value)
    elif isinstance(node, list):
        for value in node:
            yield from _iter_error_strings(value)


def _iter_key_strings(node: Any, key: str) -> Iterable[str]:
    """Yield string values stored under *key* at any nesting depth."""
    if isinstance(node, dict):
        for name, value in node.items():
            if name == key and isinstance(value, str):
                yield value
            else:
                yield from _iter_key_strings(value, key)
    elif isinstance(node, list):
        for value in node:
            yield from _iter_key_strings(value, key)


def _message_from(payload: Any) -> Optional[str]:
    for message in _iter_key_strings(payload, "message"):
        if message.strip():
            return message
    return None


def _body_wall(payload: Any, status: Optional[int], retry: Optional[int]) -> Optional[Wall]:
    """Provider-adapter error bodies take precedence over the wrapper type."""
    bodies = list(_iter_key_strings(payload, "body"))
    if not bodies:
        return None
    body = "\n".join(bodies)
    lowered = body.lower()
    message = _message_from(payload) or body
    if "freeusagelimiterror" in lowered:
        return Wall(kind=WallKind.FREE, message=message[:300], status=status, retry_after_ms=retry)
    if "budgetlimiterror" in lowered:
        return Wall(
            kind=WallKind.BUDGET,
            message=message[:300],
            status=status,
            retry_after_ms=retry,
            per_model=_COVERAGE_MODELS.search(lowered) is not None,
        )
    if "gousagelimiterror" in lowered:
        return Wall(kind=WallKind.GO, message=message[:300], status=status, retry_after_ms=retry)
    return None


def _narrow_by_text(message: str, status: Optional[int], retry: Optional[int]) -> Optional[Wall]:
    if not message.strip():
        return None
    lowered = message.lower()
    if "free usage limit reached" in lowered or "freeusagelimiterror" in lowered:
        return Wall(kind=WallKind.FREE, message=message[:300], status=status, retry_after_ms=retry)
    if "workspace usage limit reached" in lowered or "budgetlimiterror" in lowered:
        return Wall(kind=WallKind.BUDGET, message=message[:300], status=status, retry_after_ms=retry)
    if "you've reached the spend limit for this model" in lowered:
        return Wall(kind=WallKind.BUDGET, message=message[:300], status=status, retry_after_ms=retry, per_model=True)
    if "gousagelimiterror" in lowered:
        return Wall(kind=WallKind.GO, message=message[:300], status=status, retry_after_ms=retry)
    if any(phrase in lowered for phrase in ("requires more credits", "can only afford", "settings/credits")):
        return Wall(kind=WallKind.OTHER, message=message[:300], status=status, retry_after_ms=retry)
    return None


def _typed_wall(payload: Any, status: Optional[int], retry: Optional[int]) -> Optional[Wall]:
    types = list(_iter_key_strings(payload, "type"))
    if not types:
        return None
    message = _message_from(payload) or ""
    for wall_type in types:
        if wall_type == "provider.free-limit":
            return Wall(kind=WallKind.FREE, message=message or wall_type, status=status, retry_after_ms=retry)
        if wall_type == "provider.go-limit":
            return Wall(kind=WallKind.GO, message=message or wall_type, status=status, retry_after_ms=retry)
        if wall_type == "provider.budget-limit":
            return Wall(kind=WallKind.BUDGET, message=message or wall_type, status=status, retry_after_ms=retry)
        if wall_type == "provider.model-budget-limit":
            return Wall(
                kind=WallKind.BUDGET,
                message=message or wall_type,
                status=status,
                retry_after_ms=retry,
                per_model=True,
            )
        if wall_type == "provider.rate-limit":
            return Wall(kind=WallKind.RATE, message=message or wall_type, status=status, retry_after_ms=retry)
        if wall_type == "provider.chatgpt-limit":
            return Wall(kind=WallKind.CHATGPT, message=message or wall_type, status=status, retry_after_ms=retry)
        if wall_type == "provider.workspace-limit":
            return Wall(kind=WallKind.WORKSPACE, message=message or wall_type, status=status, retry_after_ms=retry)
        if wall_type == "provider.quota":
            return _narrow_by_text(message, status, retry) or Wall(
                kind=WallKind.OTHER,
                message=message or wall_type,
                status=status,
                retry_after_ms=retry,
            )
    return None


def classify_response(payload: Any, status: Optional[int] = None) -> Optional[Wall]:
    """Classify a decoded JSON error payload (nested error/data shapes accepted)."""
    if isinstance(payload, str):
        return classify_text(payload, status=status)
    if not isinstance(payload, (dict, list)):
        return None

    retry = _retry_after_from(payload)
    wall = _body_wall(payload, status, retry)
    if wall is not None:
        return wall
    wall = _typed_wall(payload, status, retry)
    if wall is not None:
        return wall
    texts = list(_iter_error_strings(payload))
    if not texts:
        return None
    return classify_text("\n".join(texts), status=status, retry_after_ms=retry)


def is_wall_response(payload: Any, status: Optional[int] = None) -> bool:
    return classify_response(payload, status) is not None


# ---------------------------------------------------------------------------
# Time helpers
# ---------------------------------------------------------------------------

def ms_until_utc_midnight(now_ms: int) -> int:
    dt = _dt.datetime.fromtimestamp(now_ms / 1000.0, tz=_dt.timezone.utc)
    nxt = (dt + _dt.timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0)
    return max(int(nxt.timestamp() * 1000) - now_ms, 60_000)


def free_limit_deadline_ms(wall: Wall, now_ms: int) -> int:
    """When a free-limit window is expected to reopen, in epoch ms."""
    if wall.retry_after_ms and wall.retry_after_ms > 0:
        wait = min(max(wall.retry_after_ms, HANDSHAKE_GRACE_MS), FREE_LIMIT_MAX_WAIT_MS)
        return now_ms + wait
    return now_ms + ms_until_utc_midnight(now_ms)


def free_wall_ladder_ms(rungs_taken: int) -> int:
    if rungs_taken < 0:
        rungs_taken = 0
    return min(FREE_WALL_LADDER_MS[min(rungs_taken, len(FREE_WALL_LADDER_MS) - 1)], FREE_WALL_PAUSE_CAP_MS)


# ---------------------------------------------------------------------------
# Rotation policy
# ---------------------------------------------------------------------------

@dataclass
class Decision:
    action: str          # "idle" | "hop" | "wait" | "pause"
    reason: str
    until_ms: int = 0


@dataclass
class GuardState:
    free_hops_spent: int = 0
    free_rebuilds_spent: int = 0
    failed_hops: int = 0
    last_hop_ms: int = 0
    last_ok_hop_ms: int = 0
    pause_until_ms: int = 0
    account_wide_until_ms: int = 0
    rungs_taken: int = 0
    window_reset_at_ms: int = 0


@dataclass
class GuardPolicy:
    state: GuardState = field(default_factory=GuardState)

    # -- cooldowns ---------------------------------------------------------
    def rotation_wait_ms(self, mode: str = "warp") -> int:
        base = COOLDOWN_MS if mode in ("warp", "custom", "tor") else BACKOFF_MS
        if self.state.failed_hops >= FAILED_HOPS_MAX:
            return max(base, BACKOFF_MS)
        if self.state.failed_hops > 0:
            return max(base, ROTATION_RETRY_MS)
        return base

    def paused(self, now_ms: int) -> bool:
        return self.state.pause_until_ms > now_ms

    def window_expired(self, now_ms: int) -> bool:
        return self.state.window_reset_at_ms > 0 and now_ms >= self.state.window_reset_at_ms

    def poll(self, now_ms: int) -> bool:
        """Apply a free-window reset when the stored deadline has passed."""
        if not self.window_expired(now_ms):
            return False
        self.on_new_free_window()
        return True

    # -- wall handling -----------------------------------------------------
    def on_wall(self, wall: Wall, now_ms: int) -> Decision:
        """Decide what to do after the server reports *wall*.

        Returns one of:
          wait  - an active cooldown/pause has not expired yet
          hop   - rotate the egress address (bounded, idle-only)
          pause - stop hopping and wait for the provider window to reset
        """
        if self.window_expired(now_ms):
            self.on_new_free_window()
        if self.paused(now_ms):
            return Decision("wait", f"paused for {ceil_s(self.state.pause_until_ms - now_ms)}s more", self.state.pause_until_ms)

        if wall.kind is WallKind.FREE:
            self.state.window_reset_at_ms = free_limit_deadline_ms(wall, now_ms)
            if wall.account_wide:
                self.state.account_wide_until_ms = free_limit_deadline_ms(wall, now_ms)
                if self.state.free_hops_spent >= FREE_WALL_HOPS_MAX:
                    wait = min(self.state.account_wide_until_ms, now_ms + free_wall_ladder_ms(self.state.rungs_taken))
                    self.state.rungs_taken += 1
                    self.state.pause_until_ms = wait
                    return Decision(
                        "pause",
                        "free limit is account-wide and 2 fresh addresses already hit it - "
                        f"paused {ceil_s(wait - now_ms)}s",
                        wait,
                    )
                if not self._cooldown_ready(now_ms):
                    return Decision("wait", "wall noted - waiting out rotation cooldown", self.state.last_hop_ms + self.rotation_wait_ms())
                self.state.free_hops_spent += 1
                self.state.last_hop_ms = now_ms
                return Decision("hop", f"account-wide free limit, but trying fresh address {self.state.free_hops_spent} of {FREE_WALL_HOPS_MAX}")

            if self.state.free_hops_spent >= FREE_WALL_HOPS_MAX:
                wait = now_ms + free_wall_ladder_ms(self.state.rungs_taken)
                wait = min(wait, self.state.account_wide_until_ms or wait)
                self.state.rungs_taken += 1
                self.state.pause_until_ms = wait
                return Decision(
                    "pause",
                    f"free limit: {self.state.free_hops_spent} hops already spent - "
                    f"waiting {ceil_s(wait - now_ms)}s (request size, not address)",
                    wait,
                )
            if not self._cooldown_ready(now_ms):
                return Decision("wait", "wall noted - waiting out rotation cooldown", self.state.last_hop_ms + self.rotation_wait_ms())

            self.state.free_hops_spent += 1
            self.state.last_hop_ms = now_ms
            return Decision("hop", f"free limit on this address - hopping {self.state.free_hops_spent} of {FREE_WALL_HOPS_MAX}")

        if not wall.address_scoped:
            # Account-wide subscription / budget / rate limits are not fixed by a new /64.
            return Decision("pause", f"{wall.kind.value} limit is not address-scoped - rotation would not help", 0)

        if not self._cooldown_ready(now_ms):
            return Decision("wait", "wall noted - waiting out rotation cooldown", self.state.last_hop_ms + self.rotation_wait_ms())

        self.state.last_hop_ms = now_ms
        return Decision("hop", f"{wall.kind.value} limit is address-scoped - rotating")

    def _cooldown_ready(self, now_ms: int) -> bool:
        if self.state.last_hop_ms == 0:
            return True
        return now_ms - self.state.last_hop_ms >= self.rotation_wait_ms()

    # -- outcomes ----------------------------------------------------------
    def on_hop_ok(self, now_ms: int) -> None:
        self.state.failed_hops = 0
        self.state.last_ok_hop_ms = now_ms

    def on_hop_failed(self) -> None:
        self.state.failed_hops += 1
        if self.state.failed_hops >= FAILED_HOPS_MAX:
            self.state.pause_until_ms = self.state.last_hop_ms + BACKOFF_MS

    def on_new_free_window(self) -> None:
        """Call when the provider's free window reset (00:00 UTC or stated boundary)."""
        self.state.free_hops_spent = 0
        self.state.free_rebuilds_spent = 0
        self.state.rungs_taken = 0
        self.state.account_wide_until_ms = 0
        self.state.window_reset_at_ms = 0
        self.state.pause_until_ms = 0


def ceil_s(ms: int) -> int:
    return (ms + 999) // 1000


def wait_text(ms: int) -> str:
    ms = max(ms, 0)
    if ms < 60_000:
        return f"{ceil_s(ms)}s"
    return f"{ms // 60_000}m{(ms % 60_000) // 1000:02d}s"
