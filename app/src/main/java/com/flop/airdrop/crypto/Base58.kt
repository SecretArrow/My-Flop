package com.flop.airdrop.crypto

import java.math.BigInteger

/**
 * Base58 encoding/decoding (bitcoin alphabet) — implementasi BigInteger yang
 * pasti benar untuk semua panjang (SS58 35 byte, did:key 34 byte).
 */
object Base58 {

    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val INDEX = IntArray(128) { -1 }.also { idx ->
        ALPHABET.forEachIndexed { i, c -> idx[c.code] = i }
    }
    private val BASE: BigInteger = BigInteger.valueOf(58)

    fun encode(input: ByteArray): String {
        if (input.isEmpty()) return ""
        var zeros = 0
        while (zeros < input.size && input[zeros] == 0.toByte()) zeros++
        val num = BigInteger(1, input)
        val sb = StringBuilder()
        var n = num
        while (n.signum() > 0) {
            val rem = n.mod(BASE)
            sb.append(ALPHABET[rem.toInt()])
            n = n.divide(BASE)
        }
        return "1".repeat(zeros) + sb.reverse().toString()
    }

    fun decode(input: String): ByteArray {
        // Perilaku base58Decode @polkadot: string kosong -> array kosong
        if (input.isEmpty()) return ByteArray(0)
        var zeros = 0
        while (zeros < input.length && input[zeros] == '1') zeros++
        var n = BigInteger.ZERO
        for (c in input) {
            val v = if (c.code < 128) INDEX[c.code] else -1
            require(v >= 0) { "invalid base58 char: $c" }
            n = n.multiply(BASE).add(BigInteger.valueOf(v.toLong()))
        }
        // Panjang body minimal = jumlah digit efektif setelah leading '1'
        // (mis. "1" -> body kosong; "12" -> 1 byte). BigInteger.ZERO.toByteArray()
        // menghasilkan [0x00] sehingga harus ditangani eksplisit.
        val digits = input.length - zeros
        val body = if (digits == 0) ByteArray(0) else {
            val raw = n.toByteArray()
            // buang leading zero sign-byte; panjang minimal 1 byte untuk digits >= 1
            var start = 0
            while (start < raw.size - 1 && raw[start] == 0.toByte()) start++
            // hitung byte minimal untuk merepresentasikan n (tanpa sign byte)
            val minLen = if (n.signum() == 0) 0 else (n.bitLength() + 7) / 8
            if (raw.size - start > minLen && minLen > 0) raw.copyOfRange(raw.size - minLen, raw.size)
            else raw.copyOfRange(start, raw.size)
        }
        val out = ByteArray(zeros + body.size)
        System.arraycopy(body, 0, out, zeros, body.size)
        return out
    }
}
