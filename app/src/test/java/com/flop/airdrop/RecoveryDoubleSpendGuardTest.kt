package com.flop.airdrop

import com.flop.airdrop.data.AppSettings
import com.flop.airdrop.data.JsonStore
import com.flop.airdrop.data.SpendJournal
import com.flop.airdrop.data.Wallet
import com.flop.airdrop.engine.RecoveryEngine
import com.flop.airdrop.engine.TransferEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Regression test GUARD ANTI DOUBLE-SPEND RecoveryEngine (v1.8.1).
 *
 * Latar: tx app memakai era IMMORTAL (0x00) — tx lama tidak pernah kedaluwarsa
 * di chain dan bisa mendarat kapan saja. Sebelum v1.8.1, retryEntry/retryAllPending
 * me-reset entri needs_review/submitted (yang tx-nya SUDAH terkirim) lalu
 * mengirim tx BARU → jumlah yang sama dibayar DUA KALI bila kedua tx mendarat.
 *
 * Guard: entri ber-txHash hanya diverifikasi ulang, TIDAK di-re-spend.
 */
class RecoveryDoubleSpendGuardTest {

    private val addr1 = "5Guard1fakeAddressA"
    private val addr2 = "5Guard2fakeAddressB"
    private fun wallet(i: Int, a: String) = Wallet(id = i, address = a, createdAt = Instant.now().toString())

    private fun newJournal(): SpendJournal {
        val store = mockk<JsonStore>(relaxed = true)
        return SpendJournal(store)
    }

    /** Transfer mock: catat jumlah pemanggilan spend() (hitung tx terkirim). */
    private fun transferMock(spendCount: java.util.concurrent.atomic.AtomicInteger) =
        mockk<TransferEngine>().also {
            coEvery { it.spend(any(), any(), any(), any(), any()) } coAnswers {
                spendCount.incrementAndGet()
                TransferEngine.TransferResult(
                    ok = true,
                    txHash = "0xdeadbeef${spendCount.get()}".padEnd(66, '0'),
                    spentFlop = 0.5,
                    balanceBefore = 1.0,
                    balanceAfter = 0.5,
                )
            }
            coEvery { it.liveBalanceFlop(any()) } returns 1.0
        }

    private fun newRecovery(
        journal: SpendJournal,
        transfer: TransferEngine,
    ): RecoveryEngine = RecoveryEngine(
        journal = journal,
        transfer = transfer,
        settings = mockk(relaxed = true),
        scope = mockk(relaxed = true),
        pairProvider = { wallet(1, addr1) to "mnemonic test" },
        retryDelayMs = 1,
    )

    @Test
    fun `retryEntry TIDAK re-spend entri yang sudah punya txHash`() = runTest {
        val journal = newJournal()
        var spendCount = java.util.concurrent.atomic.AtomicInteger(0)
        val recovery = newRecovery(journal, transferMock(spendCount))

        // Entri needs_review yang SUDAH kirim tx (mis. verifikasi pernah
        // dihentikan user — persis skenario verifyAndFinalize stop path).
        val e = journal.append(1, addr1, addr2, 0.5)
        journal.update(
            e.copy(
                status = SpendJournal.STATUS_NEEDS_REVIEW,
                txHash = "0xalready.sent.".padEnd(66, 'a'),
                attempts = 1,
                error = "dihentikan user saat verifikasi — tx sudah tersubmit",
            )
        )

        val r = recovery.retryEntry(e.id)!!

        // TX BARU TIDAK BOLEH DIKIRIM — hanya verifikasi ulang.
        assertEquals("spend() tidak boleh terpanggil (tx sudah ada)", 0, spendCount.get())
        // Entri tetap ber-tx lama (bukan di-reset).
        assertTrue("txHash entri tidak berubah", r.entry.txHash!!.startsWith("0xalready"))
        // Dua kemungkinan sah: (a) tx lama ternyata mendarat → confirmed;
        // (b) belum terlihat → gagal + pesan anti double-spend. Keduanya OK —
        // yang penting TIDAK ada tx baru yang dikirim.
        if (r.ok) {
            assertEquals(SpendJournal.STATUS_CONFIRMED, r.entry.status)
        } else {
            assertTrue("pesan harus menyebut anti double-spend", r.message.contains("anti double-spend"))
        }
    }

