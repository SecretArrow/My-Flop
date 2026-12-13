package com.flop.airdrop.engine

/**
 * Interop lease (v1.9): engine memakai `lease?.withNetworkOrDirect(...)`
 * supaya call-site tanpa lease (unit test lama / konstruktor default null)
 * tetap berjalan langsung tanpa perubahan perilaku.
 */
suspend fun <T> NetworkLease?.withNetworkOrDirect(
    task: String,
    block: suspend () -> T,
): T = if (this == null) block() else withNetwork(task, block)
