package com.flop.airdrop.ai

import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.engine.FlopEngine
import com.flop.airdrop.engine.LogHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Otak fitur AI "My Flop": mengoperasikan seluruh menu & fitur app
 * lewat bahasa alami (Indonesia) dengan dua provider:
 *
 *  - OpenRouter (function-calling): TOOL LOOP penuh — kirim messages+tools,
 *    bila model meminta tool_calls: eksekusi tiap aksi via
 *    [AiActionRegistry.execute], tambahkan hasil sebagai pesan role "tool",
 *    ulangi hingga model memberi jawaban akhir atau cfg.aiMaxToolSteps habis.
 *
 *  - OpenCode Serve (UTAMA, server agent lokal pengguna): provider
 *    menjalankan agent-nya sendiri, jadi orchestrator mengirim instruksi
 *    TANPA tools param; daftar kemampuan + status real-time disisipkan ke
 *    system text dengan konvensi balasan `[ACTION: nama {json args}]`.
 *    Orchestrator mem-parse balasan dengan bracket-counter parser,
 *    mengeksekusi aksi via registry, dan menempelkan ringkasan hasilnya
 *    ke jawaban akhir untuk UI.
 *
 * API publik untuk UI chat screen:
 *  - [state]: StateFlow<AiUiState> (messages, busy, error, lastActions)
 *  - [send], [clear], [refreshContext]
 */