    @Test
    fun `retryAllPending hanya re-spend entri tanpa tx, entri ber-tx diverifikasi`() = runTest {
        val journal = newJournal()
        var spendCount = java.util.concurrent.atomic.AtomicInteger(0)
        val recovery = newRecovery(journal, transferMock(spendCount))

        // Entri A: failed TANPA tx → layak re-spend (aman).
        val a = journal.append(1, addr1, addr2, 0.3)
        journal.update(a.copy(status = SpendJournal.STATUS_FAILED, attempts = 1, error = "http 503"))

        // Entri B: needs_review DENGAN tx → HANYA verifikasi ulang.
        val b = journal.append(1, addr1, addr2, 0.7)
        journal.update(
            b.copy(
                status = SpendJournal.STATUS_NEEDS_REVIEW,
                txHash = "0xsent.".padEnd(66, 'b'),
                attempts = 1,
                error = "belum terlihat on-chain",
            )
        )

        val okCount = recovery.retryAllPending(5)

        // Hanya entri A yang boleh menyebabkan tx baru; B tidak.
        assertTrue(
            "re-spend hanya entri tanpa tx (panggilan spend=${spendCount.get()})",
            spendCount.get() <= 1,
        )
        // Entri B tidak berubah txHash-nya.
        val bAfter = journal.byId(b.id)!!
        assertEquals("0xsent.".padEnd(66, 'b'), bAfter.txHash)
        // A diproses ulang; liveBalanceFlop tujuan (mock 1.0) >= amount →
        // heuristik verify terpenuhi → minimal satu entri sukses.
        assertTrue("minimal 1 entri sukses", okCount >= 1)
    }

    @Test
    fun `retryEntry entri failed TANPA tx tetap boleh re-spend`() = runTest {
        val journal = newJournal()
        var spendCount = java.util.concurrent.atomic.AtomicInteger(0)
        val recovery = newRecovery(journal, transferMock(spendCount))

        val e = journal.append(1, addr1, addr2, 0.5)
        journal.update(e.copy(status = SpendJournal.STATUS_FAILED, attempts = 1, error = "timeout"))

        val r = recovery.retryEntry(e.id)!!

        // Jalur lama tetap bekerja: gagal transient/tanpa tx → tx baru dikirim.
        assertTrue("tx baru dikirim untuk entri tanpa tx", spendCount.get() >= 1)
        assertTrue(r.ok)
        assertEquals(SpendJournal.STATUS_CONFIRMED, r.entry.status)
    }

    @Test
    fun `verifyEntry tanpa txHash menolak dengan pesan jelas tidak spend`() = runTest {
        val journal = newJournal()
        var spendCount = java.util.concurrent.atomic.AtomicInteger(0)
        val recovery = newRecovery(journal, transferMock(spendCount))

        val e = journal.append(1, addr1, addr2, 0.5)
        journal.update(e.copy(status = SpendJournal.STATUS_FAILED, attempts = 1, error = "timeout"))

        val r = recovery.verifyEntry(e.id)!!

        assertFalse(r.ok)
        assertTrue(r.message.contains("tidak ada tx"))
        assertEquals(0, spendCount.get())
    }

    @Test
    fun `retryAllPending tidak re-spend entri submitted stale ber-tx`() = runTest {
        // Skenario paling berbahaya pra-fix: entri submitted yang "stale"
        // (>10 menit tanpa kabar) masuk loadNeedsAttention → dulu di-re-spend
        // buta. Guard: entri ber-tx HANYA diverifikasi.
        val journal = newJournal()
        var spendCount = java.util.concurrent.atomic.AtomicInteger(0)
        val recovery = newRecovery(journal, transferMock(spendCount))

        val e = journal.append(1, addr1, addr2, 0.5)
        // submitted + updatedAtMs 1 jam lalu → stale masuk needsAttention.
        journal.update(
            e.copy(
                status = SpendJournal.STATUS_SUBMITTED,
                txHash = "0xstale.".padEnd(66, 'd'),
                attempts = 1,
                updatedAtMs = System.currentTimeMillis() - 3_600_000,
            )
        )

        val okCount = recovery.retryAllPending(5)

        // Tidak ada tx baru untuk entri ber-tx.
        assertEquals("entri stale ber-tx tidak boleh di-re-spend", 0, spendCount.get())
        val after = journal.byId(e.id)!!
        assertEquals("txHash tidak berubah", "0xstale.".padEnd(66, 'd'), after.txHash)
        // Verifikasi ulang memakai heuristik saldo tujuan (mock 1.0 >= 0.5)
        // → confirmed; jika tidak, minimal tetap tidak ada tx baru.
        assertTrue("entri diproses (verified/needs_review)", okCount <= 1)
    }
}
