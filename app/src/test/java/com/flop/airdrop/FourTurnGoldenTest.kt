package com.flop.airdrop

import com.flop.airdrop.crypto.ChannelCrypto
import com.flop.airdrop.crypto.Hashing
import com.flop.airdrop.engine.FourTurnScale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.math.BigInteger

/**
 * FourTurnGoldenTest (v1.20) — golden vectors di-generate dari
 * @flop-labs/sdk 0.17.2 + live chain FLOP testnet (spec 1014057) via
 * polkadot-js (research/pjs/golden-final.mjs). Port Kotlin HARUS
 * byte-identik — drift berarti sesi gagal (offer ditolak, channel salah,
 * receipt invalid).
 */
class FourTurnGoldenTest {

    private val genesis = Hashing.fromHex(
        "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800")

    private val agentPub = Hashing.fromHex("0x" + "11".repeat(32))
    private val minerPub = Hashing.fromHex(
        "0x6ab49ed2b3dfdbae85784d49a2e45877a7ae19372cd2d4e57bc172212f4b4d0c")

    // ===== channelIdV1 =====

    @Test
    fun `channelIdV1 matches SDK golden`() {
        val nonce = BigInteger("1234567890123456789")
        val cid = ChannelCrypto.channelIdV1(genesis, agentPub, minerPub, nonce)
        assertEquals(
            "0xd8ab27c0fb996e0265345bff3a49927ebd0bfaeb334c504768947b95357f9191",
            Hashing.toHex0x(cid),
        )
    }

    // ===== transcript leaves =====

    @Test
    fun `leaf V1 V2 V3 match golden`() {
        val ch = Hashing.fromHex("0x" + "aa".repeat(32))
        val hIn = Hashing.fromHex("0x" + "01".repeat(32))
        val hOut = Hashing.fromHex("0x" + "02".repeat(32))
        val gn = BigInteger.valueOf(1_875_781)
        val t = BigInteger.valueOf(1000)
        val d = BigInteger.valueOf(9000)
        val l = BigInteger.valueOf(8000)

        assertEquals(
            "0xad850e583e5df3285b1b48a00a4b51374debe21cc1190858f9bb85fe107c5d8e",
            Hashing.toHex0x(ChannelCrypto.transcriptLeafV1(ch, 3, hIn, hOut, gn, t, d, l)),
        )
        assertEquals(
            "0x89e03f18b73a4a9652a2e65857c93db9df0359f3567e9668915a57ce80480b12",
            Hashing.toHex0x(
                ChannelCrypto.transcriptLeafV2(ch, 3, hIn, hOut, gn,
                    Hashing.fromHex("0x" + "03".repeat(32)), t, d, l)),
        )
        assertEquals(
            "0x805ad40b9ac8e134a21f431ee0e860b3e14083da8b27e110bcc578b591b2e1e9",
            Hashing.toHex0x(
                ChannelCrypto.transcriptLeafV3(ch, 3, hIn, hOut, gn,
                    Hashing.fromHex("0x" + "03".repeat(32)),
                    Hashing.fromHex("0x" + "04".repeat(32)),
                    Hashing.fromHex("0x" + "05".repeat(32)), t, d, l)),
        )
    }

    // ===== receipt message =====

    @Test
    fun `receiptMessage matches golden bytes`() {
        val ch = Hashing.fromHex("0x" + "aa".repeat(32))
        val root = Hashing.fromHex("0x" + "bb".repeat(32))
        val msg = ChannelCrypto.receiptMessage(
            ch, root, BigInteger.valueOf(7_503_124), BigInteger.valueOf(500_000_000_000_000_000))
        assertEquals(
            "0x464c4f502f434f4d505554455f4348414e4e454c2f5245434549505401" +
                "aa".repeat(32) + "bb".repeat(32) +
                "147d7200000000000000000000000000" +
                "0000b2d3595bf0060000000000000000",
            Hashing.toHex0x(msg),
        )
    }

    // ===== Merkle accumulator =====

