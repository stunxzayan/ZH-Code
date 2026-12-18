import datetime as dt
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import zh_guard as g  # noqa: E402


class ClassifyTests(unittest.TestCase):
    def test_free_limit_plain_text(self):
        wall = g.classify_text("Free usage limit reached. Try again later.")
        self.assertIsNotNone(wall)
        self.assertEqual(wall.kind, g.WallKind.FREE)
        self.assertTrue(wall.address_scoped)

    def test_free_limit_typed_error(self):
        payload = {"type": "session.error", "error": {"name": "FreeUsageLimitError", "message": "limit"}}
        wall = g.classify_response(payload, status=429)
        self.assertEqual(wall.kind, g.WallKind.FREE)
        self.assertEqual(wall.status, 429)

    def test_budget_needs_no_rotation(self):
        payload = {"error": {"message": "You've reached the spend limit for this model. Switch models to keep going."}}
        wall = g.classify_response(payload)
        self.assertEqual(wall.kind, g.WallKind.BUDGET)
        self.assertTrue(wall.per_model)
        self.assertFalse(wall.address_scoped)

    def test_go_limit(self):
        wall = g.classify_text("GoUsageLimitError: monthly cap reached")
        self.assertEqual(wall.kind, g.WallKind.GO)

    def test_ordinary_error_is_not_a_wall(self):
        self.assertIsNone(g.classify_text("Connection reset by peer"))
        self.assertIsNone(g.classify_response({"error": {"message": "invalid api key"}}))

    def test_retry_after_marks_account_wide(self):
        payload = {"error": {"message": "Free usage limit reached", "retryAfter": 3600}}
        wall = g.classify_response(payload)
        self.assertEqual(wall.retry_after_ms, 3_600_000)
        self.assertTrue(wall.account_wide)

    def test_short_retry_is_not_account_wide(self):
        payload = {"error": {"message": "Free usage limit reached", "retryAfterMs": 30_000}}
        wall = g.classify_response(payload)
        self.assertFalse(wall.account_wide)

    def test_nested_list_and_chatgpt_are_classified(self):
        payload = [{"error": {"message": "Free usage limit reached", "retryAfter": 3600}}]
        wall = g.classify_response(payload)
        self.assertEqual(wall.kind, g.WallKind.FREE)
        self.assertEqual(wall.retry_after_ms, 3_600_000)
        self.assertTrue(wall.account_wide)
        chatgpt = g.classify_response({"error": {"message": "ChatGPT subscription limit reached"}})
        self.assertEqual(chatgpt.kind, g.WallKind.CHATGPT)
    def test_typed_provider_errors_are_classified(self):
        free = g.classify_response({"error": {"type": "provider.free-limit", "message": "limit"}})
        self.assertEqual(free.kind, g.WallKind.FREE)
        self.assertTrue(free.address_scoped)
        model_budget = g.classify_response({"error": {"type": "provider.model-budget-limit", "message": "limit"}})
        self.assertEqual(model_budget.kind, g.WallKind.BUDGET)
        self.assertTrue(model_budget.per_model)
        account_budget = g.classify_response({"error": {"type": "provider.budget-limit", "message": "limit"}})
        self.assertEqual(account_budget.kind, g.WallKind.BUDGET)
        self.assertFalse(account_budget.per_model)
        self.assertEqual(g.classify_response({"error": {"type": "provider.go-limit", "message": "limit"}}).kind, g.WallKind.GO)
        self.assertEqual(g.classify_response({"error": {"type": "provider.rate-limit", "message": "limit"}}).kind, g.WallKind.RATE)
        self.assertEqual(g.classify_response({"error": {"type": "provider.chatgpt-limit", "message": "limit"}}).kind, g.WallKind.CHATGPT)

    def test_provider_quota_body_shapes_are_narrowed(self):
        quota_free = g.classify_response({
            "type": "provider.quota",
            "message": "x",
            "response": {"body": json.dumps({"error": {"type": "FreeUsageLimitError"}})},
        })
        self.assertEqual(quota_free.kind, g.WallKind.FREE)
        self.assertTrue(quota_free.address_scoped)

        quota_budget = g.classify_response({
            "type": "provider.quota",
            "message": "x",
            "response": {"body": json.dumps({"coverage": "models", "type": "BudgetLimitError"})},
        })
        self.assertEqual(quota_budget.kind, g.WallKind.BUDGET)
        self.assertTrue(quota_budget.per_model)
        self.assertFalse(quota_budget.address_scoped)

        quota_other = g.classify_response({"type": "provider.quota", "message": "x"})
        self.assertEqual(quota_other.kind, g.WallKind.OTHER)
        self.assertFalse(quota_other.address_scoped)


