package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Ipv6TextTest {
    @Test fun canonicalizesRfc5952Forms() {
        assertEquals(
            "2001:db8::ff00:42:8329",
            Ipv6Text.normalize("2001:0DB8:0000:0000:0000:ff00:0042:8329"),
        )
        assertEquals("2001:db8::1", Ipv6Text.normalize(" 2001:0db8:0:0:0:0:0:1 "))
        assertEquals("::", Ipv6Text.normalize("0:0:0:0:0:0:0:0"))
        assertEquals("::", Ipv6Text.normalize("::"))
        assertEquals("::1", Ipv6Text.normalize("0:0:0:0:0:0:0:1"))
        assertEquals("fe80::", Ipv6Text.normalize("FE80:0:0:0:0:0:0:0"))
        // Longest zero run wins; equal runs compress the first one.
        assertEquals("2001:db8::1:0:0:1", Ipv6Text.normalize("2001:db8:0:0:1:0:0:1"))
        assertEquals("2001:db8:0:1:1:1:1:1", Ipv6Text.normalize("2001:0db8:0:1:1:1:1:1"))
    }

    @Test fun rejectsNonIpv6AndHostileText() {
        for (raw in listOf(
            null, "", " ", "127.0.0.1", "1.2.3.4", "localhost", "not-an-ip",
            "2001:db8::1%eth0", "::::", ":1", "1:", "2001:db8:::1",
            "1:2:3:4:5:6:7:8:9", "12345::1", "[2001:db8::1]",
            "::ffff:192.0.2.1", "fe80::1/64",
        )) {
            assertNull(raw, Ipv6Text.normalize(raw))
        }
    }
}
