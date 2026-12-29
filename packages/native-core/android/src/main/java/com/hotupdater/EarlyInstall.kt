package com.hotupdater

import kotlinx.coroutines.Deferred
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * A patch run started before the install knows its plan. Its result is used
 * only when the verified manifest names the hash its bytes have.
 */
internal class EarlyPatch(
    val output: File,
) {
    private val latest = AtomicReference<DownloadProgress?>()

    @Volatile
    private var listener: ((DownloadProgress) -> Unit)? = null

    /** The SHA-256 of the bytes at [output], or null when the patch gave no file. */
    lateinit var outputHash: Deferred<String?>

    /** Keeps the last progress for a listener that comes later. */
    fun report(progress: DownloadProgress) {
        latest.set(progress)
        listener?.invoke(progress)
    }

    suspend fun await(onProgress: (DownloadProgress) -> Unit): String? {
        if (!outputHash.isCompleted) {
            listener = onProgress
            latest.get()?.let(onProgress)
        }
        return outputHash.await()
    }
}

/** What an install starts while its manifest downloads. */
internal class EarlyInstall(
    val patches: MutableMap<String, EarlyPatch> = mutableMapOf(),
) {
    /** A copied file's size and the SHA-256 of its bytes. */
    class CopiedFile(
        val size: Long,
        val hash: String,
    )

    /** Files copied from the running bundle, by asset path. */
    var copies: Deferred<Map<String, CopiedFile>>? = null
}