class PolicyTests(unittest.TestCase):
    def test_two_hops_then_pause(self):
        p = g.GuardPolicy()
        free = g.Wall(g.WallKind.FREE)
        now = 1_000_000
        d1 = p.on_wall(free, now)
        self.assertEqual(d1.action, "hop")
        p.on_hop_ok(now)

        # During the 75 s cooldown another wall only waits.
        d_wait = p.on_wall(free, now + 10_000)
        self.assertEqual(d_wait.action, "wait")

        # After the cooldown the second hop is allowed.
        d2 = p.on_wall(free, now + g.COOLDOWN_MS)
        self.assertEqual(d2.action, "hop")
        self.assertIn("2 of 2", d2.reason)
        p.on_hop_ok(now + g.COOLDOWN_MS)

        # Third wall on the same window pauses instead of hopping again.
        d3 = p.on_wall(free, now + 2 * g.COOLDOWN_MS)
        self.assertEqual(d3.action, "pause")
        self.assertGreater(d3.until_ms, now + 2 * g.COOLDOWN_MS)

    def test_account_wide_pauses_quickly(self):
        p = g.GuardPolicy()
        wall = g.Wall(g.WallKind.FREE, retry_after_ms=3_600_000)
        now = 5_000_000
        d1 = p.on_wall(wall, now)
        self.assertEqual(d1.action, "hop")  # first fresh address is still worth trying
        p.on_hop_ok(now)
        d2 = p.on_wall(wall, now + g.COOLDOWN_MS)
        self.assertEqual(d2.action, "hop")  # second and final try
        p.on_hop_ok(now + g.COOLDOWN_MS)
        d3 = p.on_wall(wall, now + 2 * g.COOLDOWN_MS)
        self.assertEqual(d3.action, "pause")
        self.assertLessEqual(d3.until_ms, now + 2 * g.COOLDOWN_MS + g.FREE_WALL_PAUSE_CAP_MS)

    def test_non_address_wall_never_hops(self):
        p = g.GuardPolicy()
        wall = g.Wall(g.WallKind.BUDGET, per_model=True)
        d = p.on_wall(wall, 123_456)
        self.assertEqual(d.action, "pause")

    def test_new_window_resets_counts(self):
        p = g.GuardPolicy()
        free = g.Wall(g.WallKind.FREE)
        now = 1_000
        p.on_wall(free, now)
        p.on_wall(free, now + g.COOLDOWN_MS)
        p.on_new_free_window()
        self.assertEqual(p.state.free_hops_spent, 0)
        self.assertEqual(p.on_wall(free, now + 10 * g.COOLDOWN_MS).action, "hop")

    def test_failed_hops_raise_backoff(self):
        p = g.GuardPolicy()
        self.assertEqual(p.rotation_wait_ms("warp"), g.COOLDOWN_MS)
        p.on_hop_failed()
        self.assertEqual(p.rotation_wait_ms("warp"), g.ROTATION_RETRY_MS)
        for _ in range(g.FAILED_HOPS_MAX):
            p.on_hop_failed()
        self.assertEqual(p.rotation_wait_ms("warp"), g.BACKOFF_MS)


class TimeTests(unittest.TestCase):
    def test_utc_midnight(self):
        now = dt.datetime(2026, 12, 15, 23, 59, 0, tzinfo=dt.timezone.utc)
        wait = g.ms_until_utc_midnight(int(now.timestamp() * 1000))
        self.assertEqual(wait, 60_000)
        # near midnight the answer is clamped to one minute so the caller never spins
        late = dt.datetime(2026, 12, 15, 23, 59, 30, tzinfo=dt.timezone.utc)
        self.assertEqual(g.ms_until_utc_midnight(int(late.timestamp() * 1000)), 60_000)

    def test_deadline_uses_stated_retry(self):
        wall = g.Wall(g.WallKind.FREE, retry_after_ms=120_000)
        self.assertEqual(g.free_limit_deadline_ms(wall, 1_000), 121_000)

    def test_ladder_is_capped(self):
        self.assertEqual(g.free_wall_ladder_ms(0), 15_000)
        self.assertEqual(g.free_wall_ladder_ms(99), g.FREE_WALL_PAUSE_CAP_MS)


if __name__ == "__main__":
    unittest.main(verbosity=2)
