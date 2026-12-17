package com.flop.airdrop

import com.flop.airdrop.ai.AiModelPolicy
import com.flop.airdrop.ai.OpenRouterKeyRing
import com.flop.airdrop.data.AppSettings
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.18 — MULTI API KEY + MODEL POLICY:
 *  - Klasifikasi error OpenRouter (pola diverifikasi live 2026-12-17):
 *    401 → key mati; 402 → saldo; 429 free-models-per-day → kuota harian;
 *    429 upstream → model sibuk (key tidak dihukum).
 *  - Rotasi: LRU pick, cooldown dipulihkan setelah kedaluwarsa, semua mati
 *    → pick null.
 *  - Kebijakan model: manual / always_free / favorites menghasilkan rantai
 *    kandidat yang benar + fallback saat model sibuk.
 */
class AiKeyRingAndPolicyTest {

    /** Ring dengan settings mock (classify/pick tidak memanggil settings). */
    private fun ring(): OpenRouterKeyRing = OpenRouterKeyRing(mockk(relaxed = true))

    private fun cfg(
        keys: List<AppSettings.OpenRouterKeyEntry> = emptyList(),
        legacyKey: String = "",
        policy: String = "manual",
        favorites: List<String> = emptyList(),
        model: String = "openai/gpt-4o-mini",
        autoSwitch: Boolean = true,
    ) = AppSettings.Snapshot(
        aiOpenRouterKeys = keys,
        aiOpenRouterKey = legacyKey,
        aiModelPolicy = policy,
        aiFavoriteModels = favorites,
        aiOpenRouterModel = model,
        aiKeyAutoSwitch = autoSwitch,
    )

    // ================= Klasifikasi error (pola LIVE) =================

    @Test
    fun `klasifikasi 401 adalah key invalid`() {
        val ring = ring()
        assertEquals(OpenRouterKeyRing.ChatFailure.KEY_INVALID, ring.classify(401, null))
    }

    @Test
    fun `klasifikasi 402 adalah saldo habis`() {
        val ring = ring()
        assertEquals(OpenRouterKeyRing.ChatFailure.KEY_NO_CREDIT, ring.classify(402, null))
    }

    @Test
    fun `klasifikasi 429 free-models-per-day adalah kuota harian`() {
        val ring = ring()
        assertEquals(
            OpenRouterKeyRing.ChatFailure.KEY_DAILY_QUOTA,
            ring.classify(429, "Rate limit exceeded: free-models-per-day. Add 10 credits"),
        )
    }

    @Test
    fun `klasifikasi 429 upstream adalah model sibuk`() {
        val ring = ring()
        assertEquals(
            OpenRouterKeyRing.ChatFailure.MODEL_BUSY,
            ring.classify(429, "z-ai/glm-5.3:free is temporarily rate-limited upstream. Please retry"),
        )
    }

    @Test
    fun `klasifikasi 200 tidak ada kegagalan`() {
        val ring = ring()
        assertEquals(OpenRouterKeyRing.ChatFailure.NONE, ring.classify(200, null))
    }

    // ================= Rotasi & cooldown =================

    @Test
    fun `usableEntries - multi key dipakai, legacy fallback tunggal`() {
        val ring = ring()
        // multi
        val multi = ring.usableEntries(cfg(keys = listOf(
            AppSettings.OpenRouterKeyEntry("A", "sk-or-v1-aaa"),
            AppSettings.OpenRouterKeyEntry("B", "sk-or-v1-bbb"),
        )))
        assertEquals(2, multi.size)
        // legacy
        val legacy = ring.usableEntries(cfg(legacyKey = "sk-or-v1-legacy"))
        assertEquals(1, legacy.size)
        assertEquals("sk-or-v1-legacy", legacy[0].key)
        // kosong
        assertTrue(ring.usableEntries(cfg()).isEmpty())
    }

    @Test
    fun `pick LRU - key jarang dipakai terpilih, key terpakai belakangan dihindari`() {
        val ring = ring()
        ring.syncFrom(cfg(keys = listOf(
            AppSettings.OpenRouterKeyEntry("A", "sk-or-v1-aaaaaaaaaaaaaaaaaaaaaaaa"),
            AppSettings.OpenRouterKeyEntry("B", "sk-or-v1-bbbbbbbbbbbbbbbbbbbbbbbb"),
        )))
        val p1 = ring.pick()!!
        val p2 = ring.pick()!!
        // dua pick berturut harus SELALU memilih key BERBEDA (LRU)
        assertFalse(p1.index == p2.index && p2.index == p1.index && p1.index == p2.index)
        assertTrue(p1.index != p2.index)
    }

