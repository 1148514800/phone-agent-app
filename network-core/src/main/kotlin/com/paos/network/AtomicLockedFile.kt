package com.paos.network

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Cross-process & multi-thread safe atomic file storage using:
 * 1. In-JVM [ReentrantLock] per canonical path (prevents [java.nio.channels.OverlappingFileLockException]).
 * 2. Cross-process OS advisory [FileChannel.lock] on a dedicated `.lock` file.
 * 3. Same-directory temp file write + `fsync` + POSIX `0600` permissions + `ATOMIC_MOVE`.
 *
 * Guarantees:
 * - Concurrent writers across processes (e.g., Mac CLI vs. Desktop Gateway) NEVER lose updates or resurrect revoked peers.
 * - Readers NEVER observe half-written JSON.
 * - Persistence failures throw immediately so callers enforce default-deny rather than silently continuing.
 */
object AtomicLockedFile {
    private val jvmLocks = ConcurrentHashMap<String, ReentrantLock>()

    private fun lockFor(target: File): ReentrantLock {
        val key = target.absoluteFile.normalize().path
        return jvmLocks.computeIfAbsent(key) { ReentrantLock() }
    }

    private fun lockFileFor(target: File): File =
        File(target.parentFile, "${target.name}.lock")

    fun readTextLocked(target: File): String? {
        val jvmLock = lockFor(target)
        return jvmLock.withLock {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) return@withLock null
            val lf = lockFileFor(target)
            FileChannel.open(lf.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                ch.lock().use {
                    if (!target.exists()) return@withLock null
                    target.readText(Charsets.UTF_8)
                }
            }
        }
    }

    /**
     * Atomically reads the latest persisted content on disk under an exclusive cross-process lock,
     * runs [transform] to compute the next state + serialized text, writes to a `0600` temp file with `fsync`,
     * and atomically replaces [target].
     *
     * If writing fails, throws [java.io.IOException] without mutating [target].
     */
    fun <T> updateAtomically(
        target: File,
        transform: (currentRawOnDisk: String?) -> Pair<T, String>
    ): T {
        val jvmLock = lockFor(target)
        return jvmLock.withLock {
            target.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw java.io.IOException("Failed to create parent directory: ${parent.absolutePath}")
                }
                DeviceCertificateGenerator.setPosixPermissionsQuietly(parent, "rwx------")
            }
            val lf = lockFileFor(target)
            FileChannel.open(lf.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                ch.lock().use {
                    DeviceCertificateGenerator.setPosixPermissionsQuietly(lf, "rw-------")
                    val currentRaw = if (target.exists()) target.readText(Charsets.UTF_8) else null
                    val (result, newContent) = transform(currentRaw)
                    writeAtomicTempAndMove(target, newContent)
                    result
                }
            }
        }
    }

    private fun writeAtomicTempAndMove(target: File, content: String) {
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            DeviceCertificateGenerator.setPosixPermissionsQuietly(tmp, "rw-------")
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            DeviceCertificateGenerator.setPosixPermissionsQuietly(target, "rw-------")
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }
}
