package dev.zhcode.app

import dev.zhcode.app.engine.EngineEndpoint
import dev.zhcode.app.engine.EngineHealth
import dev.zhcode.app.engine.engineHealth
import dev.zhcode.app.engine.readBounded
import dev.zhcode.app.lane.LaneStatus
import org.junit.Assert.*
import org.junit.Test

class EngineContractTest {
    @Test fun tokensAreAcceptedOnlyByExactLocalOrigin() {
        assertTrue(EngineEndpoint.isLocal("http://127.0.0.1:4097/"))
        assertTrue(EngineEndpoint.isLocal("http://127.0.0.1:4097/api/session?limit=10"))
        for (url in listOf("https://127.0.0.1:4097", "http://127.0.0.1:4096", "http://127.0.0.1",
            "http://127.0.0.1.evil.test:4097", "http://evil.test:4097", "http://token@127.0.0.1:4097",
            "http://127.0.0.1:4097@evil.test", "file:///etc/passwd", "javascript:alert(1)", "//127.0.0.1:4097")) {
            assertFalse(url, EngineEndpoint.isLocal(url))
        }
    }

    @Test fun healthyMeansAuthenticatedCompatibleEngine() {
        assertEquals(EngineHealth.READY, engineHealth(200, """{"version":"2.4.1"}"""))
        assertEquals(EngineHealth.UNAUTHORIZED, engineHealth(401, ""))
        assertEquals(EngineHealth.UNAUTHORIZED, engineHealth(403, ""))
        for (body in listOf("<html>login</html>", "{}", """{"version":"1.0"}""", "[]")) {
            assertEquals(EngineHealth.INCOMPATIBLE, engineHealth(200, body))
        }
    }

    @Test fun rejectsOversizedResponse() {
        assertEquals(10, ByteArray(10).inputStream().use { it.readBounded(10) }.size)
        assertEquals(0, ByteArray(0).inputStream().use { it.readBounded(0) }.size)
        assertThrows(IllegalArgumentException::class.java) { ByteArray(11).inputStream().use { it.readBounded(10) } }
    }

    @Test fun laneRequiresIdentityAndReadsActualControls() {
        assertNull(LaneStatus.parse("""{"ok":true,"name":"other"}"""))
        val status = LaneStatus.parse("""{"ok":true,"name":"zh_lane","paused":true,"mode":"direct","strict":false,"active":4}""")!!
        assertTrue(status.ok)
        assertTrue(status.paused)
        assertEquals(4L, status.active)
    }
}
