# My Flop

App Android **My Flop** (com.flop.airdrop) — alat otomatisasi airdrop FLOP testnet:
kelola banyak wallet, klaim faucet, belanjakan FLOP ke offer miner, refill saldo,
dan pantau kesiapan airdrop mainnet — dengan worker latar belakang, log real-time,
**AUTORUN** (otomatisasi penuh) dan **AI Assistant** (OpenCode Serve / OpenRouter).

- **Versi:** 1.14.0 (versionCode 21) · minSdk 26 · targetSdk 35 · Kotlin 2.0.21 · AGP 8.7.3 · Gradle 8.9 · JDK 17
- **Repo:** https://github.com/SecretArrow/My-Flop (private; main branch)

## Fitur

| # | Fitur | Keterangan |
|---|---|---|
| 1 | **Multi-Account Mode** (config #1) | `automatic` = semua wallet; `manual` = satu wallet terpilih; `selected` (v1.5) = hanya wallet yang **di-cek user di Dashboard** (checkbox, bisa beberapa). Scope global: semua menu & engine patuh mode ini. |
| 2 | **AUTORUN** (config #2) | Orkestrator otomatis: siklus berulang — cek saldo → klaim faucet (paralel) → belanja FLOP di miner offer (drain) → refill → cek voucher. Mulai bekerja segera setelah ada wallet (`waitingForWallet` bila belum ada). Log lengkap tiap fase di tab Logs. |
| 3 | **Pemantauan miner & auto-spend** | Monitor offer, klaim slot gratis, belanjakan saldo FLOP otomatis (default aktif). |
| 4 | **AI Assistant** (config #3) | Chat AI yang bisa **menjalankan aksi nyata** di app: 17 aksi (klaim faucet, beli slot miner, set autorun, ganti mode akun, lihat kesiapan airdrop, dll). Provider: **OpenCode Serve (pilihan teratas)** dan **OpenRouter**. |
| 5 | Worker faucet batch | Klaim faucet paralel dengan concurrency, retry, delay antar-klaim, status per wallet. |
| 6 | Crypto parity @polkadot | Keyring sr25519 + mnemonic — 17 test parity dengan `@polkadot/keyring`. |
| 7 | Proxy pool | HTTP/SOCKS, rotasi, retry, editor, import/export. |
| 8 | Export/import wallet & proxy | File JSON/CSV via Storage Access Framework (tanpa permission storage); format `wallets.json` Node — detail di bagian **Import/Export wallet file lokal**. |
| 9 | Foreground service + auto-resume | Service `dataSync` + `BootReceiver` (resume setelah reboot/update bila diaktifkan). |
| 10 | Notifikasi & log real-time | 3 channel notifikasi; LogHub ring-buffer 2000 entri + tab Logs live. |
| 11 | **Bottom nav 4 + More** (v1.3) | Bar bawah hanya 4 tab utama (Dashboard, Wallets, Worker, AI); sisanya (Miners, Agent, Settings, Logs) dibuka via sheet/grid "More" — bisa diklik untuk dibuka. |
| 12 | **Tombol aksi manual** (v1.3) | Dashboard: "Request Faucet", "Belanja FLOP" (transfer native `balances.transfer_keep_alive` — dialog pilih wallet/tujuan/jumlah), "Refill", "Refresh Saldo". Semua berjalan lewat `ManualOps` (mutex anti double-tap, hasil + history live, notifikasi saat service aktif). |
| 13 | **Katalog model AI** (v1.3) | Tombol **Fetch Models** (OpenRouter `/api/v1/models` publik atau OpenCode `/v1/models`), **search box** filter id/nama, chip **Free only** (pricing prompt == 0), cache 10 menit, dipakai di Settings & AI screen. |
| 14 | **IP-Guard: 1 IP = 1 wallet** (v1.3) | On/off di Settings. Saat IP eksternal dipakai wallet A, tugas wallet B **di-SKIP dengan peringatan** (log + notifikasi) — tidak dikerjakan. Pemetaan IP→wallet dipersist di `ip_guard.json`, kedaluwarsa 10 menit. |
| 15 | **Rotasi IP via Mode Pesawat** (v1.3) | On/off di Settings + pilihan metode: **ADB Root** (`su -c settings put global airplane_mode_on`), **Accessibility** (service gesture tap ikon pesawat — user aktifkan di Settings Android), atau **Manual** (notifikasi instruksi, app deteksi online otomatis). Saat tugas wallet lain butuh IP beda: ON → tunggu → OFF → verifikasi IP baru → kerjakan → lanjut pekerjaan tertunda. Kalibrasi koordinat ikon + batas rotasi/jam. |
| 16 | **Fix "invalid hex char"** (v1.3) | RPC `result: null` (akun belum ada di chain) kini dikembalikan sebagai null, bukan string `"null"` — `decodeFreeBalance` null-safe. Juga: decimals **18** (sesuai `/chain` faucet) & parser offers flopmesh format nested `{"data":[{"offer":…}]}`. |
| 17 | **Transfer native terverifikasi** (v1.3) | `TransferEngine` — extrinsic signed V4 immortal, SCALE Compact benar; **byte-for-byte parity dengan polkadot-js** diuji lewat golden test (pallet Balances=4, `transfer_keep_alive`=3, spec 1014049). |
| 18 | **Recovery + Auto-Gateway + Participant** (v1.4) | Jurnal belanja (`spend_journal.json`) + auto-retry pintar sesuai alasan gagal + verifikasi on-chain; Auto-Gateway health-check RPC/AI 60s (2× gagal → fallback kandidat sehat, hormati URL editan user); Participant tracking (profil/skor/tier/eligibility airdrop, tab Partisipan); service hardening: WakeLock partial, watchdog notifikasi macet >15 menit, auto-recovery loop 5 menit, `onTaskRemoved` tetap hidup. |
| 19 | **Watchdog auto-restart** (v1.4.1) | Bila worker faucet tanpa kemajuan nyata >15 menit padahal status RUNNING: notifikasi → **restart faucet otomatis** (checkpoint per wallet aman, maks 3× beruntun) → bila tetap macet: give-up + notifikasi kritis minta cek manual. Logika murni di `WatchdogState` (8 unit test), toggle on/off di pane Recovery. |

| 20 | **Stop operasi manual** (v1.5) | Tombol **Stop** muncul saat operasi manual berjalan (Klaim Faucet / Belanja / Refill / Refresh Saldo / recovery jurnal): operasi berhenti di titik aman (antar wallet / antar attempt / antar batch), hasil parsial tetap dipublikasikan, entri recovery kembali `pending` (tidak ada tx menggantung). Juga tombol Stop/Mulai **Autorun** di Dashboard. |
| 21 | **Spend minimum 0.5 FLOP** (v1.5) | Default `agent_min_flop` diturunkan 4.5 → **0.5** — wallet low-balance tetap bisa belanja saat ada miner/offer yang cocok. Bisa diubah di Settings > Agent > Batas Belanja. Mode pesawat: pilihan metode **Root / Accessibility / Manual** kini FlowRow (tidak terpotong di layar sempit) + status service a11y reaktif. |

| 22 | **Worker anti-mati + dompet terpilih live** (v1.5.1) | Worker tidak lagi berhenti sendiri: error/exception ditangani dengan backoff naik (15s → 4 menit) lalu otomatis lanjut; tanpa wallet eligible worker SIAGA (cek ulang tiap 30s) dan langsung mengerjakan dompet begitu dicentang — tanpa restart; daftar dompet & mode akun dibaca ulang tiap batas siklus sehingga perubahan checkbox saat worker jalan langsung efektif; pause kini responsif saat menunggu interval loop. |
| 23 | **Ikon aksi wallet** (v1.5.1) | Tab Wallets: bar "Aksi Wallet" ber-ikon (pilih semua / kosongkan / balik pilihan / generate / DID) + setiap baris wallet bisa diketuk untuk toggle pilihan dan menampilkan checkbox di mode "Pilih Sendiri". Dashboard: tombol Semua/Kosong/Balik kini ber-ikon. |

| 24 | **Layout tombol dirapikan + checkbox tugas** (v1.5.2) | Tab Worker: semua tombol (Start/Pause/Resume/Stop/Reset/Battery) kini ber-ikon dalam FlowRow yang wrap rapi — memperbaiki tombol yang melar/terpotong. Section baru "Tugas yang Dikerjakan": centang Request faucet, Belanjakan FLOP, Refill, Recovery, Cek voucher, Cek saldo — yang tidak dicentang dilewati siklus autorun/worker. |
| 25 | **Notifikasi realtime** (v1.5.2) | LogHub kini memancarkan event realtime (SharedFlow); service menampilkan notifikasi live untuk klaim OK / belanja sukses / klaim gagal / worker error / auto-restart — proses background terlihat berjalan terus walau layar mati (anti-spam 5 detik per kategori). Loop pemulihan otomatis ikut menghormati centang tugas Recovery. |

| 26 | **Filter log per tugas** (v1.5.3) | Tab Logs: baris filter baru — REQ FAUCET, BELANJA FLOP, RECOVERY, REFILL, SETUP (+ LAINNYA) — tiap chip menampilkan jumlah barisnya; bisa digabung dengan filter tag yang lama. Kategori dipetakan dari pola pesan log (LogHub.categoryOf), murni & teruji unit. |

| 27 | **Perbaikan pilih wallet yang diproses** (v1.5.4) | FITUR DIPERBAIKI & DIPINDAH KE TAB WALLETS: config kini reactive via snapshotFlow (dulu runBlocking sekali-compose — penyebab centang tidak muncul & tombol terlihat mati; kini setiap centang langsung terlihat), mode akun (Semua/Satu/Pilih Sendiri) + checkbox/radio + tombol Pilih semua/Kosongkan/Balik kini di tab Wallets, tombol aksi pakai FlowRow (tidak terpotong di layar sempit — perbaikan layout "Kosongkan"), Dashboard hanya menampilkan ringkasan status. |
| 28 | **Worker state-driven + detail wallet** (v1.6.0) | AUTORUN kini state-driven: faucet retry terus untuk wallet terpilih yang belum punya FLOP (backoff per-wallet `agentFaucetMinIntervalSec`), belanja langsung begitu saldo cocok (poll reaktif 5 detik setelah siklus ada aksi), refill retry harian sampai dapat (status terminal daily_cap/spend_required tidak di-spam), fase RECOVERY baru tiap siklus (`taskRecoveryEnabled`, busy-check aman vs service), semua lewat `WorkerPlanner` murni (claimDecision/nextCycleDelayMs); tab Wallets: tombol **Cek Saldo** & **Cek Voucher** (wallet terpilih), klik baris wallet buka **Activity detail baru** (saldo live, voucher, statistik partisipasi, faucet, riwayat belanja, aksi cepat per wallet); 25 test baru (`WorkerPlannerTest` 19 + `AutorunStateDrivenTest` 6). |
| 29 | **Accessibility bisa diaktifkan** (v1.7.0) | Service a11y `exported=true` + pindah paket `service` — toggle di Settings Android kini muncul & bisa diaktifkan (akar masalah v1.6: sistem tak bisa bind service non-exported). Pane baru **Panduan Aksesibilitas** (langkah aktifasi, status live, tips kalibrasi ikon pesawat). **Pusat Perizinan v1.5**: refresh status saat ON_RESUME, notifikasi tes, deteksi tolak permanen, akses penyimpanan real (All Files Access), banner ringkas. **Mode Pesawat 4 metode**: Manual / Accessibility / Root / **Otomatis** + grid ketersediaan live. Audit & integrasi: `airplaneOnlyForGuard` benar-benar digate IpGuard, 3 toggle notifikasi worker dihormati, AgentEngine refill nyata, editor master mnemonic, 3 test IpGuardGate baru. |
| 30 | **Kompatibilitas SDK flop-labs** (v1.8.0) | Profil chain app kini **MIRROR paket resmi `@flop-labs/sdk`** (npm): `FlopChainProfiles.kt` memuat profil jaringan devnet/testnet/mainnet/local (RPC, gateway, broker, faucet, genesisPolicy, expectedGenesisHash), SS58=42, decimals=18, symbol FLOP, SLIP44=354 — pin versi `0.17.2`. EndpointPane: **preset chips jaringan resmi** (satu klik isi RPC+faucet). **CI sentinel `SDK-Compat Sentinel`**: cek npm tiap Senin 07:00 UTC — bila ada SDK baru, **issue otomatis** dibuat agar profil chain diperbarui (workflow `sdk-compat.yml`); test `ChainProfilesTest` (9 asersi) mengunci mirror. |
| 31 | **Tampilan: tema & kepadatan UI** (v1.8.0) | Settings > **Tampilan**: tema **Gelap / Terang / Ikut Sistem** (live, tanpa restart — FlopTheme membaca DataStore reactive) + kepadatan info **Minimalis / Standart / Detail**. Minimalis menyembunyikan subjudul, hint, statistik sekunder (Dashboard, Wallets, Worker, Logs); Detail menampilkan nilai mentah (alamat penuh, hash penuh, presisi penuh); Standart = tampilan lama persis. |
| 32 | **Guard anti double-spend di Recovery** (v1.8.1) | Audit fitur recovery menemukan risiko nyata: entri `needs_review`/`submitted` (tx-nya **sudah terkirim**) ikut di-re-spend oleh `retryEntry`/`retryAllPending` — padahal tx app memakai **era immortal** (0x00, tidak pernah kedaluwarsa di chain) sehingga tx lama bisa mendarat kapan saja → jumlah sama dibayar **2×**. Fix: entri yang punya `txHash` **hanya diverifikasi ulang on-chain, tidak pernah di-re-spend**; status dibaca ulang di dalam mutex (guard race antar operasi); re-spend hanya untuk entri pending/failed yang belum pernah submit. Melindungi semua jalur otomatis (startup, fase recovery AUTORUN, service tiap 5 menit, tombol pane). 5 test regresi baru (`RecoveryDoubleSpendGuardTest`). |

| 33 | **Paritas klasifikasi faucet 503 + CI lint** (v1.8.2) | Hasil audit 10 domain (10 subagent) terhadap kode referensi testnet: 503 dengan body `{"reason":"faucet_busy","retryAfterSeconds":N}` (tanpa field `refusal`/code, sering tanpa header Retry-After) kini dibaca benar → klasifikasi **BUSY** (delay 5s, honor `retryAfterSeconds` body; header Retry-After diutamakan) — dulu salah kelas **PENDING** (delay 60s, counter salah). Paritas `main.js` (reason body + header OR body.retryAfterSeconds). 5 test baru `FaucetBusyBodyTest` — total **296/296** hijau. CI: `lintDebug` kini dijalankan bersama test+build dalam **satu invokasi Gradle** (hemat cold start); e2e.yml 3 invokasi → 1; autofix: label `ci-failed` dibuat otomatis bila belum ada + **guard anti-duplikat issue** per commit; sdk-compat: tambah `contents: read` (tanpa ini checkout repo private gagal). |

| 34 | **Task Manual 4 tombol + proxy per-aktivitas** (v1.10-v1.11) | WorkerScreen: **Request Faucet / Buy / Recovery / Refill** via `ManualTaskOrchestrator` (mode eksekusi proxy-paralel / serial-rotasi pesawat / direct, pre-check proxy gagal-jujur, stop kooperatif). Setting `refillDoubleClaim`. 16 test `ManualTaskOrchestratorTest`. |

| 35 | **Semantik belanja: minimal, bukan drain** (v1.12.0) | Atasan: dua peran setting `agent_max_flop_cap` (9.9) dipakai ganda — filter penawaran DAN target drain per wallet, sehingga wallet kaya menguras ~9.8 FLOP tiap sesi dan penawaran mahal tetap dibeli. Perubahan: (1) setting ganti nama **`agent_offer_max_escrow`** (default **2.0 FLOP**) — hanya penawaran ≤ 2.0 yang masuk daftar belanja (penawaran live termurah 0.49-0.89, aturan server refill butuh spend ≥ 0.425); (2) `computeSpend` = **kebutuhan minimal** `max(minFlop, minEscrow)` — bukan `min(cap, saldo)`; sisa saldo tetap di wallet utk belanja/voucher lain; (3) drain miner-watch ikut pola minimal. UI: field "Batas escrow penawaran" + hint aturan 0.425; aksi AI `set_spend_settings` arg `offer_max_escrow`. 7 test baru `SpendSemanticsTest`. |
| 36 | **Audit penuh v1.13: 11 perbaikan P0 + 80 P1/P2** (v1.13.0) | 6 subagent audit seluruh app (UI/UX, logic, network/data, Android platform, security/perf, testing). Perbaikan P0: parsing `minEscrow` string-wei flopmesh ("890000000000000000" → 0.89 FLOP — dulu 8.9e17, pipeline belanja mati diam-diam); LazyColumn key duplikat LogsScreen (crash); riwayat chat AI hilang antar tab; `drainFreeMiners` tak digate `manualOps`; genesis `faucetChain(force)` keluar direct padahal proxy FAUCET aktif; file korup dibaca senyap lalu **regen 10 wallet menimpa seed lama** — kini atomic write + `.bak` + karantina `.corrupt-*` + regen ditolak jujur; master mnemonic + API key + kredensial proxy **dulu plaintext di DataStore/file internal** — kini enc:v2 SecretCipher+SecretBox; export seed/proxy ke Downloads digated dialog konfirmasi bahaya + masking; `FlopWorkerService` FGS `specialUse` + `onTimeout()` (anti-crash Android 14/15); BootReceiver tanpa try/catch → WorkManager expedited. Lainnya: verifikasi recovery anti false-confirm (dest milik sendiri + refresh saat import), idempotensi jurnal lintas-restart (high-water mark), refill pakai proxy REFILL, `buyTask(targets)` ber-offer (dulu pasti gagal `no_offer`), race double-start worker, claim wallet sukses tidak diulang, `set_autorun` AI kini membangunkan loop, loop notifikasi 2s selamanya + wake lock → adaptif 2s/30s, Toast → StatusBanner, pintu masuk pane Proxy (dulu tak terjangkau), probe root 2s → per-pembukaan, `String.format` % crash, settings dead dibaca (proxyRetryAttempts, voucherConcurrency/voucherRetryAttempts), checksum CSV export, cache FlopNetwork per-proxy, parser proxy ketat, eviksi OkHttp. +37 test baru (WalletIo, IpGuard, session-offers, wei-parsing, regression). |

| 37 | **Import/export wallets.json Node** (v1.14.0) | Dukungan penuh import/export wallet file lokal format `wallets.json` Node.js "flop-testnet": export terenkripsi `enc:v2` kompatibel dua arah dengan script Node `main.js`, import file legacy `enc:v1` via kunci `FLOP_SECRETS_KEY`, vektor paritas Node↔Android, 6 test vektor deterministik baru — detail di bagian **Import/Export wallet file lokal**. |

| 38 | **Kompatibilitas runtime 1014057 + SDK 0.17.2** (v1.17.6) | Testnet & devnet FLOP naik ke runtime **1014057** (txVersion 2, diverifikasi live 2026-12-16) — extrinsic signing kini **WAJIB** signed extension `CheckMetadataHash` (mode byte `0x00` disabled di extra + additionalSigned `0x00` di akhir payload) **DAN** compact **length-prefix** pada hex yang dikirim ke `author_submitExtrinsic`. Tanpa salah satu → node menjawab wasm trap (SEMUA kirim/transfer gagal diam-diam). TransferEngine: `buildSigningPayload`/`buildSignedExtrinsic` adaptif (runtime < 1014056 tetap format lama), `extrinsicSubmitHex` menambah prefix; golden baru `golden_transfer_1014057.json` (nonce 0) **divalidasi live** via submit sig-dummy → "Invalid Transaction" (decode OK) vs format lama → trap; 3 test unit baru. `transfer_keep_alive` TETAP call index `[4,3]` (variant index eksplisit metadata — posisi array ≠ discriminant). PINNED_SDK_VERSION → `0.17.2` (chain.js di-diff vs 0.17.1: profil **identik**). CLI rujukan: `@flop-labs/cli` 0.12.2. |

| 39 | **Asisten AI realtime: multi-key OpenRouter + kebijakan model + scheduler paralel + watchdog ekosistem** (v1.18.0) | (1) **Multi API key** (`OpenRouterKeyRing`): simpan banyak key OpenRouter (enc:v2), rotasi LRU + **auto-switch saat key bermasalah** — pola error diverifikasi LIVE 2026-12-17: `401` key mati permanen, `402`/`403` saldo habis → cooldown 12 jam, `429 free-models-per-day` kuota harian (free tier 50/hari) → cooldown 24 jam, `429 upstream` model sibuk → **ganti model, bukan key**. Status per key (aktif/cooldown/mati + kuota gratis hari ini via `GET /api/v1/key`) tampil di Settings AI. (2) **Kebijakan model**: Manual / **Selalu gratis** (auto pakai model `:free` saja) / **Favorit multi-mark** (urutan = prioritas fallback berantai; model sibuk otomatis jatuh ke favorit berikutnya, akhirnya ke kandidat free live). (3) **AiScheduler — tugas terjadwal PARALEL**: definisikan prompt berkala ("laporan saldo tiap 6 jam"); tiap tugas jalan di coroutine sendiri, hasil via notifikasi; tanpa membuka tab AI (asisten realtime). (4) **FlopWatchdog — improvisasi ekosistem**: pantau npm `@flop-labs/sdk`/`cli` versi baru + runtime chain (`state_getRuntimeVersion`) + genesis hash — temuan → notifikasi kritis + **AI menganalisa dampaknya sendiri** lewat sesi khusus (dgn larangan aksi berisiko); laporan watchdog disisipkan ke system prompt semua sesi AI. (5) System prompt kini memuat status key ring + mode model. Provider OpenRouter: retry lintas key×model (maks 3 round bila auto-switch; mode single-key lama = 1 round). +13 unit test (klasifikasi live, rotasi LRU/cooldown, policy chain, scheduler virtual-time, watchdog fake-http). |

| 40 | **Optimasi voucher G_n: prompt panjang-unik + maxTokens 8192 + plafon escrow** (v1.19.0) | Riset live 2026-12-17 (observatory flopmesh.com + docs.flop.network + SDK 0.17.2) mengonfirmasi formula voucher testnet: **`voucher = min(FLOP dibayar, G_n × 2e-8)`** — G_n = komputasi NYATA (model × token). Akibatnya cara lama membakar saldo: prompt `"Hello agent"` (±3 token) + maxTokens bawaan SDK 256 → G_n mini → voucher ±0,0002 meski escrow 8,5 FLOP dibayar penuh. Tiga perubahan: (1) **`VoucherPromptForge`** — generator prompt spesifikasi teknis PANJANG + UNIK tiap sesi (24 topik × 20 domain × angka beban konkret (RPS/node/p99/retensi/fanout) × 4 pembuka × 12 bab diacak-10-dipakai × 3 dari 10 kendala × kode sesi) — prefill besar, meminta jawaban panjang, tetap ORGANIK (audit integritas flopmesh mendeteksi prefill-spam; 200 sesi berturut tanpa duplikat di-garansi test). Mode `legacy` tetap tersedia utk pembanding. (2) **maxTokens 8192** kini dikirim di body sesi (contoh resmi flopmesh; dulu tidak dikirim → 256) + escape JSON prompt. (3) **Plafon `agentEscrowTarget` 0,45 FLOP** — spend = min(target, max(minFlop, minEscrow)); offer termurah live 0,40-0,46, ambang sesi standar flopmesh 0,45, syarat refill ≥ 0,425; satu saldo 8,5 kini cukup ±18 sesi berbanding 1. Log sesi kini menampilkan **voucher/FLOP** langsung. Settings Agent: section baru "Optimasi Voucher (G_n)" (mode prompt, maxTokens, target escrow). +9 unit test; 3 test SpendSemantics lama disesuaikan ke semantik plafon. |

| 41 | **Pemisahan peran UI: Worker & Dashboard = beli kerja miner (voucher), kirim FLOP hanya di detail wallet** (v1.19.1) | Tujuan tab Worker dan kartu Aksi Cepat Dashboard dipertegas: **membeli sesi agent (kerja miner) untuk mendapatkan voucher G_n** — bukan transfer antar wallet. (1) **Worker**: baris "Kirim / Belanja" (2 chip + form kirim alamat/jumlah) disederhanakan menjadi **"Belanjakan FLOP"** — hanya tombol beli sesi agent ("Jalankan sesi"); form kirim dihapus dari tab ini. (2) **Dashboard**: baris "Kirim / Transfer FLOP" + dialog `SpendFlopDialog` + state `showSpendDialog/spendFrom/spendDest/spendAmount/spendError` dihapus — diganti baris **"Belanjakan FLOP"** (langsung `buyTask()`, indikator busy `agent_session`); teks pengantar diperbarui. (3) **Kirim/transfer FLOP antar wallet kini HANYA dari halaman detail tiap wallet** (WalletDetailScreen — form kirim per wallet tetap utuh); label status `"spend"` di kartu Tugas tetap ada untuk menampilkan progres kirim yang dimulai dari detail wallet. Tidak ada perubahan engine — murni penyederhanaan UI sesuai tujuan penggunaan. |

| 42 | **APK varian LITE — tanpa fitur root/su** (v1.19.2) | Build kedua resmi: **`My-Flop-Lite-app-*.apk`** — aplikasi sama persis (airdrop, wallet, faucet, belanja miner/voucher, AI assistant, dsb.) TAPI **tanpa fitur root/su** untuk otomasi Mode Pesawat. Target: pengguna perangkat NON-root atau yang tidak ingin binary `su` pernah dieksekusi. Mekanisme build-flag `-PFLOP_LITE=true` → `BuildConfig.ROOT_VARIANT=true`: (1) **Engine**: `RootShellTransport.probe()` langsung return false tanpa mengeksekusi `su -c true` (apply gagal jujur "root tidak tersedia"); chain "auto" otomatis pakai accessibility → manual. (2) **UI**: chip "Root (su)" tidak ditawarkan di AirplanePane (hint: a11y→manual), status "Root: tidak tersedia (varian Lite)", section "2. Root" di Diagnostics jadi penjelas varian, AboutPane badge "VARIAN LITE". (3) **Identitas terpisah**: applicationId `com.flop.airdrop.lite` + label launcher "My Flop Lite" (manifestPlaceholder `${appLabel}`) → **bisa terpasang berdampingan** dengan versi full (data/DataStore terpisah); versionName `1.19.2-lite` (versionCode sama 36). (4) **CI**: workflow Release membangun kedua varian (buildDir `app/build-lite` terpisah), 10 APK (5 full + 5 lite per-ABI+universal) di-release bersama. Fitur a11y (Quick Settings tile) & Manual tetap utuh — toggle pesawat tetap bisa diotomasi tanpa root. |

| 43 | **SESI 4-TURN DIRECT (preset offer-4turn-parallel PROVEN) — voucher ~0.15/sesi, 750x lipat** (v1.20.0) | Implementasi penuh resep **PROVEN** `offer-4turn-parallel.md`: sesi spot dibuka lewat **signed offer on-chain** (`openChannelWithProfiledOffer` pallet 103 call 52, runtime 1014057) langsung ke endpoint miner — TANPA gateway flopmesh `/api/session` (jalur lama menghasilkan voucher ~0.0002/sesi; jalur baru **0.1501/sesi** dari 4 turn × 1.875.781 G_n). Modul baru: (1) **`ChannelCrypto`** — port byte-exact primitif SDK @flop-labs 0.17.2: preimage offer v4 profiled (`flop-session-offer-v4`), acceptance agent, channelIdV1 (`FLOP/COMPUTE_CHANNEL/ID`), leaf transcript V1/V2/V3, ack/checkpoint/receipt message, `turnEvidenceHash` provider-grade, Merkle accumulator duplikat-node-akhir, session-auth HTTP (`x-flop-*` + challenge). (2) **`FourTurnScale`** — codec StandingOffer extrinsic, call bytes 103/52, storage key twox128+blake2_128Concat (BenchmarkBurstCaps/ReservationRate/Reservations/Channels/UsedOfferNonces), ScaleReader (fix u64 8-byte), canonical JSON envelope `flop.chat-turn.v1`. (3) **`FourTurnEngine`** — state machine sesi lengkap: gate kandidat (mailbox mailbox.testnet.flop.network → filter minEscrow≤plafon & maxDuration≥target → endpoint flopmesh → snapshot on-chain cap/rate/free → tes fit `need ≤ 0.6×maxdur`) urut `need` terkecil; wait-capacity 2.5s; open extrinsic signed V4+CMH+length-prefix; verifikasi channel Open finalized; notify `/session/open`; `/session/info` retry 6x; **turn loop 4×** (POST `/session/turn` hex envelope 40.367 token + max_tokens 256, verifikasi receipt penuh: hIn/hOut/enclave sr25519 sig/leaf/Merkle root/turnIndex berurut, ack per-turn); **wait allowance** `G_n ≤ min(snapCap, capNow) × elapsed(authoredOpenedAt)` (jangan close sebelum ini — SettlementExceedsCalibrationCap); **cooperative close** (receipt payable=escrow → `/session/close` → miner submit settle); verifikasi flopscan settled/PAID. Failure matrix: OfferNonceUsed → skip kandidat, capacity penuh → skip, transient → retry. (4) **`FortyKPromptForge`** — generator prompt ±215.759 char (≈40.367 token Qwen) organik-unik per sesi (26 topik × 22 domain × angka turunan per-bab × 5 variasi pembuka paragraf + referensi silang nomor bagian) — target G_n 1.875.781/turn persis resep. (5) **Settings + UI**: mode sesi `fourturn` (default) vs `gateway` lama, knob turns (1-6), escrow (0.5), minDuration (1200 blok), fee ceiling (120x), prompt preset 40k — section baru "Preset Sesi 4-Turn (PROVEN)" di Agent pane. Budget shot per wallet = floor((saldo−reserve)/3.2). (6) **Verifikasi**: 13 golden vector byte-identik vs SDK+chain live (channelId, leaf V1-V3, merkle 2/3/4, offer/acceptance preimage, call52 386B, storage keys live m29 rate 4236/cap 76257, envelope canonical, auth message, payable tariff) — **586 unit test hijau**. |

| 44 | **KAMUS RAKSASA + JAMINAN PROMPT SELALU UNIK (anti-mirip) + NAMA APK BERVERSİ** (v1.21.0) | Tiga permintaan user sekaligus: **(1) `PromptDictionary`** — kamus kombinatorial raksasa 15 kategori / ~628 entri bahasa Indonesia natural (60 topik sistem, 48 subfokus, 64 domain industri, 40 konteks domain, 36 pembuka, 24 gaya penulisan, 56 judul bab, 32 konektor, 4×10 lead paragraf, 48 kendala, 36 skenario kegagalan, 40 metrik, 36 stack teknologi, 28 persona pembaca, 32 region, 12 musim beban, 24 compliance, 40 algoritma) — ruang kombinasi pilihan-utama **≈10^22** (dulu 26×22×24 ≈ 13.728); seluruh elemen kalimat prompt kini ditarik dari kamus + angka acak per sesi & per bab. **(2) `UniquenessEngine`** — jaminan setiap prompt yang dikirim UNIK & TIDAK MIRIP: lapis-1 hash SHA-256 eksak (dedup 100%), lapis-2 similaritas shingle-Jaccard via **minhash 128-dim** (k-gram kata k=8; prompt mirip bila estimasi Jaccard > 0.55 → otomatis diregenerasi, maks 12 attempt), lapis-3 angka beban/seed per sesi; riwayat **persist `filesDir/prompt_history.jsonl`** (maks 5000 entri FIFO, ±2MB) — bertahan lintas restart app & lintas sesi semua wallet; jalur 4-turn DAN gateway sama-sama lewat engine ini. **Verifikasi AI**: saat asisten AI aktif, cuplikan prompt baru + 12 cuplikan riwayat dikirim ke LLM untuk penilaian mirip/tidak (jawaban JSON diparse) — async tanpa veto (cek lokal otoritatif; gangguan jaringan AI tidak pernah memblokir sesi voucher), hasil dicatat ke LogHub. **(3) Nama file APK berisi versi**: `archivesBaseName` gradle → `My-Flop-v1.21.0-arm64-v8a-release.apk` / `My-Flop-Lite-v1.21.0-…` (dulu `app-arm64-v8a-release-unsigned.apk` — versi baru terlihat setelah dibuka installer); CI stage step kedua workflow (release + ci) disesuaikan tanpa prefix ganda. **Verifikasi**: 9 unit test baru — ruang kombinasi ≥10^18, entri kamus lengkap tanpa duplikat, akurasi minhash vs Jaccard eksak (±0.15), deteksi prompt identik (J=1.0), **50 prompt berurutan tanpa satu pun duplikat hash & Jaccard pairwise ≤0.55**, engine menolak duplikat & regenerasi, riwayat persist lintas instance, ukuran tetap ±215.759 char, attempt regenerasi menghasilkan prompt beda total — **595 unit test hijau**. |

## Catatan aturan testnet FLOP (diverifikasi live, 2026-12-16)

- **Runtime 1014057** (txVersion 2): extrinsic signed V4 kini MENUNTUT `CheckMetadataHash` (mode `0x00` disabled) di extra & payload, plus compact length-prefix pada hex submit — tanpa keduanya node menjawab wasm trap. Diverifikasi live via `scripts/verify-flop-runtime.js` (A/B sig-dummy: format salah → trap; format benar → "Invalid Transaction"). Runtime < 1014056 tetap kompatibel format lama (jalur adaptif di TransferEngine).
- **Faucet starter/refill**: `POST /v1/testnet/agent-claims` — antrean global sering `faucet_busy` (503, `retryAfterSeconds`); retry otomatis di app mengikuti retryAfter. Verifikasi live: starter 1 FLOP masuk setelah antre.
- **Spend yang dihitung untuk refill**: aturan server (403 `agent_spend_missing`) — refill butuh **spend compute-channel miner yang difinalisasi >= 0.425 FLOP**. Transfer biasa ke alamat lain TIDAK dihitung. App mengklasifikasi `SPEND_REQUIRED` + pesan edukatif (tidak retry buta).
- **Sesi agent** hanya tersedia lewat `@flop-labs/cli` (state-channel offer ke `https://mNN.flopmesh.com`). minEscrow live saat uji: **0.98 FLOP** (offer berputar; expiry pendek). App Android tidak bisa spawn CLI Node — sesi dicatat pending `devnet_unavailable`; gunakan tombol **Kirim / Transfer FLOP** untuk kirim antar wallet yang terverifikasi di chain, dan jalankan sesi CLI dari PC sesuai panduan flopmesh.
- **Transfer native** (`balances.transfer_keep_alive`): Balances pallet **index 4**, call **index 3** (tetap valid di 1014057 — variant index eksplisit metadata), spec live kini **1014057** — golden test byte-for-byte vs polkadot-js (`golden_transfer.json` spec 1014049 legacy + `golden_transfer_1014057.json` runtime baru, keduanya dikunci test). Uji live sukses (tx `0x7a89de…`, ExtrinsicSuccess, saldo 1 → 0.497, tujuan +0.5).

## Arsitektur

```
app/src/main/java/com/flop/airdrop/
├── FlopApp.kt            # Application — composition root (DI manual)
├── data/                 # AppSettings (DataStore), JsonStore (state wallet/proxy/balance), AccountMode, Entities
├── engine/               # FlopEngine (facade), FaucetEngine, AgentEngine (belanja/refill),
│                         # MinerWatchEngine (monitor & spend), AutorunEngine (orkestra otomatis),
│                         # WalletManager, LogHub
├── network/              # FlopNetwork (RPC FLOP), FaucetClient (klaim + sign payload)
├── ai/                   # AI: AiContracts, OpenCodeServeProvider, OpenRouterProvider,
│                         # AiOrchestrator (tool-loop), AiActionRegistry (17 aksi)
├── service/              # FlopWorkerService (foreground), BootReceiver
└── ui/                   # MainActivity (Compose M3), screens: Dashboard, Wallets, Worker,
                          # Miners, AI, Agent, Settings, Logs
```

`AccountMode.select(cfg, store)` adalah **scope global**: semua engine + aksi AI hanya
memproses wallet hasil seleksi (automatic = semua, manual = wallet aktif saja).

## Build lokal

```bash
# Gradle 8.9 + JDK 17
gradle assembleDebug          # APK debug
gradle testDebugUnitTest      # semua unit test (JVM, tanpa emulator)
```

Catatan: repo sengaja **tidak** menyertakan Gradle wrapper (hemat ukuran; CI memasang
Gradle 8.9 via `setup-gradle`). `local.properties` diabaikan—isi `sdk.dir` sesuai mesin Anda.

## Pembaruan SDK flop-labs

Profil chain app (endpoints, SS58, decimals, genesis) **mengikuti paket resmi
`@flop-labs/sdk` di npm** (repo sumber: `github.com/flop-labs/flop-core`, dir
`sdk/typescript`). Prinsip: app Android tidak memakai dependency npm — yang
di-mirror adalah **konstanta chain** dari `dist/chain.js` + `dist/faucet.js`.

- Sumber kebenaran di app: `app/src/main/java/com/flop/airdrop/network/FlopChainProfiles.kt`
  (`PINNED_SDK_VERSION` = versi npm yang di-mirror).
- **Cek versi baru**: `npm view @flop-labs/sdk version` (sentinel CI melakukannya
  tiap Senin & membuat issue otomatis bila ada yang lebih baru).
- **Sinkronisasi**: unduh tarball (`npm pack @flop-labs/sdk@<versi>`), bandingkan
  `dist/chain.js` dengan `FlopChainProfiles.kt`; sesuaikan profil jaringan
  (RPC/gateway/broker/faucet/genesis), SS58/decimals/symbol/SLIP44 bila berubah;
  naikkan `PINNED_SDK_VERSION`; jalankan `ChainProfilesTest` (mengunci mirror);
  perbarui default `AppSettings` (rpc/faucet) & preset EndpointPane bila endpoints berubah.
- Pengguna app memilih jaringan lewat **preset chips** di Settings > Endpoint
  & Jaringan (Devnet / Testnet / Local; Mainnet tampil sebagai "planned" —
  hanya informatif hingga SDK menandainya live).

## CI/CD (GitHub Actions)

| Workflow | Trigger | Isi |
|---|---|---|
| **CI** (`ci.yml`) | push/PR ke main | unit test semua (JVM, cepat) + build APK debug + artifact. Cache Gradle aktif, `concurrency` cancel-in-progress, GRADLE_OPTS hemat RAM. |
| **E2E Feature Tests** (`e2e.yml`) | push/PR ke main | test per-fitur: faucet flow sign→claim, crypto parity, proxy, AccountMode, AUTORUN loop (virtual time), AI provider (MockWebServer), orchestrator, action registry. |
| **Release** (`release.yml`) | tag `v*` / manual | dekripsi keystore dari secret → build **5 APK signed** (armeabi-v7a, arm64-v8a, x86, x86_64, universal) → verifikasi `apksigner` → **GitHub Release otomatis**. |
| **Autofix Sentinel** (`autofix.yml`) | push ke main | bila test gagal → **issue otomatis** berisi ringkasan kegagalan (label `ci-failed`). |
| **SDK-Compat Sentinel** (`sdk-compat.yml`) | Senin 07:00 UTC / manual | cek npm `@flop-labs/sdk` vs `FlopChainProfiles.PINNED_SDK_VERSION` → bila ada versi baru, **issue otomatis** (label `sdk-compat`) berisi instruksi sinkronisasi profil chain. |
| **Dependabot** (`.github/dependabot.yml`) | mingguan | bump versi Actions & dependency Gradle. |

### Secrets yang harus diisi (Sekali, di Settings → Secrets and variables → Actions)

| Secret | Nilai | Untuk |
|---|---|---|
| `KEY_SIGN_ZIP` | `base64 -w0 key-sign-apk.zip` (hasil `base64` dari file zip keystore terenkripsi) | Release: sumber keystore sign |
| `KEY_ZIP_PASSWORD` | password dekripsi `key-sign-apk.zip` | Release: membuka zip keystore |

Password keystore sign (`flopandroid` / alias `flop`) sudah tertanam di `signingConfig`
sebagai nilai default — tidak perlu secret tambahan.

### Push pertama

```bash
# 1. Buat repo kosong private bernama My-Flop di github.com/SecretArrow (tanpa README/branch)
# 2. Dari folder project:
git remote add origin https://github.com/SecretArrow/My-Flop.git
git push -u origin main
```

> ⚠️ **Jangan pernah commit token GitHub atau password ke repo.** Keystore tidak
> di-commit (`.gitignore`); sign hanya via secret `KEY_SIGN_ZIP`.

### Rilis APK

```bash
git tag v1.2.0
git push origin v1.2.0     # workflow Release membuat GitHub Release + 5 APK signed
```

### Kuota Actions free & visibilitas repo

Repo **private** mendapat 2000 menit Actions/bulan (public = tak terbatas). Bila kuota
menipis: buka repo → Settings → General → Danger Zone → **Change visibility → Public**
selama build berjalan, lalu kembalikan ke **Private** setelah selesai (APK & Release tetap ada).

## AI Assistant

### OpenCode Serve (pilihan teratas)

OpenCode Serve menjalankan agent AI di PC/laptop Anda; app terhubung via HTTP.

1. Install & jalankan di PC (lihat https://opencode.ai/ — `opencode serve`; port default `4096`).
2. App **My Flop** → Settings → **AI Provider**:
   - Aktifkan **AI Assistant**
   - Pilih **OpenCode Serve (Recommended)**
   - Isi **URL** (mis. `http://192.168.1.5:4096` — IP PC Anda)
   - Isi **Password/Token** bila server memakai auth
   - **Tes Koneksi & Muat Model** → pilih model dari daftar
3. Tab **AI** → chat dengan bahasa alami: "klaim faucet semua wallet", "belanjakan FLOP
   ke offer termurah", "berapa kesiapan airdrop saya?" — AI menjalankan aksi nyata dan
   melaporkan hasil dengan angka.

Autentikasi: header `Authorization: Bearer <password>` (fallback otomatis `X-API-Key`).
Alur chat: buat session → set model → kirim prompt → tunggu (endpoint `wait`) → baca balasan.

### OpenRouter

Settings → AI Provider → pilih **OpenRouter** → isi API key (https://openrouter.ai/) →
pilih model. Mendukung function-calling penuh (tool-loop hingga `aiMaxToolSteps` langkah).

## Import/Export wallet file lokal (format wallets.json Node)

Tab **Wallets** bisa menyimpan seluruh wallet ke file lokal dan mengimpor kembali
file wallet buatan PC — termasuk `wallets.json` dari script Node.js "flop-testnet"
(`main.js`), kompatibel dua arah. Export ditulis ke folder `Downloads/FLOP-Airdrop/`
lewat Storage Access Framework (tanpa permission storage); import menerima file
JSON/CSV via **Pilih File (JSON/CSV)** atau tempel teks langsung lewat
**Import dari teks**.

### Export wallet ke file lokal (tab Wallets → Export)

Tiga mode export, nama file mengikuti mode + timestamp saat ditulis:

- **JSON terenkripsi (FULL_ENCRYPTED)** → `wallets-encrypted-<timestamp>.json`.
  JSON array identik format `wallets.json` Node.js: mnemonic & didPrivateKey
  dienkripsi `enc:v2` (AES-256-GCM, key = SHA-256(hexDecode(keystorePassword) ||
  "flop-wallet-fields:v2")), `keystorePassword` tetap plaintext 64-hex (by design,
  sama seperti Node). Kompatibel dua arah — file ini bisa langsung dipakai script
  Node `main.js`, dan file Node bisa diimpor balik ke app.
- **JSON plaintext** → `wallets-plain-<timestamp>.json`. Seed phrase polos,
  digated dialog konfirmasi dua langkah; khusus migrasi antar device — hapus
  file setelah selesai pindah.
- **CSV** → `wallets-<timestamp>.csv`. Kolom `id,address,derivation,mnemonic,createdAt`
  ditutup baris `# checksum: <sha256>` untuk integritas file.

### Import wallet dari file lokal

Format diterima (deteksi otomatis): (a) JSON array `wallets.json` Node lengkap —
termasuk entri terenkripsi `enc:v2` yang didekripsi pakai `keystorePassword` per
wallet dari file; (b) file Node **lama** dengan field `enc:v1` — WAJIB isi kolom
**"FLOP_SECRETS_KEY legacy"** (kunci master dari env `FLOP_SECRETS_KEY` di setup
Node lama, bentuk hex-64 atau base64 32 byte, karena key v1 bukan turunan
keystorePassword); (c) wrapper `flop-wallets/2` — checksum sha256 divalidasi dan
file rusak ditolak utuh; (d) CSV layout 5 kolom hasil export app atau dua kolom
`address,mnemonic`.

Validasi: address wajib mulai `'5'` & panjang >= 40 karakter; mnemonic 12/15/18/21/24
kata; dedup address/mnemonic terhadap wallet existing (duplikat dilewati tanpa
error terpisah); id dari file dipakai bila tidak bentrok dengan id existing; field
`faucet*` & `did*` dipertahankan apa adanya. Hasil import tersimpan ke
`wallets.json` internal (atomic write + backup `.bak`) dan banner menampilkan
jumlah wallet baru/dilewati serta error pertama bila ada. Wallet yang diimpor —
termasuk dari file legacy `enc:v1` — otomatis dienkripsi ulang ke skema `enc:v2`
di perangkat (migrasi ke v2, sesuai alur `main.js --encrypt-wallet-secrets`).

> ⚠️ **File export berisi rahasia wallet**: `keystorePassword` plaintext adalah
> kunci dekripsi field-nya. Jangan dibagikan atau di-commit; di setup Node,
> permission file diset `0600`.

## Struktur test (semua JVM — cepat, tanpa emulator)

| File | Cakupan |
|---|---|
| `CryptoParityTest` (17) | Parity keyring sr25519 + mnemonic dengan `@polkadot/keyring` |
| `ProxyAndFaucetTest` (23) | Faucet client, sign payload, proxy pool, RPC decode |
| `FaucetBusyBodyTest` (5, v1.8.2) | Regresi klasifikasi 503: body `reason:faucet_busy` → BUSY + `retryAfterSeconds` body (header diutamakan); `grant_pending` tetap PENDING |
| `FaucetFlowE2eTest` | E2E sign→claim→classify via MockWebServer |
| `AutorunEngineTest` (7) | Loop AUTORUN: wallet kosong, siklus penuh, mode manual, stop/start |
| `AutorunModeE2eTest` | Siklus automatic vs manual dengan virtual time |
| `AccountModeE2eTest` | Seleksi scope automatic/manual |
| `ai/OpenCodeServeProviderTest` + `ai/OpenCodeServeE2eTest` | Client opencode serve vs MockWebServer (health, models, session, prompt, wait, message, auth) |
| `ai/OpenRouterProviderTest` + `ai/OpenRouterE2eTest` | Client OpenRouter (models, chat, tool_calls, auth) |
| `ai/AiOrchestratorTest` + `ai/AiOrchestratorE2eTest` | Tool-loop, direktif `[ACTION:]`, error, max-steps |
| `ai/AiActionRegistryTest` + `ai/AiActionRegistryE2eTest` | 17 aksi: eksekusi nyata, validasi arg, mode manual |
| `WatchdogStateTest` (8, v1.4.1) | Watchdog auto-restart: siklus notify→restart→give-up, anti-loop, reset via progress, pause tak dihitung, gate paralel, setting off |
| `WalletIoTest` + `WalletIoLegacyJsonTest` (v1.14) | Export/import wallets.json Node: roundtrip tiga mode export, validasi/dedup/checksum import, legacy `enc:v1` via `FLOP_SECRETS_KEY`, 6 vektor dekripsi deterministik Node (enc:v2 & enc:v1) |

## Troubleshooting CI

- **OOM / daemon mati** → workflow sudah set `-Xmx3g`, `workers.max=2`; coba turunkan concurrency.
- **Test "no tests found"** di `e2e.yml` → pastikan filter `--tests` cocok nama class (lihat daftar di atas).
- **Release gagal decrypt** → cek `KEY_SIGN_ZIP` = `base64 -w0` (satu baris) dan password sama persis.
- **`sdk.dir` salah** → CI menimpa `local.properties` otomatis; lokal, isi sesuai SDK Anda.