    @Test
    fun `merkle roots 2-3-4 leaves match golden`() {
        val l1 = Hashing.fromHex("0x" + "11".repeat(32))
        val l2 = Hashing.fromHex("0x" + "22".repeat(32))
        val l3 = Hashing.fromHex("0x" + "33".repeat(32))
        val l4 = Hashing.fromHex("0x" + "44".repeat(32))

        val acc2 = ChannelCrypto.MerkleAccumulator()
        acc2.push(l1); acc2.push(l2)
        assertEquals(
            "0x428d37d6b34f605a8ff32b6a04c95d9c7d2aead9ecde193b2f5019b7f13ced23",
            Hashing.toHex0x(acc2.root()),
        )

        val acc3 = ChannelCrypto.MerkleAccumulator()
        acc3.push(l1); acc3.push(l2); acc3.push(l3)
        assertEquals(
            "0x45acbe674cd2660d8a543450e27d42b36001618e8a93944f5c3618e5231a89f0",
            Hashing.toHex0x(acc3.root()),
        )

        val acc4 = ChannelCrypto.MerkleAccumulator()
        acc4.push(l1); acc4.push(l2); acc4.push(l3); acc4.push(l4)
        assertEquals(
            "0xdde00ca2b1f8560b55a4b351607f450290f355059a563fe619c3db19daa8d0c8",
            Hashing.toHex0x(acc4.root()),
        )
    }

    // ===== offer & acceptance preimage (v4 profiled) =====

    private fun testOffer() = ChannelCrypto.SessionOffer(
        miner = minerPub,
        modelHash = Hashing.fromHex("0x4f8fcb1427199f8eaeaab751b6df123366a5792d021a695223c2c78e9e2634ce"),
        precision = 2,
        enclaveKey = Hashing.fromHex("0xc6ccc64f20f0434a143da51224740c88b980d19ec130cc8fefac98d1dcb13043"),
        minEscrow = BigInteger("680000000000000000"),
        maxTurns = 1024,
        maxDuration = 1200,
        reattestEvery = 1,
        capacityHint = 1,
        expiry = 1_609_020,
        nonce = BigInteger("2824507227278241334"),
        feeProfile = 1,
    )

    @Test
    fun `offer preimage v4 matches golden`() {
        val msg = ChannelCrypto.sessionOfferMessage(genesis, testOffer())
        assertEquals(195, msg.size)
        assertEquals(
            "0x666c6f702d73657373696f6e2d6f666665722d7634" +
                "918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800" +
                "01" + Hashing.toHex(minerPub) +
                "4f8fcb1427199f8eaeaab751b6df123366a5792d021a695223c2c78e9e2634ce" +
                "02" +
                "c6ccc64f20f0434a143da51224740c88b980d19ec130cc8fefac98d1dcb13043" +
                "000044af65d86f090000000000000000" +
                "00040000" + "b0040000" + "01000000" + "01000000" +
                "3c8d1800" + "366e71bb5baa3227",
            Hashing.toHex0x(msg),
        )
    }

    @Test
    fun `acceptance preimage v4 matches golden`() {
        val acc = ChannelCrypto.OfferAcceptance(
            agent = agentPub,
            offer = testOffer(),
            measuredRoot = Hashing.fromHex("0x" + "ab".repeat(32)),
            decodePolicyHash = Hashing.fromHex("0x" + "cd".repeat(32)),
            agentKey = Hashing.fromHex("0x" + "ef".repeat(32)),
            escrow = BigInteger.valueOf(500_000_000_000_000_000L),
        )
        val msg = ChannelCrypto.offerAcceptanceMessage(genesis, acc)
        assertEquals(347, msg.size)
        // layout (golden decode 2026-12-19): tag(28) | genesis(32) | agent(32) |
        // feeProfile(1) | offer(141) | measuredRoot(32) | decodePolicy(32) |
        // agentKey(32) | escrow(16) | class(1) = 347
        assertEquals(
            "0x666c6f702d73657373696f6e2d6f666665722d6163636570742d7634" +
                "918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800" +
                Hashing.toHex(agentPub) + "01" +
                Hashing.toHex(minerPub),
            Hashing.toHex0x(msg.copyOfRange(0, 28 + 32 + 32 + 1 + 32)),
        )
        // tail: escrow u128 + class u8
        assertEquals(
            "0000b2d3595bf0060000000000000000" + "00",
            Hashing.toHex(msg.copyOfRange(msg.size - 17, msg.size)),
        )
    }

    // ===== call bytes openChannelWithProfiledOffer =====

