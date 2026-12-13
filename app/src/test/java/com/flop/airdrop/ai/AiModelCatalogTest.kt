package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.network.FlopNetwork
import com.flop.airdrop.network.HttpResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test AiModelCatalog — katalog model AI (fetch/search/free-only)
 * dengan FlopNetwork mock (httpJson) dan AppSettings mockk (pola
 * FakeEngineParts: AppSettings = class Android DataStore, tidak bisa
 * di-instantiate di JVM; cukup stub snapshot()).
 */
class AiModelCatalogTest {

    private val openRouterFixture = """
        {"data":[
            {"id":"openai/gpt-4o","name":"GPT-4o","context_length":128000,
             "pricing":{"prompt":"0.0025","completion":"0.01"}},
            {"id":"meta/muse:free","name":"Muse","context_length":65536,
             "pricing":{"prompt":"0","completion":"0"}}
        ]}
    """.trimIndent()

    private val openCodeFixture = """{"models":[{"id":"local-model","name":"Local"}]}"""

    private fun settings(provider: String, opencodeUrl: String = ""): AppSettings {
        val s = mockk<AppSettings>()
        coEvery { s.snapshot() } returns AppSettings.Snapshot(
            aiProvider = provider,
            aiOpenCodeUrl = opencodeUrl,
        )
        return s
    }

    private fun stubHttp(network: FlopNetwork, url: String, code: Int, body: String) {
        coEvery {
            network.httpJson(eq(url), eq("GET"), any(), any(), any(), any())
        } returns HttpResult(code, body, null, if (code == 200) null else "err ${code}")
    }

    // ================= OpenRouter =================

    @Test
    fun `openrouter fetch parse search dan freeOnly`() = runTest {
        val network = mockk<FlopNetwork>()
        stubHttp(network, AiModelCatalog.OPENROUTER_MODELS_URL, 200, openRouterFixture)
        val catalog = AiModelCatalog(settings("openrouter"), network)

        catalog.fetch()
        val st = catalog.state.value
        assertFalse(st.loading)
        assertNull(st.error)
        assertEquals(2, st.models.size)
        assertEquals(2, st.filtered.size)
        assertTrue(st.source.contains("OpenRouter"))

        // search "muse" -> hanya meta/muse:free, dan model itu free
        catalog.setSearch("muse")
        assertEquals(1, catalog.state.value.filtered.size)
        val muse = catalog.state.value.filtered.first()
        assertEquals("meta/muse:free", muse.id)
        assertTrue(muse.isFree)

        // reset search -> 2 lagi; freeOnly -> hanya model gratis
        catalog.setSearch("")
        assertEquals(2, catalog.state.value.filtered.size)
        catalog.setFreeOnly(true)
        assertEquals(1, catalog.state.value.filtered.size)
        assertTrue(catalog.state.value.filtered.first().isFree)
        assertTrue(
            "gpt-4o tidak free",
            catalog.state.value.models.first { it.id == "openai/gpt-4o" }.let { !it.isFree },
        )
    }

    @Test
    fun `openrouter http 500 menghasilkan error`() = runTest {
        val network = mockk<FlopNetwork>()
        stubHttp(network, AiModelCatalog.OPENROUTER_MODELS_URL, 500, "boom")
        val catalog = AiModelCatalog(settings("openrouter"), network)

        catalog.fetch()
        val st = catalog.state.value
        assertFalse(st.loading)
        assertNotNull("error harus terisi", st.error)
        assertTrue("error memuat 500: ${st.error}", st.error!!.contains("500"))
        assertEquals(0, st.models.size)
    }

    // ================= OpenCode Serve (fallback path) =================

    @Test
    fun `opencode fallback v1 models gagal lalu models sukses`() = runTest {
        val network = mockk<FlopNetwork>()
        val base = "http://localhost:9999"
        stubHttp(network, "$base/v1/models", 404, "")
        stubHttp(network, "$base/models", 200, openCodeFixture)
        val catalog = AiModelCatalog(settings("opencode", base), network)

        catalog.fetch()
        val st = catalog.state.value
        assertFalse(st.loading)
        assertNull(st.error)
        assertEquals(1, st.models.size)
        assertEquals("local-model", st.models.first().id)
        assertEquals("Local", st.models.first().name)
        assertTrue("server lokal dianggap gratis", st.models.first().isFree)
        assertTrue(st.source.contains("OpenCode Serve"))

        // urutan fallback: /v1/models sekali, /models sekali, /api/models tidak pernah
        coVerify(exactly = 1) {
            network.httpJson(eq("$base/v1/models"), eq("GET"), any(), any(), any(), any())
        }
        coVerify(exactly = 1) {
            network.httpJson(eq("$base/models"), eq("GET"), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            network.httpJson(eq("$base/api/models"), eq("GET"), any(), any(), any(), any())
        }
    }
}
