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
        assertEquals("PHIM AI", APIHolder.getApiFromNameNull("PHIM AI")?.name)
        assertEquals("KKPHIM", APIHolder.getApiFromNameNull("KKPHIM")?.name)
        assertEquals("VSMOV", APIHolder.getApiFromNameNull("VSMOV")?.name)
        assertEquals("PHIMHDC", APIHolder.getApiFromNameNull("PHIMHDC")?.name)
        assertEquals("HHTQ", APIHolder.getApiFromNameNull("HHTQ")?.name)
        assertEquals("PHIMLONGTIENG", APIHolder.getApiFromNameNull("PHIMLONGTIENG")?.name)
        assertEquals(
            "YANHH3D",
            HsBuiltInProviders.resolve(
                HsBuiltInProviderIdentity.YANHH3D,
                "https://yanhh3d.run/pham-nhan-tu-tien",
            )?.name,
        )
    }

    @Test
    fun `ported built in providers have stable ids url matching and sync slugs`() {
        assertEquals(
            "builtin://hs-stream/vsmov",
            HsBuiltInProviderIdentity.providerId("VSMOV"),
        )
        assertEquals(
            "builtin://hs-stream/phimhdc",
            HsBuiltInProviderIdentity.providerId("PHIMHDC"),
        )
        assertEquals(
            "builtin://hs-stream/hhtq",
            HsBuiltInProviderIdentity.providerId("HHTQ"),
        )
        assertEquals(
            "builtin://hs-stream/phimlongtieng",
            HsBuiltInProviderIdentity.providerId("PHIMLONGTIENG"),
        )

        assertEquals(
            "PHIMLONGTIENG",
            HsBuiltInProviderIdentity.providerName(
                providerIdentity = "",
                url = "https://www.baprangtv.com/phim/phong-sinh-thuy-khoi-long-tieng/",
            ),
        )
        assertEquals(
            "phim--phong-sinh-thuy-khoi-long-tieng",
            HsBuiltInProviderIdentity.extractSettingsSlug(
                HsBuiltInProviderIdentity.PHIMLONGTIENG,
                "https://www.baprangtv.com/phim/phong-sinh-thuy-khoi-long-tieng/",
            ),
        )
        assertEquals(
            "689",
            HsBuiltInProviderIdentity.extractSettingsSlug(
                HsBuiltInProviderIdentity.HHTQ,
                "https://hhhtq.team/phim/phim-689/",
            ),
        )
        assertEquals(
            "tien-nghich",
            HsBuiltInProviderIdentity.extractSettingsSlug(
                HsBuiltInProviderIdentity.VSMOV,
                "https://vsmov.com/phim/tien-nghich",
            ),
        )
        assertEquals(
            "builtin://hs-stream/phimai",
            HsBuiltInProviderIdentity.providerId("PHIM AI"),
        )
        assertEquals(
            "builtin://hs-stream/phimai",
            HsBuiltInProviderIdentity.providerId("daoanhtong"),
        )
        assertEquals(
            "PHIM AI",
            HsBuiltInProviderIdentity.providerName(
                providerIdentity = "",
                url = "https://daoanhtong.com/phimai/dai-can-vuong-gia",
            ),
        )
        assertEquals(
            "dai-can-vuong-gia",
            HsBuiltInProviderIdentity.extractSettingsSlug(
                HsBuiltInProviderIdentity.PHIMAI,
                "https://daoanhtong.com/phimai/dai-can-vuong-gia",
            ),
        )
        assertEquals(
            "tru-tien",
            HsBuiltInProviderIdentity.extractSettingsSlug(
                HsBuiltInProviderIdentity.PHIMAI,
                "/phimai/tru-tien",
            ),
        )
        assertEquals(
            "https://daoanhtong.com/phimai/thien-dao-du-do-pham-nhan-van-dao",
            HsBuiltInProviderIdentity.rewriteToActiveDomain(
                HsBuiltInProviderIdentity.PHIMAI,
                "/phimai/thien-dao-du-do-pham-nhan-van-dao",
            ),
        )
        assertEquals(
            "https://daoanhtong.com/phimai/thien-dao-du-do",
            HsBuiltInProviderIdentity.rewriteToActiveDomain(
                HsBuiltInProviderIdentity.PHIMAI,
                "https://daoanhtong.com/?series=Thiên Đạo Dư Đồ",
            ),
        )
        assertEquals(
            "PHIM AI",
            HsBuiltInProviderIdentity.providerName(
                providerIdentity = "",
                url = "/phimai/dai-can-vuong-gia",
            ),
        )
    }
}
