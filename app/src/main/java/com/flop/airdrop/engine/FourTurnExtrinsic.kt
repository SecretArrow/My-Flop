package com.flop.airdrop.engine

/**
 * FourTurnExtrinsic (v1.20) — builder extrinsic signed V4 untuk call
 * compute-channel (openChannelWithProfiledOffer / timeout), mirror persis
 * layout TransferEngine (era immortal, CheckMetadataHash sejak 1014056,
 * submit dengan compact length-prefix).
 *
 * Dipisah dari TransferEngine supaya jalur transfer tidak berubah; layout
 * dijamin identik karena memakai konstanta & pola byte yang sama.
 */
object FourTurnExtrinsic {

    /** Mirror TransferEngine.checkMetadataHashRequired (public companion). */
    private fun checkMetadataHashRequired(specVersion: Int): Boolean =
        specVersion >= TransferEngine.SPEC_CHECK_METADATA_HASH

    private fun u32Le(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte(),
    )

    /**
     * Signing payload V4 immortal: call | era(0x00) | nonce(Compact) |
     * tip(0x00) | [mode 0x00 bila CMH] | spec u32LE | txv u32LE | genesis32 |
     * genesis32 | [0x00 bila CMH].
     */
    fun signingPayload(
        callBytes: ByteArray,
        nonceCompact: ByteArray,
        specVersion: Int,
        txVersion: Int,
        genesis: ByteArray,
    ): ByteArray {
        val cmh = checkMetadataHashRequired(specVersion)
        val modeByte = if (cmh) byteArrayOf(0) else ByteArray(0)
        val tailByte = if (cmh) byteArrayOf(0) else ByteArray(0)
        return callBytes +
            byteArrayOf(0) + nonceCompact + byteArrayOf(0) + modeByte +
            u32Le(specVersion) + u32Le(txVersion) + genesis + genesis + tailByte
    }

    /**
     * Extrinsic signed V4: 0x84 | 0x00+pub(32) | 0x01+sig(64) |
     * era00 | nonceC | tip00 [| mode00 CMH] | call.
     */
    fun signedExtrinsic(
        signerPub: ByteArray,
        sig: ByteArray,
        nonceCompact: ByteArray,
        callBytes: ByteArray,
        specVersion: Int,
    ): ByteArray {
        val modeByte = if (checkMetadataHashRequired(specVersion)) byteArrayOf(0) else ByteArray(0)
        return byteArrayOf(0x84.toByte()) +
            byteArrayOf(0) + signerPub +
            byteArrayOf(1) + sig +
            byteArrayOf(0) + nonceCompact + byteArrayOf(0) + modeByte +
            callBytes
    }
}
