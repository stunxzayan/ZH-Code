import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
import route_proof

EXPECTED = "2606:4700:110:8a36::1"
TRACE = "ip=172.68.1.2\nwarp=on\ncolo=KHI\n"


class RouteProofTests(unittest.TestCase):
    def lane(self, **changes):
        proof = {"source": EXPECTED, "target": "cloudflare.com:443", "at": 1_000}
        proof.update(changes)
        return proof

    def test_requires_warp_and_public_ipv6(self):
        self.assertFalse(route_proof.evaluate(TRACE, self.lane(), EXPECTED, now=1_010)["verified"])
        public = "ip=2606:4700:4700::1111\nwarp=on\n"
        self.assertTrue(route_proof.evaluate(public, self.lane(), EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(public.replace("warp=on", "warp=off"), self.lane(), EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(public.replace("warp=on", "warp=nope"), self.lane(), EXPECTED, now=1_010)["verified"])

    def test_requires_socket_bound_to_tunnel_address(self):
        public = "ip=2606:4700:4700::1111\nwarp=on\n"
        self.assertFalse(route_proof.evaluate(public, self.lane(source="fd01::2"), EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(public, self.lane(target="opencode.ai:443"), EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(public, None, EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(public, self.lane(at=800), EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(public, self.lane(at=1_020), EXPECTED, now=1_010)["verified"])

    def test_rejects_private_or_non_ipv6_egress(self):
        private = "ip=fd01::1\nwarp=on\n"
        self.assertFalse(route_proof.evaluate(private, self.lane(), EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(TRACE, self.lane(), EXPECTED, now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate("", self.lane(), EXPECTED, now=1_010)["verified"])

    def test_compares_ipv6_by_value_not_spelling(self):
        public = "ip=2606:4700:4700::1111\nwarp=on\n"
        expanded = "2606:4700:0110:0000:0000:0000:0000:0001"
        compressed = "2606:4700:110::1"
        self.assertTrue(route_proof.evaluate(public, self.lane(source=compressed), expanded, now=1_010)["verified"])
        self.assertTrue(route_proof.evaluate(public, self.lane(source=expanded), compressed, now=1_010)["verified"])
        self.assertEqual(compressed, route_proof.evaluate(public, self.lane(source=expanded), expanded, now=1_010)["source"])
        self.assertFalse(route_proof.evaluate(public, self.lane(), "not-an-address", now=1_010)["verified"])
        self.assertFalse(route_proof.evaluate(public, self.lane(at=True), EXPECTED, now=1_010)["verified"])


if __name__ == "__main__":
    unittest.main()
