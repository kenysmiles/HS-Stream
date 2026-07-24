package com.lagradost.cloudstream3.hs.providers

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HsBuiltInProviderIdentityTest {
    @Test
    fun `built in providers have stable unique ids`() {
        assertEquals(
            "builtin://hs-stream/yanhh3d",
            HsBuiltInProviderIdentity.providerId("YANHH3D"),
        )
        assertEquals(
            "builtin://hs-stream/kkphim",
            HsBuiltInProviderIdentity.providerId("KKPHIM"),
        )
        assertNotEquals(
            HsBuiltInProviderIdentity.providerId("YANHH3D"),
            HsBuiltInProviderIdentity.providerId("KKPHIM"),
        )
    }

    @Test
    fun `only payloads carrying a built in id use hs custom history`() {
        val builtInPayload = JSONObject()
            .put("providerId", HsBuiltInProviderIdentity.YANHH3D)
            .toString()
        val importedPluginPayload = JSONObject()
            .put("providerId", "YanHH3D")
            .toString()

        assertTrue(HsBuiltInProviderIdentity.handlesPayload(builtInPayload))
        assertFalse(HsBuiltInProviderIdentity.handlesPayload(importedPluginPayload))
        assertFalse(HsBuiltInProviderIdentity.handlesPayload("https://plugin.example/episode"))
    }
}