class AiOrchestrator(
    private val settings: AppSettings,
    private val engine: FlopEngine,
    private val registry: AiActionRegistry,
    private val scope: CoroutineScope,
    /** v1.18: ring multi-key OpenRouter (null = perilaku lama single-key). */
    private val keyRing: OpenRouterKeyRing? = null,
    /** v1.18: policy model + fallback (null = model tunggal manual). */
    private val modelPolicy: AiModelPolicy? = null,
    /** v1.18: laporan watchdog ekosistem terakhir (disisipkan ke system prompt). */
    private val watchdogReport: (() -> String)? = null,
) : AiChatSession {

    private val _state = MutableStateFlow(AiUiState())
    override val state: StateFlow<AiUiState> = _state.asStateFlow()

    /** Riwayat percakapan provider (role system/user/assistant/tool). */
    private val history = ArrayList<AiChatMessage>()

    /** Mutex: satu send() pada satu waktu; send saat busy ditolak. */
    private val sendMutex = Mutex()

    /** Job permintaan yang sedang berjalan — target cancelCurrent() (v1.14.4). */
    private var currentJob: Job? = null

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ================= API publik =================

    /** Kirim pesan pengguna; jalankan seluruh alur AI + aksi. Non-blocking. */
    override fun send(userText: String) {
        val text = userText.trim()
        if (text.isEmpty()) return
        if (_state.value.busy) {
            pushMessage("assistant", "Masih memproses permintaan sebelumnya — tunggu sebentar.")
            return
        }
        currentJob = scope.launch { sendInner(text) }
    }

    /**
     * v1.14.4 (multi-tasking): batalkan permintaan yang sedang berjalan di
     * SESI INI — sesi lain tidak terpengaruh. State busy dipulihkan supaya
     * sesi langsung bisa dipakai lagi.
     */
    override fun cancelCurrent() {
        val job = currentJob
        currentJob = null
        if (_state.value.busy) {
            job?.cancel()
            LogHub.info("AI: permintaan sesi dibatalkan pengguna")
            pushMessage("assistant", "Permintaan dibatalkan — sesi siap dipakai lagi.")
            _state.value = _state.value.copy(busy = false)
        }
    }

    /** Kosongkan percakapan UI + riwayat provider. */
    override fun clear() {
        history.clear()
        _state.value = AiUiState(messages = emptyList(), busy = false, error = null, lastActions = emptyList())
        LogHub.info("AI: percakapan dibersihkan")
    }

    /** Paksa system prompt di-rebuild (status real-time diambil ulang) di send berikutnya. */
    fun refreshContext() {
        LogHub.info("AI: konteks akan di-refresh pada pesan berikutnya")
    }

    // ================= Alur utama =================

    private suspend fun sendInner(userText: String) {
        sendMutex.withLock {
            try {
                _state.value = _state.value.copy(busy = true, error = null)
                pushMessage("user", userText)
                history.add(AiChatMessage("user", userText))

                val cfg = settings.snapshot()
                if (!cfg.aiEnabled) {
                    val msg = "Fitur AI belum diaktifkan — nyalakan di Settings."
                    pushMessage("assistant", msg)
                    _state.value = _state.value.copy(busy = false)
                    return
                }

                val provider = AiProviderFactory.providerOf(cfg, null, keyRing, modelPolicy)
                // v1.18: sinkronkan ring/policy dengan snapshot terbaru.
                keyRing?.let { ring ->
                    ring.syncFrom(cfg)
                    ring.syncEntries(cfg)
                }
                val system = buildSystemPrompt(cfg)
                val actions = ArrayList<String>()

                val finalText: String = when (cfg.aiProvider.lowercase().trim()) {
                    "openrouter" -> runToolLoop(provider, system, actions, cfg.aiMaxToolSteps)
                    else -> runOpenCodeFlow(provider, system, actions)
                }

                history.add(AiChatMessage("assistant", finalText))
                pushMessage("assistant", finalText)
                _state.value = _state.value.copy(
                    busy = false,
                    lastActions = actions + _state.value.lastActions.take(9),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                // v1.14.4: permintaan dibatalkan (cancelCurrent / sesi ditutup)
                // — bukan error; pulihkan busy saja agar sesi bisa dipakai lagi.
                _state.value = _state.value.copy(busy = false)
            } catch (e: Exception) {
                LogHub.fail("AI: gagal — ${e.message}")
                _state.value = _state.value.copy(busy = false, error = e.message ?: "unknown error")
            }
        }
    }

    /**
     * TOOL LOOP (provider OpenRouter / function-calling):
     * kirim (system + riwayat) + tools; bila model minta tool_calls ->
     * eksekusi tiap aksi -> tambah pesan role "tool" dengan hasil ->
     * ulang hingga jawaban tanpa toolCalls atau langkah habis.
     */
    private suspend fun runToolLoop(
        provider: AiProvider,
        system: String,
        actions: MutableList<String>,
        maxSteps: Int,
    ): String {
        val tools = registry.describeAll()
        var steps = 0
        while (true) {
            steps++
            if (steps > maxSteps.coerceAtLeast(1)) {
                val msg = "Batas ${maxSteps.coerceAtLeast(1)} langkah tool tercapai — hasil sementara dilaporkan."
                LogHub.warn("AI: tool loop mencapai max steps ($maxSteps)")
                return msg
            }
            val outgoing = outgoingMessages(system)
            val res = provider.chat(outgoing, tools).getOrElse { e ->
                throw IllegalStateException("provider chat gagal: ${e.message}", e)
            }
            if (res.toolCalls.isEmpty()) {
                return res.text ?: "(model menjawab tanpa teks)"
            }
            // catat pesan assistant + tool_calls di riwayat
            history.add(AiChatMessage("assistant", res.text ?: "", toolCalls = res.toolCalls))
            // v1.14.4 (multi-tasking): aksi READ-ONLY yang berurutan dalam satu
            // balasan model dieksekusi PARALEL (async bersamaan, hasil tetap
            // masuk riwayat berurutan sesuai urutan daftar model). Aksi yang
            // berpotensi mengubah state (klaim, belanja, setting, wallet)
            // tetap satu-per-satu agar aman terhadap efek samping.
            var i = 0
            while (i < res.toolCalls.size) {
                val call = res.toolCalls[i]
                if (isReadOnlyTool(call.name)) {
                    var j = i
                    val batch = ArrayList<ToolCall>()
                    while (j < res.toolCalls.size && isReadOnlyTool(res.toolCalls[j].name)) {
                        batch.add(res.toolCalls[j]); j++
                    }
                    // v1.14.4 (fix CI): async/coroutineScope adalah EXTENSION
                    // function — tidak boleh dipanggil fully-qualified, wajib
                    // di-import dan dipanggil dengan nama pendek.
                    val results = coroutineScope {
                        batch.map { c -> async { c to registry.execute(c.name, c.argsJson) } }
                            .map { it.await() }
                    }
                    for ((c, result) in results) {
                        LogHub.info("AI: tool call ${c.name} ${c.argsJson.take(60)}")
                        actions.add("${if (result.startsWith("ERROR")) "✗" else "✓"} ${c.name}")
                        history.add(AiChatMessage("tool", result, toolCallId = c.id))
                    }
                    i = j
                } else {
                    LogHub.info("AI: tool call ${call.name} ${call.argsJson.take(60)}")
                    val result = registry.execute(call.name, call.argsJson)
                    actions.add("${if (result.startsWith("ERROR")) "✗" else "✓"} ${call.name}")
                    history.add(AiChatMessage("tool", result, toolCallId = call.id))
                    i++
                }
            }
        }
    }

    /**
     * Alur OpenCode Serve (tanpa function-calling): satu panggilan chat,
     * lalu parse semua `[ACTION: nama {json}]` dari balasan dan eksekusi.
     * Hasil aksi ditambahkan ke jawaban akhir.
     */
    private suspend fun runOpenCodeFlow(
        provider: AiProvider,
        system: String,
        actions: MutableList<String>,
    ): String {
        val outgoing = outgoingMessages(system)
        // tools dikirim untuk kelengkapan kontrak; opencode mengabaikannya
        val res = provider.chat(outgoing, emptyList()).getOrElse { e ->
            throw IllegalStateException("provider opencode gagal: ${e.message}", e)
        }
        val reply = res.text ?: return "(opencode menjawab kosong)"

        val parsed = parseActionDirectives(reply)
        if (parsed.isEmpty()) return reply

        val sb = StringBuilder(reply.trim())
        sb.append("\n\nHasil aksi:")
        for ((name, args) in parsed) {
            val result = registry.execute(name, args)
            actions.add("${if (result.startsWith("ERROR")) "✗" else "✓"} $name")
            // laporkan ringkas (baris pertama) agar bubble tidak raksasa
            val brief = result.lineSequence().take(4).joinToString(" | ")
            sb.append("\n• $name: $brief")
            // umpan balik ke riwayat agar percakapan berikutnya tahu hasilnya
            history.add(AiChatMessage("assistant", "[hasil aksi $name] $brief"))
        }
        return sb.toString()
    }

    /** Susun daftar pesan keluar: system + riwayat. */
    private fun outgoingMessages(system: String): List<AiChatMessage> =
        listOf(AiChatMessage("system", system)) + history.toList()

    // ================= System prompt =================

    /**
     * System prompt: identitas + STATUS APP REAL-TIME (dari engine/store)
     * + daftar aksi + instruksi perilaku. Di-rebuild tiap send sehingga
     * angka selalu segar (refreshContext tidak wajib dipanggil).
     */
    private suspend fun buildSystemPrompt(cfg: AppSettings.Snapshot): String {
        val wallets = engine.store.loadWallets()
        val balances = engine.store.loadBalances()
        val totalFlop = balances.values.mapNotNull { it.flop?.toDoubleOrNull() }.sum()
        val rs = engine.store.loadRunState()
        val mw = engine.minerWatch.status.value
        val faucetStatus = engine.faucet.status.value.name
        val active = if (AccountMode.isManual(cfg)) {
            if (cfg.activeWalletAddress.isEmpty()) "-" else cfg.activeWalletAddress
        } else "semua"
        val actionList = registry.describeAll().joinToString("\n") {
            "- ${it.name}: ${it.description} args=${it.parametersJsonSchema}"
        }
        val openCodeHint = if (cfg.aiProvider.lowercase().trim() != "openrouter") {
            "\nUntuk menjalankan aksi app, sertakan baris `[ACTION: nama_aksi {json args}]` di jawaban Anda " +
                "(bisa lebih dari satu). Setelah itu akan dilaporkan hasilnya.\n"
        } else {
            "\nUntuk menjalankan aksi app, panggil tool yang tersedia.\n"
        }
        return buildString {
            append("Anda adalah My Flop Assistant — asisten AI untuk mengoperasikan app FLOP airdrop (My Flop) ")
            append("dari ponsel pengguna. Pengguna memakai BAHASA INDONESIA — jawab dalam bahasa Indonesia yang natural.\n\n")
            append("STATUS APP REAL-TIME:\n")
            append("- Mode akun: ${cfg.accountMode.uppercase()} (wallet aktif: $active)\n")
            append("- Jumlah wallet: ${wallets.size}\n")
            append("- Total saldo tercatat: %.4f FLOP (%d wallet di balances)\n".format(totalFlop, balances.size))
            append("- Worker faucet: $faucetStatus (run_state ${rs.status}, cursor ${rs.cursor}/${rs.total})\n")
            append("- Miner watch: running=${mw.running}, KOSONG=${mw.freeCount}, auto-spend ok=${mw.autoSpendOkCount}\n")
            append("- Autorun: ${if (cfg.autorun) "ON" else "OFF"}\n\n")
            append("AKSI APP YANG TERSEDIA:\n$actionList\n")
            append(openCodeHint)
            // v1.18: konteks multi-key + policy + watchdog ekosistem.
            keyRing?.let { ring ->
                append("\nKONTEKS API OPENROUTER:\n- Status key: ${ring.statusSummary()}\n")
                append("- Mode model: ${cfg.aiModelPolicy} (favorit: ${cfg.aiFavoriteModels.joinToString(", ").ifBlank { "-" }})\n")
            }
            watchdogReport?.invoke()?.takeIf { it.isNotBlank() }?.let { report ->
                append("\nLAPORAN WATCHDOG EKOSISTEM FLOP (terbaru):\n$report\n")
            }
            append("\nATURAN PERILAKU:\n")
            append("- Jangan minta konfirmasi untuk aksi aman (cek saldo, klaim faucet, refresh, setelan); ")
            append("TANYAKAN dulu bila aksi berpotensi merusak (menghapus wallet).\n")
            append("- Setelah aksi dijalankan, laporkan hasilnya dengan angka nyata.\n")
            append("- Jangan mengarang data; bila aksi error, sampaikan penyebabnya.\n")
        }
    }

    // ================= Parser [ACTION: ...] =================

    /**
     * Parser direktif aksi dari teks balasan: cari tiap "[ACTION:" lalu baca
     * nama (snake_case) dan JSON args dengan BRACKET COUNTER ({} dihitung
     * berpasangan sehingga JSON nested aman) hingga ']' penutup baris.
     * Implementasi manual (bukan regex greedy) sesuai kontrak.
     */
    internal fun parseActionDirectives(text: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var i = 0
        while (true) {
            val start = text.indexOf("[ACTION:", i)
            if (start < 0) break
            var p = start + "[ACTION:".length
            // skip spasi
            while (p < text.length && text[p].isWhitespace()) p++
            // nama aksi: huruf/angka/underscore
            val nameSb = StringBuilder()
            while (p < text.length && (text[p].isLetterOrDigit() || text[p] == '_')) {
                nameSb.append(text[p]); p++
            }
            val name = nameSb.toString()
            if (name.isEmpty()) { i = start + 8; continue }
            // skip spasi setelah nama
            while (p < text.length && text[p].isWhitespace()) p++
            var args = "{}"
            if (p < text.length && text[p] == '{') {
                // JSON dengan bracket counter (nested braces aman)
                var depth = 0
                var inString = false
                var escaped = false
                val jsonStart = p
                loop@ while (p < text.length) {
                    val c = text[p]
                    when {
                        escaped -> escaped = false
                        inString && c == '\\' -> escaped = true
                        c == '"' -> inString = !inString
                        !inString && c == '{' -> depth++
                        !inString && c == '}' -> {
                            depth--
                            if (depth == 0) { p++; break@loop }
                        }
                    }
                    p++
                }
                val candidate = text.substring(jsonStart, p)
                args = try {
                    // validasi; normalisasi via re-encode agar aman dikirim ke registry
                    json.parseToJsonElement(candidate).toString()
                } catch (e: Exception) {
                    LogHub.warn("AI: args tidak valid untuk aksi $name — pakai {}")
                    "{}"
                }
            }
            // skip hingga ']' penutup (bila ada di baris yang sama)
            val close = text.indexOf(']', p)
            i = if (close >= 0 && close - p < 200) close + 1 else p
            if (name.isNotBlank()) out.add(name to args)
        }
        return out
    }

    // ================= Klasifikasi aksi (v1.14.4) =================

    /**
     * v1.14.4: aksi yang HANYA MEMBACA state app (tanpa efek samping) boleh
     * dieksekusi paralel dalam satu giliran model. Konseratif: hanya prefix
     * get_/list_ — aksi lain (klaim, belanja, setting, wallet) selalu serial.
     */
    internal fun isReadOnlyTool(name: String): Boolean =
        name.startsWith("get_") || name.startsWith("list_")

    // ================= Helper UI state =================

    private fun nowText(): String = SimpleDateFormat("HH:mm", Locale.US).format(Date())

    private fun pushMessage(role: String, text: String) {
        val msg = AiUiMessage(role = role, text = text, timeText = nowText())
        _state.value = _state.value.copy(messages = _state.value.messages + msg)
    }
}
