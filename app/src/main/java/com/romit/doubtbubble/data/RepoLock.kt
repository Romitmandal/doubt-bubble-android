package com.romit.doubtbubble.data

/**
 * Shared process-wide lock guarding reads/writes across DoubtRepository and VaultRepository
 * so UI actions and embedded Local MCP Bridge HTTP threads cannot race or deadlock.
 */
object RepoLock {
    val LOCK = Any()
}
