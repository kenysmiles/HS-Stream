package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.APIHolder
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
        assertEquals(
            "YANHH3D",
            HsBuiltInProviderIdentity.providerName(HsBuiltInProviderIdentity.YANHH3D),
        )
        assertEquals(
            "KKPHIM",
            HsBuiltInProviderIdentity.providerName("KKPhimProvider"),
        )
    }

    @Test
    fun `recognizes YANHH3D history urls on any moved domain`() {
        assertEquals(
            "YANHH3D",
            HsBuiltInProviderIdentity.providerName(
                providerIdentity = "",
                url = "https://yanhh3d.run/pham-nhan-tu-tien",
            ),
        )
        assertEquals(
            "YANHH3D",
            HsBuiltInProviderIdentity.providerName(
                providerIdentity = "legacy-missing-provider",
                url = "https://yanhh3d.future-domain/pham-nhan-tu-tien",
            ),
        )
        assertEquals(
            null,
            HsBuiltInProviderIdentity.providerName(
                providerIdentity = "legacy-missing-provider",
                url = "https://example.com/pham-nhan-tu-tien",
            ),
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

    @Test
    fun `built in registration is immediately available and idempotent`() {
        HsBuiltInProviders.register()
        HsBuiltInProviders.register()

        assertEquals(
            1,
            APIHolder.allProviders.count {
                it.sourcePlugin == HsBuiltInProviderIdentity.YANHH3D
            },
        )
        assertEquals(
            1,
            APIHolder.apis.count {
                it.sourcePlugin == HsBuiltInProviderIdentity.YANHH3D
            },
        )
        assertEquals("YANHH3D", APIHolder.getApiFromNameNull("YANHH3D")?.name)
        assertEquals("KKPHIM", APIHolder.getApiFromNameNull("KKPHIM")?.name)
        assertEquals(
            "YANHH3D",
            HsBuiltInProviders.resolve(
                HsBuiltInProviderIdentity.YANHH3D,
                "https://yanhh3d.run/pham-nhan-tu-tien",
            )?.name,
        )
    }
}