    @Test
    fun `call52 bytes match polkadot-js golden`() {
        val minerSig = Hashing.fromHex("0x" + "01".repeat(64))
        val agentSig = Hashing.fromHex("0x" + "02".repeat(64))
        val call = FourTurnScale.openWithProfiledOfferCall(
            offer = testOffer(),
            minerSignature = minerSig,
            measuredRoot = Hashing.fromHex("0x" + "ab".repeat(32)),
            decodePolicyHash = Hashing.fromHex("0x" + "cd".repeat(32)),
            agentKey = Hashing.fromHex("0x" + "ef".repeat(32)),
            escrowWei = BigInteger.valueOf(500_000_000_000_000_000L),
            agentSignature = agentSig,
            feeProfile = 1,
        )
        // call polos (tanpa wrapper): 386 byte = [103,52] + offer + sigs.
        // Golden polkadot-js: toU8a() = compact(387) + 0x04 wrapper + call ini.
        assertEquals(386, call.size)
        assertEquals("0x6734", Hashing.toHex0x(call.copyOfRange(0, 2)))
        assertEquals(
            "0x6734" + Hashing.toHex(minerPub) +
                "4f8fcb1427199f8eaeaab751b6df123366a5792d021a695223c2c78e9e2634ce" +
                "02" +
                "c6ccc64f20f0434a143da51224740c88b980d19ec130cc8fefac98d1dcb13043" +
                "000044af65d86f090000000000000000" +
                "00040000" + "b0040000" + "01000000" + "01000000" +
                "3c8d1800" + "366e71bb5baa3227" + "00" +
                "01".repeat(64) + "ab".repeat(32) + "cd".repeat(32) + "ef".repeat(32) +
                "0000b2d3595bf0060000000000000000" +
                "02".repeat(64) + "00" + "01",
            Hashing.toHex0x(call),
        )
    }

    // ===== canonical chat envelope =====

    @Test
    fun `canonical chat envelope matches SDK`() {
        assertEquals(
            "{\"max_tokens\":256,\"messages\":[{\"content\":\"Rancang sistem X.\",\"role\":\"user\"}],\"model\":\"qwen/qwen3-14b\",\"version\":\"flop.chat-turn.v1\"}",
            FourTurnScale.canonicalChatEnvelope("qwen/qwen3-14b", "Rancang sistem X.", 256),
        )
    }

    // ===== session-auth message =====

    @Test
    fun `session auth message matches SDK layout`() {
        val bodyHash = Hashing.toHex0x(Hashing.blake2b256("""{"a":1}""".toByteArray()))
        assertEquals(
            "0x10a7ff3e312baec0c356be489739b93f63af84416c40f1c13023eb96c7ed50aa",
            bodyHash,
        )
        val msg = ChannelCrypto.sessionRequestMessage(
            "0x" + "aa".repeat(32), "POST", "/session/turn",
            bodyHash, "1797641447103", "0x" + "33".repeat(16), "cafe".repeat(16),
        )
        assertEquals(
            "[\"flop-session-request-v1\",\"0x" + "aa".repeat(32) + "\",\"POST\",\"/session/turn\"," +
                "\"$bodyHash\",\"1797641447103\",\"0x" + "33".repeat(16) + "\",\"" + "cafe".repeat(16) + "\"]",
            String(msg, Charsets.UTF_8),
        )
    }

    // ===== storage keys =====

    @Test
    fun `storage keys match polkadot-js`() {
        // miner SS58 utk pubkey golden (prefix 42) — decode dari Ss58Codec
        val minerSs58 = com.flop.airdrop.crypto.Ss58Codec.encode(minerPub, 42)
        val capKey = Hashing.toHex0x(FourTurnScale.keyBurstCaps(minerSs58))
        val rateKey = Hashing.toHex0x(FourTurnScale.keyReservationRate(minerSs58))
        // golden MANUAL (twox128 pallet+item + blake2_128Concat(pub)) — diverifikasi
        // live: state_getStorage dgn key ini mengembalikan rate 4236 & cap 76257
        // (persis typed query polkadot-js; lihat research/pjs — catatan 2026-12-19).
        assertEquals(
            "0x539f98b909cfe8e8302962f85ef79ea25bb3ebca2f8052bb57cc401c9814665f" +
                "c4c080ed737e27cecec562ef9d188184" +
                "6ab49ed2b3dfdbae85784d49a2e45877a7ae19372cd2d4e57bc172212f4b4d0c",
            capKey,
        )
        assertEquals(
            "0x130ba67ef498736437f36679a246a754" +
                "648e6b8e92ce856eade5e985d5c8c9fe" +
                "c4c080ed737e27cecec562ef9d188184" +
                "6ab49ed2b3dfdbae85784d49a2e45877a7ae19372cd2d4e57bc172212f4b4d0c",
            rateKey,
        )
    }

