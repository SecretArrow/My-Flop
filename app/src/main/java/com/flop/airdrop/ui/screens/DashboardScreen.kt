@file:OptIn(ExperimentalMaterial3Api::class)

package com.flop.airdrop.ui.screens

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Paid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.flop.airdrop.FlopApp
import com.flop.airdrop.data.AccountMode
import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.FaucetEngine
import com.flop.airdrop.engine.LogHub
import com.flop.airdrop.ui.LocalUiDensity
import com.flop.airdrop.ui.formatFlopShort
import com.flop.airdrop.ui.isCompact
import com.flop.airdrop.ui.showRaw
import com.flop.airdrop.ui.components.BannerKind
import com.flop.airdrop.ui.components.FlopBadge
import com.flop.airdrop.ui.components.FlopHeaderBar
import com.flop.airdrop.ui.components.FlopListRow
import com.flop.airdrop.ui.components.FlopProgress
import com.flop.airdrop.ui.components.MonoText
import com.flop.airdrop.ui.components.SectionCard
import com.flop.airdrop.ui.components.StatCard
import com.flop.airdrop.ui.components.StatusBanner
import com.flop.airdrop.ui.components.logTagColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dashboard v1.4.0 — redesign visual: header + grid StatCard, banner
 * status global (worker/autorun/IP-Guard/pesawat), aksi cepat & kesehatan
 * sebagai FlopListRow, kontrol v1.3.0 yang tidak muat dipindah ke
 * SectionCard "Lainnya" (SEMUA fitur lama dipertahankan).
 *
 * [onOpenPane] membuka pane baru (recovery/gateway/permissions/participants);
 * default {} menjaga kompatibilitas dengan pemanggil lama tanpa argumen.
 *
 * v1.8.0: density UI — Minimalis menyembunyikan subjudul/hint/statistik
 * sekunder; Detail menampilkan alamat penuh, saldo presisi, dan detail
 * mentah hasil operasi. Standart: perilaku lama dipertahankan.
 *
 * v1.14.3: saldo SELALU FRESH — balanceFlow kini di-refresh engine lewat
 * poll mtime balances.json (FlopEngine), + LaunchedEffect resume di sini;
 * grid StatCard baru: Saldo Total, Voucher, Wallet Bersaldo, Refill Sukses,
 * Butuh Recovery, Klaim Hari Ini, Sesi Aktif, Wallet Aktif (2 baris × 3
 * kolom + baris pendamping, ikon konsisten).
 */