    @Test
    fun `report kuota harian - key cooldown lalu pulih`() {
        val ring = ring()
        ring.syncFrom(cfg(keys = listOf(
            AppSettings.OpenRouterKeyEntry("A", "sk-or-v1-aaaaaaaaaaaaaaaaaaaaaaaa"),
        )))
        val f = ring.report(0, 429, "Rate limit exceeded: free-models-per-day")
        assertEquals(OpenRouterKeyRing.ChatFailure.KEY_DAILY_QUOTA, f)
        assertEquals(OpenRouterKeyRing.KeyStatus.COOLDOWN, ring.state.value.states[0].status)
        assertNull(ring.pick()) // satu-satunya key cooldown → tidak ada
        // paksa cooldown kedaluwarsa
        val st = ring.state.value.states[0]
        val revived = st.copy(cooldownUntilMs = System.currentTimeMillis() - 1)
        val field = OpenRouterKeyRing::class.java.getDeclaredField("_state")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(ring) as kotlinx.coroutines.flow.MutableStateFlow<OpenRouterKeyRing.RingState>
        flow.value = OpenRouterKeyRing.RingState(listOf(revived), 0)
        assertNotNull(ring.pick()) // pulih setelah cooldown lewat
    }

    @Test
    fun `report 401 - key mati permanen`() {
        val ring = ring()
        ring.syncFrom(cfg(keys = listOf(
            AppSettings.OpenRouterKeyEntry("A", "sk-or-v1-aaaaaaaaaaaaaaaaaaaaaaaa"),
        )))
        ring.report(0, 401, null)
        assertEquals(OpenRouterKeyRing.KeyStatus.DEAD, ring.state.value.states[0].status)
        assertNull(ring.pick())
        assertFalse(ring.hasUsableKey())
    }

    @Test
    fun `report model sibuk - key tetap aktif`() {
        val ring = ring()
        ring.syncFrom(cfg(keys = listOf(
            AppSettings.OpenRouterKeyEntry("A", "sk-or-v1-aaaaaaaaaaaaaaaaaaaaaaaa"),
        )))
        ring.report(0, 429, "temporarily rate-limited upstream")
        assertEquals(OpenRouterKeyRing.KeyStatus.ACTIVE, ring.state.value.states[0].status)
        assertTrue(ring.hasUsableKey())
    }

    @Test
    fun `mask key untuk tampilan`() {
        val ring = ring()
        val m = ring.mask("sk-or-v1-98bb04f36ceb9c29")
        assertTrue(m.startsWith("sk-or-v1-98"))
        assertTrue(m.contains("…"))
    }

    // ================= Model policy =================

    @Test
    fun `policy manual - model cfg pertama lalu fallback free`() {
        val p = AiModelPolicy()
        val chain = p.candidateChain(cfg(model = "my/paid-model"))
        assertEquals("my/paid-model", chain.first())
        assertTrue(chain.size > 1) // ada fallback free
    }

    @Test
    fun `policy favorites - urutan favorit di depan`() {
        val p = AiModelPolicy()
        val chain = p.candidateChain(cfg(
            policy = "favorites",
            favorites = listOf("a/model-1", "b/model-2"),
        ))
        assertEquals("a/model-1", chain[0])
        assertEquals("b/model-2", chain[1])
    }

    @Test
    fun `policy always_free - tidak ada model berbayar`() {
        val p = AiModelPolicy()
        val chain = p.candidateChain(cfg(
            policy = "always_free",
            favorites = listOf("paid/model-x"), // favorit berbayar HARUS diabaikan
        ))
        assertTrue(chain.isNotEmpty())
        // semua kandidat free (id :free atau via katalog — tanpa katalog live,
        // known-list semuanya :free)
        assertTrue(chain.all { it.endsWith(":free") })
    }

    @Test
    fun `markBusy - model sibuk dikeluarkan dari rantai sementara`() {
        val p = AiModelPolicy()
        p.markBusy("scaledown/toolcall-fast:free")
        val chain = p.candidateChain(cfg(policy = "always_free"))
        assertFalse(chain.contains("scaledown/toolcall-fast:free"))
        // clearBusy memulihkan
        p.clearBusy("scaledown/toolcall-fast:free")
        assertTrue(p.candidateChain(cfg(policy = "always_free")).contains("scaledown/toolcall-fast:free"))
    }
}

/** Ring dgn settings mock — dipakai semua test di atas. */
