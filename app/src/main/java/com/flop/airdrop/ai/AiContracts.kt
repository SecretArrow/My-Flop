package com.flop.airdrop.ai

import com.flop.airdrop.data.AppSettings

/**
 * Kontrak data & interface lapisan AI "My Flop".
 *
 * Dua provider didukung:
 *  - [OpenCodeServeProvider] (UTAMA): server agent lokal `opencode serve`
 *    milik pengguna — app mengirim instruksi bahasa alami, opencode menjalankan
 *    agent-nya sendiri; aksi app dipicu lewat format teks `[ACTION: nama {json}]`
 *    di balasan (TIDAK memakai function-calling API).
 *  - [OpenRouterProvider]: API kompatibel OpenAI dengan tool-calling penuh;
 *    orchestrator menjalankan tool-loop nyata terhadap [AiActionRegistry].
 *
 * Semua kelas immutable agar aman dipakai lintas coroutine/StateFlow.
 */

/** Info satu model AI (hasil listModels dari provider). */
data class AiModelInfo(
    val id: String,
    val name: String,
    val provider: String,
    val contextWindow: Long? = null,
)

/** Spesifikasi satu tool/aksi untuk function-calling (skema JSON string). */
data class ToolSpec(
    val name: String,
    val description: String,
    val parametersJsonSchema: String,
)

/** Satu panggilan tool yang diminta model (args JSON string). */
data class ToolCall(
    val id: String = "",
    val name: String,
    val argsJson: String = "{}",
)

/** Pesan percakapan dengan provider (role: system|user|assistant|tool). */
data class AiChatMessage(
    val role: String,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
)

/** Hasil satu putaran chat: teks jawaban + tool calls yang diminta model. */
data class AiChatResult(
    val text: String?,
    val toolCalls: List<ToolCall>,
    val raw: String,
)

/** Pesan bubble chat untuk UI (dipakai AiOrchestrator.state). */
data class AiUiMessage(
    val role: String,
    val text: String,
    val timeText: String,
)

/** State UI percakapan AI yang dipublikasikan orchestrator. */
data class AiUiState(
    val messages: List<AiUiMessage> = emptyList(),
    val busy: Boolean = false,
    val error: String? = null,
    val lastActions: List<String> = emptyList(),
)

/**
 * Kontrak yang dipenuhi tiap provider AI. Semua fungsi network suspend dan
 * defensif: kegagalan apapun dikembalikan lewat [Result.failure], tidak pernah
 * melempar exception ke pemanggil.
 */
interface AiProvider {
    /** Tes konektivitas + auth ke server provider. */
    suspend fun health(): Result<Boolean>

    /** Daftar model yang tersedia (untuk picker di Settings). */
    suspend fun listModels(): Result<List<AiModelInfo>>

    /**
     * Kirim percakapan. `tools` hanya dipakai provider function-calling;
     * provider agentic (opencode) boleh mengabaikannya dan menjawab teks.
     */
    suspend fun chat(messages: List<AiChatMessage>, tools: List<ToolSpec>): Result<AiChatResult>
}

/**
 * Factory provider dari snapshot settings. Dipakai orchestrator & UI Settings.
 * Context tidak diperlukan — provider hanya membaca konfigurasi dari cfg.
 */
object AiProviderFactory {

    /**
     * Buat provider sesuai `cfg.aiProvider`.
     * @param cfg snapshot settings (aiProvider, aiOpenCodeUrl, dsb).
     * @param context tidak dipakai (disimpan demi kompatibilitas pemanggil UI);
     *        provider dibangun murni dari cfg sehingga mudah diuji.
     * @param keyRing v1.18: ring multi-key OpenRouter (null = single-key lama).
     * @param modelPolicy v1.18: policy model + fallback (null = model tunggal).
     */
    fun providerOf(
        cfg: AppSettings.Snapshot,
        context: android.content.Context? = null,
        keyRing: OpenRouterKeyRing? = null,
        modelPolicy: AiModelPolicy? = null,
    ): AiProvider =
        when (cfg.aiProvider.lowercase().trim()) {
            "openrouter" -> OpenRouterProvider(cfg, null, keyRing, modelPolicy)
            // "opencode" (default, pilihan teratas) & nilai tak dikenal lainnya
            else -> OpenCodeServeProvider(cfg)
        }
}