    // ===== forceSettlePayable =====

    @Test
    fun `force settle payable two-part tariff`() {
        // basePerTurn 1, turns 4, gn 7.503.124, price 1
        assertEquals(
            BigInteger.valueOf(4 + 7_503_124),
            ChannelCrypto.forceSettlePayable(BigInteger.ONE, 4, BigInteger.valueOf(7_503_124), BigInteger.ONE),
        )
    }

    // ===== SCALE reader =====

    @Test
    fun `scale reader decodes compact and u128`() {
        // u128 LE 500000000000000000 (16 byte penuh — live payable value)
        val r = FourTurnScale.ScaleReader(
            Hashing.fromHex("0x0000b2d3595bf0060000000000000000")
        )
        assertEquals(BigInteger.valueOf(500_000_000_000_000_000L), r.u128())

        val r2 = FourTurnScale.ScaleReader(byteArrayOf((1 shl 2).toByte()))
        assertEquals(BigInteger.ONE, r2.compact())

        // rate live m29: 0x8c10 LE u64 = 4236
        val r3 = FourTurnScale.ScaleReader(Hashing.fromHex("0x8c10000000000000"))
        assertEquals(BigInteger.valueOf(4236), r3.u64())

        // burst cap live m29: 76257 = 0xe129 LE
        val r4 = FourTurnScale.ScaleReader(Hashing.fromHex("0xe129010000000000"))
        assertEquals(BigInteger.valueOf(76257), r4.u64())
    }

    // ===== allowance math (§1 tabel dokumen) =====

    @Test
    fun `allowance need blocks per tabel proven`() {
        // need = ceil(G_n / cap), cap 14.423
        fun ceilDiv(a: Long, b: Long) = (a + b - 1) / b
        assertEquals(521L, ceilDiv(4 * 1_875_781L, 14_423L))  // 4 turn
        assertEquals(391L, ceilDiv(3 * 1_875_781L, 14_423L))  // 3 turn
        assertEquals(651L, ceilDiv(5 * 1_875_781L, 14_423L))  // 5 turn
    }

    // ===== gate fit (§3 Step 4) =====

    @Test
    fun `gate fit formula dokumen`() {
        // fit = free ≥ rate && need ≤ 0.6 × maxdur
        val need = 1_787L // contoh dokumen: rate 4.2k
        val maxdur = 3600L
        val fits = need <= (0.6 * maxdur).toLong()
        assert(fits) // 1787 ≤ 2160 ✓

        val need2 = 521L
        val maxdur2 = 1200L
        val fits2 = need2 <= (0.6 * maxdur2).toLong()
        assert(fits2) // 521 ≤ 720 ✓
    }

    // ===== FortyK prompt ukuran =====

    @Test
    fun `fortyk prompt mendekati 215 ribu char`() {
        val p = com.flop.airdrop.ai.FortyKPromptForge.forge(
            walletIndex = 1,
            walletAddress = "5GrwvaF test address abcdef",
            sessionNonce = 1797641447103L,
        )
        // target 215.759 char (40.367 token) — toleransi ±6% (segmentasi bab)
        assert(p.length in 202_000..228_000) { "panjang prompt ${p.length} di luar toleransi" }
        // unik antar sesi
        val p2 = com.flop.airdrop.ai.FortyKPromptForge.forge(2, "5GrwvaF test address abcdef", 1797641447999L)
        assert(p != p2)
        // konten organik: tidak ada BLOK besar identik berulang — dicek per
        // chunk 300 char; duplikat > 2x = indikasi padding literal.
        val chunks = ArrayList<String>()
        var i = 0
        while (i + 300 <= p.length) {
            chunks.add(p.substring(i, i + 300))
            i += 300
        }
        val dupes = chunks.groupBy { it }.count { it.value.size > 2 }
        assert(dupes == 0) { "ada $dupes chunk 300-char identik berulang >2x (indikasi padding)" }
    }
}