@Composable
fun DashboardScreen(onOpenPane: (String) -> Unit = {}) {
    val app = FlopApp.instance
    val engine = app.engine
    val scope = rememberCoroutineScope()
    // v1.8.0: density UI aktif (Minimalis/Standart/Detail) — dibaca sekali di
    // root layar; MINIMAL menyembunyikan elemen sekunder, DETAIL menampilkan
    // nilai mentah yang biasanya dipangkas.
    val density = LocalUiDensity.current

    // ---------- State nyata v1.3.0 ----------
    val status by engine.faucet.status.collectAsState()
    val progress by engine.faucet.progress.collectAsState()
    val logs by LogHub.logs.collectAsState()
    // v1.14.3: balanceFlow kini carry walletsWithFlop + updatedAt (dari
    // FlopEngine poll mtime balances.json — lihat komentar engine).
    val balances by engine.balanceFlow.collectAsState()
    // v1.17: voucherFlow — ringkasan vouchers.json reaktif (poll mtime
    // FlopEngine, pola identik balances) — StatCard Voucher langsung
    // berubah saat cek voucher menulis file.
    val vouchersFlow by engine.voucherFlow.collectAsState()
    // v1.17.4: kesehatan proxy reaktif — dipoll FlopEngine (scope IO engine,
    // interval 15 s; mtime file proxy + purge TTL blacklist), dashboard TIDAK
    // lagi memanggil listFor()/blockedSummary() di composition (I/O main
    // thread + angka basi saat dashboard idle).
    val proxyHealth by engine.proxyHealth.collectAsState()
    // v1.14.3: jurnal belanja live — dasar stat "Butuh Recovery".
    val spendEntries by engine.spendJournal.entries.collectAsState()
    val watch by engine.minerWatch.status.collectAsState()
    val manual by engine.manualOps.state.collectAsState()
    val guard by engine.ipGuard.state.collectAsState()
    val airplane by engine.airplane.state.collectAsState()
    val autorun by app.autorun.status.collectAsState()
    // v1.15: progres task manual — statusLine dipakai kartu "Tugas".
    val taskProg by engine.orchestrator.progress.collectAsState()
    var cfg by remember { mutableStateOf(AppSettings.Snapshot()) }
    var wallets by remember { mutableStateOf(listOf<Wallet>()) }
    var claimsToday by remember { mutableStateOf(0) }
    // v1.14.3: total voucher FLOP semua wallet (vouchers.json via
    // store.loadVouchers — fungsi JsonStore tambahan v1.14.3).
    // v1.17: kini juga reaktif lewat vouchersFlow (poll mtime vouchers.json)
    // — LaunchedEffect di bawah me-recompute tiap flow itu berubah.
    var voucherTotal by remember { mutableStateOf(0.0) }
    // v1.14.3: jumlah wallet berhasil refill (definisi: faucetStatus ==
    // "success" di wallets.json + state.json success — persisten, dihitung
    // bersama claimsToday di IO dispatcher).
    var refillOk by remember { mutableStateOf(0) }
    // v1.14.3: resume counter — dinaikkan tiap ON_RESUME supaya loader
    // state (wallets/voucher/refill) dijalankan ulang saat user balik tab
    // dan batas "stale" jurnal dievaluasi ulang.
    var resumeTick by remember { mutableStateOf(0) }

    // State dialog "Kirim / Transfer FLOP" (fitur v1.3.0 — dipertahankan;
    // v1.17.5 judul dibedakan dari Belanja Miner = sesi agent).
    var showSpendDialog by remember { mutableStateOf(false) }
    var spendFrom by remember { mutableStateOf("") }
    var spendDest by remember { mutableStateOf("") }
    // v1.12: default dari setting agentMinFlop (samakan WalletDetailScreen),
    // bukan hardcode "0.5" — user yang menaikkan spend minimum tetap ditawari
    // nilai settingnya. Reset saat dialog dibuka agar perubahan setting terlihat.
    var spendAmount by remember { mutableStateOf("0.5") }
    var spendError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        engine.settings.snapshotFlow.collect { cfg = it }
    }

    // v1.14.3: refresh saat screen MUNCUL KEMBALI (lifecycle resume) —
    // saldo dari balanceFlow sudah fresh lewat poll engine, tapi data stat
    // yang dibaca file (wallets/state/vouchers) perlu reload supaya angka
    // voucher/refill/klaim tidak basi saat user kembali dari tab lain.
    // Pola observer sama dengan WalletsScreen (ON_RESUME -> reload).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                // Refresh paksa ringkasan saldo juga (satu pembacaan file,
                // debounce-nya mtime poller mencegah dobel di tick berikut).
                engine.refreshBalanceSummary()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Muat daftar wallet + hitung klaim faucet sukses HARI INI + total
    // voucher + jumlah refill sukses dari data nyata file json (wallets /
    // state.json / vouchers.json — semua PERSISTEN, survive restart).
    // Dihitung ulang tiap ada hasil operasi manual baru, siklus autorun
    // baru, progres worker berubah, file stat lain berubah (resumeTick),
    // atau balances.json berubah (balances.updatedAt — refill/saldo sering
    // digandakan bersamaan oleh siklus autorun).
    // IO di Dispatchers.IO (tanpa blocking composition).
    LaunchedEffect(
        manual.last?.atMs, autorun.cycle, progress?.processed,
        resumeTick, balances.updatedAt, vouchersFlow.updatedAt,
    ) {
        wallets = withContext(Dispatchers.IO) { engine.store.loadWallets() }
        val states = withContext(Dispatchers.IO) { engine.store.loadClaimStates() }
        val today = LocalDate.now().toString()
        claimsToday = wallets.count { w ->
            (w.faucetStatus == "success" && isoToLocalDate(w.faucetLastAt) == today) ||
                (states[w.address]?.success == true && isoToLocalDate(states[w.address]?.lastAt) == today)
        }
        // v1.14.3: voucher total = jumlahkan VoucherWalletEntry.voucherFlop
        // dari vouchers.json (cache per-address; sub-kontra Entities:
        // "error tidak menghapus data sukses" — null di-skip aman).
        // v1.17: vouchersFlow.updatedAt sudah menjadi key effect — recompute
        // total ini juga saat poller engine mendeteksi vouchers.json berubah.
        val vouchers = withContext(Dispatchers.IO) { engine.store.loadVouchers() }
        voucherTotal = vouchers.values.mapNotNull { it.voucherFlop }.sum()
        // sinkron-kan cache reaktif engine (single source of truth tampilan
        // StatCard Voucher) supaya poller tidak menimpa nilai lama saat race.
        if (vouchersFlow.totalVoucherFlop != voucherTotal) {
            engine.refreshVoucherSummary()
        }
        // v1.14.3: "Refill Sukses" = wallet dengan klaim faucet OK yang
        // persisten: faucetStatus "success" di wallets.json DAN state.json
        // success. FaucetEngine menulis kedua flag di SETIAP klaim OK (worker
        // batch & singleClaim refill/starter — cek FaucetEngine.kt line ~575
        // & ~787), jadi definisi ini tahan restart dan mencakup hasil worker
        // maupun refill manual/autorun.
        refillOk = wallets.count { w ->
            w.faucetStatus == "success" && states[w.address]?.success == true
        }
    }

    // ---------- Turunan tampilan ----------
    val busy = manual.busyKind != null
    // Sesi aktif = worker faucet jalan + pemantau miner jalan + autorun jalan.
    val sessionsActive = listOf(
        status == FaucetEngine.Status.RUNNING,
        watch.running,
        autorun.running,
    ).count { it }
    // v1.14.3: "Butuh Recovery" = entri jurnal belanja yang butuh tindak
    // lanjut (failed | needs_review | submitted stale > 10 menit) —
    // definisi PERSIS SpendJournal.loadNeedsAttention / RecoveryEngine
    // phaseRecovery "needsAttention", dihitung dari StateFlow jurnal yang
    // sudah di-load startup (persisten spend_journal.json). nowMs ikut
    // resumeTick supaya batas "stale" dievaluasi ulang saat user balik.
    val nowMs = remember(resumeTick) { mutableStateOf(System.currentTimeMillis()) }
    val needsRecovery = spendEntries.count { e ->
        e.status == "failed" ||
            e.status == "needs_review" ||
            (e.status == "submitted" && nowMs.value - e.updatedAtMs > 10 * 60 * 1000L)
    }
    // Wallet aktif: mode manual -> wallet terpilih; selected -> jumlah ter-cek;
    // automatic -> semua. Detail: alamat penuh (tanpa take(8)).
    val activeWalletText = when {
        AccountMode.isSelected(cfg) -> "Terpilih ${cfg.selectedWalletAddresses.size}"
        AccountMode.isManual(cfg) ->
            wallets.firstOrNull { it.address == cfg.activeWalletAddress }
                ?.let {
                    "#${it.id} " + (if (density.showRaw) it.address else "${it.address.take(8)}…")
                } ?: "(belum)"
        else -> "Semua (${balances.walletCount})"
    }
    val faucetPct = progress
        ?.takeIf { it.total > 0 }
        ?.let { it.processed.toFloat() / it.total } ?: 0f
    val targetDesc = when {
        AccountMode.isSelected(cfg) ->
            if (cfg.selectedWalletAddresses.isEmpty()) "belum ada wallet ter-cek"
            else "${cfg.selectedWalletAddresses.size} wallet terpilih"
        AccountMode.isManual(cfg) ->
            wallets.firstOrNull { it.address == cfg.activeWalletAddress }
                ?.let {
                    "#${it.id} " + (if (density.showRaw) it.address else "${it.address.take(8)}…")
                } ?: "wallet aktif belum dipilih"
        else -> "semua wallet eligible"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---------- Header ----------
        item {
            // Minimalis: subjudul header disembunyikan.
            FlopHeaderBar(
                "Dashboard",
                if (density.isCompact) null else "Ringkasan status, saldo, dan aksi cepat",
            )
        }

        // ---------- Grid StatCard v1.14.3 ----------
        // Susunan: baris utama 2 kolom (saldo + voucher, ikon sama tinggi),
        // lalu baris 3 kolom (wallet bersaldo / refill sukses / butuh
        // recovery), lalu baris 3 kolom pendamping (klaim hari ini / sesi
        // aktif / wallet aktif) — semua Row+weight, tidak ada lebar fixed,
        // teks pendek per kartu supaya tetap terbaca di layar sempit.
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // v1.17: voucher ditampilkan dari vouchersFlow (reactive,
                // poll mtime engine); voucherTotal hasil LaunchedEffect
                // dipakai bila flow belum tick (awal screen sebelum poll).
                val voucherShown =
                    if (vouchersFlow.updatedAt > 0) vouchersFlow.totalVoucherFlop else voucherTotal
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatCard(
                        "Saldo Total",
                        // v1.17: formatFlopShort — presisi adaptif (2/4/6/8
                        // desimal menurut besaran) supaya nilai kecil tetap
                        // terbaca; density DETAIL tetap 8 desimal penuh.
                        if (density.showRaw) "%.8f FLOP".format(balances.totalFlop)
                        else formatFlopShort(balances.totalFlop) + " FLOP",
                        Modifier.weight(1f), icon = Icons.Filled.Bolt,
                    )
                    StatCard(
                        // v1.17: nilai voucher voucherShown (reactive di atas);
                        // formatFlopShort = presisi adaptif supaya nilai kecil
                        // tetap terbaca; DETAIL tetap 8 desimal penuh.
                        "Voucher",
                        if (density.showRaw) "%.8f FLOP".format(voucherShown)
                        else formatFlopShort(voucherShown) + " FLOP",
                        Modifier.weight(1f), icon = Icons.Filled.Paid,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatCard(
                        // v1.14.3: wallet dengan flop > 0 (balances.json —
                        // dihitung FlopEngine.refreshBalanceSummary).
                        "Wallet Bersaldo", "${balances.walletsWithFlop}",
                        Modifier.weight(1f), icon = Icons.Filled.AccountBalanceWallet,
                    )
                    StatCard(
                        // v1.14.3: wallet klaim faucet/refill sukses persisten
                        // (wallets.json faucetStatus + state.json success).
                        "Refill Sukses", "$refillOk",
                        Modifier.weight(1f), icon = Icons.Filled.CheckCircle,
                    )
                    StatCard(
                        // v1.14.3: entri jurnal belanja yang butuh perhatian
                        // (failed | needs_review | submitted stale) — aksen
                        // error agar masalah terlihat tanpa harus buka pane.
                        "Butuh Recovery", "$needsRecovery",
                        Modifier.weight(1f), icon = Icons.Filled.Refresh,
                        accent = if (needsRecovery > 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary,
                    )
                }
                // Minimalis: baris statistik pendamping disembunyikan —
                // status utama (saldo/voucher/refill/recovery) tetap tampil.
                if (!density.isCompact) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatCard(
                            "Klaim Hari Ini", "$claimsToday",
                            Modifier.weight(1f), icon = Icons.Filled.WaterDrop,
                        )
                        StatCard(
                            "Sesi Aktif", "$sessionsActive",
                            Modifier.weight(1f), icon = Icons.Filled.HealthAndSafety,
                        )
                        StatCard(
                            // Detail: activeWalletText memuat alamat penuh.
                            "Wallet Aktif", activeWalletText,
                            Modifier.weight(1f), icon = Icons.Filled.Groups,
                        )
                    }
                }
                // v1.14.3: "diperbarui HH:mm" kecil di bawah saldo —
                // updatedAt dari balanceFlow (mtime poll engine), jujur
                // menunjukkan kapan saldo terakhir benar-benar dibaca ulang.
                // v1.17.2: dua state jujur ditambahkan — (1) belum ada data,
                // (2) sebagian/semua cek gagal (failedCount) supaya "0.00"
                // tidak lagi tampak seperti saldo valid.
                if (balances.updatedAt > 0 && balances.failedCount == 0) {
                    MonoText(
                        "saldo diperbarui " + msToClock(balances.updatedAt),
                        maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (balances.failedCount > 0) {
                    MonoText(
                        "cek saldo gagal utk ${balances.failedCount} wallet" +
                            (if (balances.updatedAt > 0) " · terakhir " + msToClock(balances.updatedAt) else "") +
                            " — cek koneksi/RPC",
                        maxLines = 2,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    MonoText(
                        "saldo belum ada data (tekan Refresh Saldo)",
                        maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // ---------- Banner status global (semua dari state nyata) ----------
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusBanner(
                    when (status) {
                        FaucetEngine.Status.RUNNING -> BannerKind.SUCCESS
                        FaucetEngine.Status.PAUSED, FaucetEngine.Status.STOPPING -> BannerKind.WARN
                        else -> BannerKind.INFO
                    },
                    when (status) {
                        FaucetEngine.Status.RUNNING ->
                            "Worker berjalan — progres ${progress?.processed ?: 0}/${progress?.total ?: 0} (cycle ${progress?.cycle ?: 1})"
                        FaucetEngine.Status.PAUSED -> "Worker dijeda. Buka tab Worker untuk resume."
                        FaucetEngine.Status.STOPPING -> "Worker sedang berhenti (checkpoint disimpan)…"
                        else -> "Worker idle. Buka tab Worker untuk mulai klaim faucet."
                    },
                )
                StatusBanner(
                    when {
                        autorun.running && !autorun.waitingForWallet -> BannerKind.SUCCESS
                        cfg.autorun -> BannerKind.WARN
                        else -> BannerKind.INFO
                    },
                    when {
                        autorun.waitingForWallet -> "Autorun menunggu wallet eligible…"
                        autorun.running ->
                            "Autorun aktif — siklus #${autorun.cycle} " +
                                "(faucet:+${autorun.actionsDone.faucetOk} " +
                                "spend:+${autorun.actionsDone.spendOk} " +
                                "refill:+${autorun.actionsDone.refillOk})"
                        cfg.autorun -> "Autorun aktif di setting tapi loop belum berjalan."
                        else -> "Autorun nonaktif — gunakan aksi manual di bawah."
                    },
                )
                if (autorun.running || cfg.autorun) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (autorun.running) {
                            androidx.compose.material3.OutlinedButton(onClick = {
                                app.autorun.stop()
                            }) { Text("Stop Autorun", style = MaterialTheme.typography.labelMedium) }
                        } else {
                            androidx.compose.material3.OutlinedButton(onClick = {
                                scope.launch { app.autorun.start() }
                            }) { Text("Mulai Autorun", style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                }
                // v1.17.3: indikator PROXY hidup/mati — tampil hanya bila proxy
                // aktif (global ON). Data dari proxyHealth flow (v1.17.4):
                // reaktif + dihitung di scope engine, bukan I/O di composition.
                if (cfg.useProxy && proxyHealth.enabled) {
                    val total = proxyHealth.total
                    val dead = proxyHealth.dead
                    val alive = proxyHealth.alive
                    StatusBanner(
                        when {
                            total == 0 -> BannerKind.WARN
                            alive == 0 -> BannerKind.ERROR
                            else -> BannerKind.SUCCESS
                        },
                        when {
                            total == 0 ->
                                "Proxy ON tapi daftar kosong — isi di Pengaturan → Proxy " +
                                    "(${proxyHealth.labels})"
                            else ->
                                "Proxy aktif — hidup $alive / mati $dead dari $total " +
                                    "(${proxyHealth.labels})" +
                                    if (dead > 0) " · proxy mati diblokir 5 menit lalu dirotasi" else ""
                        },
                    )
                }
                if (cfg.ipGuardEnabled) {
                    StatusBanner(
                        BannerKind.INFO,
                        "IP-Guard aktif — IP saat ini: ${guard.currentIp ?: "belum diketahui"}",
                    )
                }
                guard.lastBlockedReason?.let { reason ->
                    StatusBanner(BannerKind.WARN, "IP-Guard: $reason")
                }
                if (cfg.airplaneEnabled) {
                    StatusBanner(
                        when {
                            airplane.rotating -> BannerKind.WARN
                            airplane.waitingManual || airplane.manualInstruction != null -> BannerKind.WARN
                            else -> BannerKind.INFO
                        },
                        when {
                            airplane.rotating ->
                                "Rotasi IP (Mode Pesawat) sedang berjalan — metode ${airplane.method}"
                            airplane.manualInstruction?.isNotBlank() == true -> airplane.manualInstruction
                            airplane.waitingManual -> "Menunggu Mode Pesawat dinyalakan manual…"
                            else -> "Rotasi pesawat siap (metode ${cfg.airplaneMethod})."
                        },
                    )
                }
            }
        }

        // ---------- Aksi cepat (fitur manual v1.3.0 dipertahankan) ----------
        item {
            SectionCard("Aksi Cepat") {
                // Minimalis: teks penjelas cara pakai disembunyikan.
                if (!density.isCompact) {
                    MonoText(
                        "Klaim faucet, kirim/transfer FLOP, beli sesi agent (belanja miner), " +
                            "refill, dan refresh saldo — target mengikuti mode akun. " +
                            "Saldo minimum wallet (${cfg.minimumSaldoWallet} FLOP) " +
                            "tidak ikut dikirim/dibelanjakan.",
                        maxLines = 2,
                    )
                }
                FlopListRow(
                    leading = Icons.Filled.WaterDrop,
                    title = "Klaim Faucet",
                    subtitle = if (density.isCompact) null else "Klaim faucet — $targetDesc",
                    trailing = {
                        if (manual.busyKind == "faucet") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = { if (!busy) scope.launch(Dispatchers.IO) { engine.manualOps.requestFaucet() } },
                )
                // v1.17.5: "Belanja Manual" diganti "Kirim / Transfer FLOP" —
                // istilah BELANJA khusus untuk membeli sesi agent dari miner
                // (agent spend); kirim antar wallet = transfer, bukan belanja.
                FlopListRow(
                    leading = Icons.Filled.Send,
                    title = "Kirim / Transfer FLOP",
                    subtitle = if (density.isCompact) null
                    else "Kirim FLOP dari wallet ke alamat lain (bukan belanja miner)",
                    trailing = {
                        if (manual.busyKind == "spend") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = {
                        if (!busy) {
                            spendFrom = if (AccountMode.isManual(cfg)) cfg.activeWalletAddress else ""
                            if (wallets.none { it.address == spendFrom }) {
                                spendFrom = wallets.firstOrNull()?.address ?: ""
                            }
                            // v1.12: isi dari setting (bukan hardcode 0.5).
                            spendAmount = cfg.agentMinFlop.toString()
                            spendDest = "" // v1.12: reset tujuan lama.
                            spendError = null
                            showSpendDialog = true
                        }
                    },
                )
                FlopListRow(
                    leading = Icons.Filled.Refresh,
                    title = "Refill",
                    subtitle = if (density.isCompact) null else "Isi ulang saldo wallet dengan klaim faucet",
                    trailing = {
                        if (manual.busyKind == "refill") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = { if (!busy) scope.launch(Dispatchers.IO) { engine.manualOps.refill() } },
                )
                FlopListRow(
                    leading = Icons.Filled.Paid,
                    title = "Refresh Saldo",
                    subtitle = if (density.isCompact) null else "Cek ulang saldo live semua wallet",
                    trailing = {
                        if (manual.busyKind == "balances") {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    onClick = { if (!busy) scope.launch(Dispatchers.IO) { engine.manualOps.refreshBalances() } },
                )
                if (busy) {
                    // Detail: alamat wallet yang diproses ditampilkan penuh.
                    val busyAddr = manual.busyAddress
                        ?.let { if (density.showRaw) " ($it)" else " (${it.take(10)}…)" } ?: ""
                    MonoText(
                        "Sedang berjalan: ${opLabel(manual.busyKind)}$busyAddr…",
                        maxLines = if (density.showRaw) Int.MAX_VALUE else 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { engine.manualOps.requestStop() },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                        ),
                    ) { Text("Stop ${opLabel(manual.busyKind)}") }
                }
                manual.last?.let { r ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (r.ok) Icons.Filled.CheckCircle else Icons.Filled.Error,
                            contentDescription = if (r.ok) "Sukses" else "Gagal",
                            tint = if (r.ok) Color(0xFF22C55E) else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            // Detail: pesan hasil penuh tanpa dipotong maxLines.
                            MonoText(r.message, maxLines = if (density.showRaw) Int.MAX_VALUE else 2)
                            // Detail: timestamp epoch mentah dari state (tanpa fetch baru).
                            if (density.showRaw) {
                                MonoText(
                                    "at: ${r.atMs}",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // Minimalis: baris tx hash sekunder disembunyikan.
                            if (!density.isCompact) {
                                r.txHash?.let { tx ->
                                    MonoText(
                                        "tx: $tx",
                                        // Detail: hash tx penuh, wrap bebas baris.
                                        maxLines = if (density.showRaw) Int.MAX_VALUE else 1,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            // Detail: rincian per-target dari state (mis. status faucet
                            // tiap wallet) bila tersedia.
                            if (density.showRaw && r.detail.isNotBlank()) {
                                MonoText(
                                    r.detail,
                                    maxLines = 12,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ---------- Kesehatan: pintasan ke pane v1.4.0 ----------
        item {
            SectionCard("Kesehatan") {
                FlopListRow(
                    leading = Icons.Filled.HealthAndSafety,
                    // v1.17.5: jurnal/recovery = pemulihan TRANSFER (kirim FLOP),
                    // bukan belanja sesi agent — istilah dibedakan.
                    title = "Pemulihan Transfer",
                    subtitle = if (density.isCompact) null
                    else "Klasifikasi SPEND_REQUIRED & langkah pemulihan wallet",
                    onClick = { onOpenPane("recovery") },
                )
                FlopListRow(
                    leading = Icons.Filled.Lan,
                    title = "Gateway Otomatis",
                    subtitle = if (density.isCompact) null
                    else "Rotasi IP, proxy, dan gateway faucet otomatis",
                    onClick = { onOpenPane("gateway") },
                )
                FlopListRow(
                    leading = Icons.Filled.VerifiedUser,
                    title = "Perizinan",
                    subtitle = if (density.isCompact) null
                    else "Status izin Android (notifikasi, storage, battery)",
                    onClick = { onOpenPane("permissions") },
                )
                FlopListRow(
                    leading = Icons.Filled.Groups,
                    title = "Partisipan",
                    subtitle = if (density.isCompact) null
                    else "Kelayakan & aktivitas semua wallet airdrop",
                    onClick = { onOpenPane(PANE_PARTICIPANTS) },
                )
            }
        }

        // ---------- Ringkasan proses (v1.5.4 — pemilihan wallet pindah ke
        // tab Wallets; Dashboard hanya menampilkan STATUS, bukan kontrol) ----------
        item {
            SectionCard("Proses Berjalan") {
                // Minimalis: teks penjelas (hint) disembunyikan.
                if (!density.isCompact) {
                    MonoText(
                        "Wallet yang diproses diatur di tab Wallets " +
                            "(${AccountMode.labelOf(cfg.accountMode)}: $targetDesc).",
                        maxLines = 2,
                    )
                }
                FlopListRow(
                    leading = Icons.Filled.Paid,
                    title = "Worker Faucet",
                    subtitle = "status=${status.name} • progres ${progress?.processed ?: 0}/" +
                        "${progress?.total ?: 0} • cycle ${progress?.cycle ?: 1}",
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FlopBadge(status.name, ok = status == FaucetEngine.Status.RUNNING)
                        }
                    },
                )
                FlopListRow(
                    leading = Icons.Filled.CheckCircle,
                    title = "Pemantau Miner",
                    subtitle = "${watch.freeCount} kosong dari ${watch.miners.size} miner • " +
                        "auto-spend ${watch.autoSpendOkCount}/${watch.autoSpendCount}",
                    trailing = {
                        FlopBadge("${watch.freeCount} kosong", ok = watch.freeCount > 0)
                    },
                )
                // Progres klaim worker batch ini (FlopProgress menerima 0..1).
                FlopProgress(faucetPct)
            }
        }

        // ---------- Tugas: toggle enable/disable + status berjalan (v1.15) ----------
        item {
            SectionCard("Tugas") {
                if (!density.isCompact) {
                    MonoText(
                        "ON = tugas dikerjakan (tombol manual, worker, autorun, AI). " +
                            "OFF = dilewati di semua jalur eksekusi.",
                        maxLines = 2,
                    )
                }
                val busyKind = manual.busyKind
                // Ringkasan "apa saja yang aktif dikerjakan" saat ini.
                MonoText(
                    if (busyKind == null) "Sedang dikerjakan: tidak ada"
                    else "Sedang dikerjakan: ${runningLabel(busyKind)}" +
                        (taskProg?.statusLine?.takeIf { taskProg?.running == true }?.let { " — $it" } ?: ""),
                    maxLines = 2,
                )
                TaskGateRow(
                    icon = Icons.Filled.WaterDrop,
                    title = "Request Faucet",
                    subtitle = "Klaim faucet harian (manual, worker, autorun, AI)",
                    checked = cfg.taskFaucetEnabled,
                    running = busyKind == "faucet",
                    onToggle = { v -> scope.launch { engine.settings.setTaskFaucetEnabled(v) } },
                )
                TaskGateRow(
                    icon = Icons.Filled.ShoppingCart,
                    title = "Belanja Miner",
                    // v1.17.5: subtitle menegaskan belanja = membeli sesi agent
                    // dari miner (bukan kirim/transfer antar wallet).
                    subtitle = "Beli sesi agent dari miner — starter, auto-spend " +
                        "(belanja beruntun), AI buy",
                    checked = cfg.taskSpendEnabled,
                    // v1.17.5: badge BERJALAN hanya untuk sesi agent — kirim/
                    // transfer FLOP (busyKind "spend") bukan bagian toggle ini.
                    running = busyKind == "agent_session",
                    onToggle = { v -> scope.launch { engine.settings.setTaskSpendEnabled(v) } },
                )
                TaskGateRow(
                    icon = Icons.Filled.Refresh,
                    title = "Refill",
                    subtitle = "Klaim ulang saat saldo rendah (manual, worker, autorun, AI)",
                    checked = cfg.taskRefillEnabled,
                    running = busyKind == "refill",
                    onToggle = { v -> scope.launch { engine.settings.setTaskRefillEnabled(v) } },
                )
                TaskGateRow(
                    icon = Icons.Filled.HealthAndSafety,
                    title = "Recovery",
                    // v1.17.5: jurnal = jurnal transfer (kirim FLOP).
                    subtitle = "Pulihkan entri jurnal transfer yang perlu perhatian",
                    checked = cfg.taskRecoveryEnabled,
                    running = busyKind == "recovery",
                    onToggle = { v -> scope.launch { engine.settings.setTaskRecoveryEnabled(v) } },
                )
                TaskGateRow(
                    icon = Icons.Filled.VerifiedUser,
                    title = "Cek Voucher",
                    subtitle = "Batch cek voucher semua wallet",
                    checked = cfg.taskVoucherEnabled,
                    running = busyKind == "voucher",
                    onToggle = { v -> scope.launch { engine.settings.setTaskVoucherEnabled(v) } },
                )
                TaskGateRow(
                    icon = Icons.Filled.AccountBalanceWallet,
                    title = "Cek Saldo",
                    subtitle = "Batch refresh saldo semua wallet",
                    checked = cfg.taskBalanceCheckEnabled,
                    running = busyKind == "balances",
                    onToggle = { v -> scope.launch { engine.settings.setTaskBalanceCheckEnabled(v) } },
                )
            }
        }

        // ---------- Aktivitas terakhir (fitur v1.3.0 — dipertahankan) ----------
        // v1.17.2: tiap baris log clickable — membuka LogDetailActivity dengan
        // pesan lengkap (keluhan: "pesan di logs terlalu panjang" → klik utk
        // tampil new activity dengan pesan lengkapnya).
        item {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            SectionCard("Aktivitas Terakhir") {
                // v1.17.3: info singkat cara pakai — klik baris = detail pesan
                // lengkap di LogDetailActivity (fitur v1.17.2).
                if (!density.isCompact) {
                    MonoText(
                        "Klik baris untuk membuka pesan lengkap.",
                        maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (logs.isEmpty()) {
                    MonoText("Belum ada log.", maxLines = 2)
                } else {
                    logs.takeLast(12).reversed().forEach { e ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp)
                                .clickable {
                                    ctx.startActivity(
                                        android.content.Intent(
                                            ctx,
                                            com.flop.airdrop.ui.LogDetailActivity::class.java,
                                        )
                                            .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_MESSAGE, e.message)
                                            .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_TIME_TEXT, e.timeText)
                                            .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_TAG, e.tag.name)
                                            .putExtra(com.flop.airdrop.ui.LogDetailActivity.EXTRA_LINE, e.line)
                                    )
                                },
                        ) {
                            // Minimalis: metadata waktu/tag per baris disembunyikan,
                            // hanya pesan utama yang tampil.
                            if (!density.isCompact) {
                                MonoText("[${e.timeText}] ", modifier = Modifier.padding(end = 4.dp))
                                MonoText(
                                    "[${e.tag.name}] ",
                                    color = logTagColor(e.tag),
                                    modifier = Modifier.padding(end = 4.dp),
                                )
                            }
                            // Detail: pesan log penuh tanpa dipotong 2 baris.
                            MonoText(e.message, maxLines = if (density.showRaw) Int.MAX_VALUE else 2)
                        }
                    }
                }
            }
        }
    }

    if (showSpendDialog) {
        SpendFlopDialog(
            wallets = wallets,
            from = spendFrom,
            onFromChange = { spendFrom = it },
            dest = spendDest,
            onDestChange = { spendDest = it },
            amount = spendAmount,
            onAmountChange = { spendAmount = it },
            error = spendError,
            onDismiss = { showSpendDialog = false },
            onSend = {
                val dest = spendDest.trim()
                val amt = spendAmount.replace(',', '.').toDoubleOrNull()
                spendError = when {
                    dest.isEmpty() -> "Alamat tujuan tidak boleh kosong"
                    amt == null || amt <= 0.0 -> "Jumlah FLOP harus berupa angka lebih dari 0"
                    else -> null
                }
                if (spendError == null && amt != null) {
                    showSpendDialog = false
                    scope.launch(Dispatchers.IO) {
                        engine.manualOps.spendFlop(
                            address = spendFrom.ifBlank { null },
                            destAddress = dest,
                            amountFlop = amt,
                        )
                    }
                }
            },
        )
    }
}

/**
 * Dialog "Kirim / Transfer FLOP" (v1.17.5, sebelumnya keliru berjudul
 * "Belanja FLOP"): pilih wallet sumber, alamat tujuan, jumlah FLOP.
 * BUKAN belanja — belanja = membeli sesi agent dari miner.
 */
@Composable
private fun SpendFlopDialog(
    wallets: List<Wallet>,
    from: String,
    onFromChange: (String) -> Unit,
    dest: String,
    onDestChange: (String) -> Unit,
    amount: String,
    onAmountChange: (String) -> Unit,
    error: String?,
    onDismiss: () -> Unit,
    onSend: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val selected = wallets.firstOrNull { it.address == from }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Kirim / Transfer FLOP") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MonoText(
                    "Kirim FLOP dari wallet ke alamat lain. " +
                        "Untuk membelanjakan FLOP ke miner, gunakan Belanja Miner " +
                        "(sesi agent).",
                    maxLines = 3,
                )
                if (wallets.isEmpty()) {
                    MonoText(
                        "Tidak ada wallet — buat dulu di tab Wallets.",
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                    )
                } else {
                    ExposedDropdownMenuBox(
                        expanded = menuOpen,
                        onExpandedChange = { menuOpen = it },
                    ) {
                        OutlinedTextField(
                            value = selected?.let { "#${it.id} ${it.address}" } ?: "",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Wallet sumber") },
                            trailingIcon = {
                                Icon(Icons.Filled.ArrowDropDown, contentDescription = "Pilih wallet")
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
                        )
                        ExposedDropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            wallets.forEach { w ->
                                DropdownMenuItem(
                                    text = { MonoText("#${w.id} ${w.address}") },
                                    onClick = {
                                        menuOpen = false
                                        onFromChange(w.address)
                                    },
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = dest,
                    onValueChange = onDestChange,
                    label = { Text("Alamat tujuan") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = amount,
                    onValueChange = onAmountChange,
                    label = { Text("Jumlah FLOP") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    MonoText(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onSend) { Text("Kirim") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal") }
        },
    )
}

/**
 * Label Indonesia untuk kind operasi manual (faucet/spend/refill/balances).
 * v1.17.5: kind "spend" = kirim/transfer FLOP antar wallet (bukan belanja) —
 * label tidak boleh memakai kata "Belanja".
 */
private fun opLabel(kind: String?): String = when (kind) {
    "faucet" -> "Request Faucet"
    "spend" -> "Kirim / Transfer FLOP"
    "refill" -> "Refill"
    "balances" -> "Refresh Saldo"
    else -> "Aksi"
}

/**
 * v1.15: label ringkas untuk busyKind di kartu Tugas.
 * v1.17.5: "spend" (kirim/transfer antar wallet) DIPISAH dari
 * "agent_session" (beli sesi agent = Belanja Miner) — dulu keduanya
 * sama-sama dilabel "Belanja Miner" padahal beda operasi.
 */
private fun runningLabel(kind: String): String = when (kind) {
    "faucet" -> "Request Faucet"
    "spend" -> "Kirim / Transfer FLOP"
    "agent_session" -> "Belanja Miner"
    "refill" -> "Refill"
    "recovery" -> "Recovery"
    "voucher" -> "Cek Voucher"
    "balances" -> "Cek Saldo"
    else -> kind
}

/** v1.15: baris toggle tugas di kartu "Tugas" Dashboard — switch ON/OFF +
 *  badge BERJALAN bila task jenis ini sedang dieksekusi. */
@Composable
private fun TaskGateRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    running: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                if (running) {
                    FlopBadge("BERJALAN", ok = true)
                }
            }
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onToggle)
    }
}

/** Parse ISO instant -> tanggal lokal; null bila format tidak dikenal. */
private fun isoToLocalDate(iso: String?): String? = try {
    iso?.let { Instant.parse(it).atZone(ZoneId.systemDefault()).toLocalDate().toString() }
} catch (e: Exception) {
    null
}

/** v1.14.3: epoch-ms -> jamlokal HH:mm (tampilan "diperbarui HH:mm"). */
private fun msToClock(ms: Long): String = try {
    DateTimeFormatter.ofPattern("HH:mm").format(
        Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()),
    )
} catch (e: Exception) {
    "-"
}
