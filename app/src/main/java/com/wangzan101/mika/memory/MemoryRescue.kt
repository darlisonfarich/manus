package com.wangzan101.mika.memory

import com.wangzan101.mika.core.memory.MemoryItem
import com.wangzan101.mika.core.memory.MemoryPersistence
import com.wangzan101.mika.core.memory.ProfileBackend
import com.wangzan101.mika.core.memory.ProfileEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * A place that survives uninstalling the app, in named entries of at most [maxBytes] each. In the app it is the Block
 * Store ([BlockStoreKeyedVault]), the same place the link's rescue copy already proved to survive on the POCO (05/12);
 * in tests, a fake. Every call may throw (no Google Play services, no answer in time): the caller treats it as
 * "unavailable", never as "no copy".
 */
internal interface KeyedVault {
    val maxBytes: Int
    fun read(keys: List<String>, timeoutMs: Long): Map<String, ByteArray>
    fun write(key: String, bytes: ByteArray)
    fun delete(keys: List<String>)
}

@Serializable
internal data class MemorySnapshot(val v: Int = 1, val memory: List<MemoryItem> = emptyList(), val profile: List<ProfileEntry> = emptyList())

/**
 * Build 69: Mika's memory and profile survive uninstalling and reinstalling (on 05/12 the uninstall of build 65 left
 * Mika with nothing: allowBackup is false and the link's rescue copy carries only the link).
 *
 * The memory and profile files are encrypted with an Android Keystore key, which an uninstall destroys, so a copy of
 * the files would be unreadable: the copy is the decrypted lists, gzipped, in the vault (on the device, encrypted by
 * the system, not backed up to the cloud). It is rewritten after every save of either file ([requestMirror]), read
 * once per process, and restored only into a file that does not exist yet (a fresh install): a memory the owner
 * cleared on this install is an existing, empty file and never comes back. "Clear all" deletes the copy first ([clear]).
 *
 * [localMemory] and [localProfile] read the current files (null when they cannot be read now): the copy is always
 * built from what is on disk, never from half of it. A side whose file does not exist yet ([memoryPresent],
 * [profilePresent] false: a fresh install that has restored only the other side so far, or a broken file just set
 * aside) keeps what the copy already holds for it, so restoring the profile can never empty the memory in the copy.
 */
internal class MemoryRescue(
    private val vault: () -> KeyedVault?,
    private val localMemory: () -> List<MemoryItem>?,
    private val localProfile: () -> List<ProfileEntry>?,
    private val memoryPresent: () -> Boolean = { true },
    private val profilePresent: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
    /** The Block Store refuses to be awaited on the main thread; a first read from there runs on its own thread and is waited for. */
    private val onMainThread: () -> Boolean = { false },
    private val executor: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "memory-rescue").apply { isDaemon = true } },
) {
    private var fetched = false
    /** The copy could not be read in this process: never overwrite it then, it may hold what a fresh install lost. */
    private var fetchFailed = false
    private var saved: MemorySnapshot? = null
    @Volatile private var lastDigest: String? = null
    /** The generation of the copy in the vault (0 or 1); the next copy goes under the other one. */
    @Volatile private var lastGen: Int? = null
    private val pending = AtomicBoolean(false)

    /** The copy in the vault, read once per process; null when there is none or it cannot be read. */
    @Synchronized fun fetch(): MemorySnapshot? {
        if (!fetched) {
            fetched = true
            saved = try {
                if (onMainThread()) {
                    val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "memory-rescue-read").apply { isDaemon = true } }
                    try { reader.submit(Callable { read() }).get(READ_TIMEOUT_MS + 1_000L, TimeUnit.MILLISECONDS) } finally { reader.shutdown() }
                } else {
                    read()
                }
            } catch (e: Exception) {
                log("memory rescue: read unavailable ${e.javaClass.simpleName}")
                fetchFailed = true
                null
            }
        }
        return saved
    }

    /** Rewrites the copy from the files on disk, off the caller's thread; requests that pile up while one runs become one. */
    fun requestMirror() {
        if (!pending.compareAndSet(false, true)) return
        executor.execute {
            pending.set(false)
            mirrorNow()
        }
    }

    internal fun mirrorNow() {
        fetch()
        if (synchronized(this) { fetchFailed }) { log("memory rescue: mirror skipped (copy unreadable in this process)"); return }
        val kept = synchronized(this) { saved }
        val memory = if (runCatching { memoryPresent() }.getOrDefault(false)) runCatching { localMemory() }.getOrNull() else kept?.memory.orEmpty()
        val profile = if (runCatching { profilePresent() }.getOrDefault(false)) runCatching { localProfile() }.getOrNull() else kept?.profile.orEmpty()
        if (memory == null || profile == null) { log("memory rescue: mirror skipped (files unreadable now)"); return }
        try { write(MemorySnapshot(memory = memory, profile = profile)) }
        catch (e: Exception) { log("memory rescue: write unavailable ${e.javaClass.simpleName}") }
    }

    /**
     * "Clear all": the copy goes before the files do, so nothing can bring them back. It goes once now and once more
     * behind any mirror already queued, which may have read the files before they were wiped.
     */
    fun clear() {
        deleteCopy()
        executor.execute { deleteCopy() }
    }

    @Synchronized private fun deleteCopy() {
        fetched = true
        fetchFailed = false
        saved = null
        lastDigest = null
        lastGen = null
        try { vault()?.delete(listOf(META) + allChunkKeys()) }
        catch (e: Exception) { log("memory rescue: clear unavailable ${e.javaClass.simpleName}") }
    }

    @Synchronized private fun write(snapshot: MemorySnapshot) {
        val v = vault() ?: return
        val gz = gzip(json.encodeToString(MemorySnapshot.serializer(), snapshot).toByteArray(Charsets.UTF_8))
        val digest = sha256(gz)
        if (digest == lastDigest) return
        val chunks = gz.toList().chunked(v.maxBytes).map { it.toByteArray() }
        if (chunks.size > MAX_CHUNKS) {
            log("memory rescue: too_large bytes=${gz.size} items=${snapshot.memory.size}+${snapshot.profile.size}")
            return
        }
        // The new copy goes under the other generation's keys and the meta switches to it only once every chunk is in:
        // a write that fails halfway leaves the meta on the old copy, whole.
        val gen = if (lastGen == 0) 1 else 0
        chunks.forEachIndexed { i, bytes -> v.write(chunkKey(gen, i), bytes) }
        v.write(META, "$VERSION;${chunks.size};$digest;$gen".toByteArray(Charsets.UTF_8))
        lastGen = gen
        val stale = (chunks.size until MAX_CHUNKS).map { chunkKey(gen, it) } + (0 until MAX_CHUNKS).map { chunkKey(1 - gen, it) }
        runCatching { v.delete(stale) }
        lastDigest = digest
        saved = snapshot
        log("memory rescue: mirrored items=${snapshot.memory.size}+${snapshot.profile.size} bytes=${gz.size} chunks=${chunks.size}")
    }

    private fun read(): MemorySnapshot? {
        val v = vault() ?: return null
        val got = v.read(listOf(META) + allChunkKeys(), READ_TIMEOUT_MS)
        val meta = got[META]?.toString(Charsets.UTF_8) ?: return null
        val parts = meta.split(';')
        val count = parts.getOrNull(1)?.toIntOrNull()
        val gen = parts.getOrNull(3)?.toIntOrNull()
        if (parts.size != 4 || parts[0] != VERSION || count == null || count !in 1..MAX_CHUNKS || gen == null || gen !in 0..1) {
            log("memory rescue: unknown copy ignored"); return null
        }
        val out = ByteArrayOutputStream()
        for (i in 0 until count) out.write(got[chunkKey(gen, i)] ?: run { log("memory rescue: incomplete copy ignored"); return null })
        val gz = out.toByteArray()
        if (sha256(gz) != parts[2]) { log("memory rescue: damaged copy ignored"); return null }
        lastDigest = parts[2]
        lastGen = gen
        return json.decodeFromString(MemorySnapshot.serializer(), gunzip(gz).toString(Charsets.UTF_8))
    }

    companion object {
        const val META = "manus_mika_memory_v1"
        const val VERSION = "2"
        /**
         * Chunks of 4 KiB per generation (gzipped: far more than Mika's own full-memory budget). Two generations plus
         * the meta plus the link's one entry stay within Block Store's 16 entries.
         */
        const val MAX_CHUNKS = 7
        const val READ_TIMEOUT_MS = 5_000L

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun chunkKey(gen: Int, i: Int) = "${META}_${gen}_$i"
        private fun allChunkKeys() = (0..1).flatMap { g -> (0 until MAX_CHUNKS).map { chunkKey(g, it) } }

        private fun gzip(bytes: ByteArray): ByteArray =
            ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(bytes) } }.toByteArray()

        private fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/** The memory file, restored from [rescue] on a fresh install and mirrored to it after every save. */
internal class RescuedMemoryPersistence(
    private val inner: MemoryPersistence,
    private val file: File,
    private val rescue: MemoryRescue,
) : MemoryPersistence {
    override fun load(): List<MemoryItem> {
        if (!file.exists()) {
            val items = rescue.fetch()?.memory.orEmpty()
            if (items.isNotEmpty()) {
                inner.save(items)
                return items
            }
            return inner.load()
        }
        return inner.load().also { rescue.requestMirror() }
    }

    override fun save(items: List<MemoryItem>) {
        inner.save(items)
        rescue.requestMirror()
    }
}

/** The profile file, the same way as [RescuedMemoryPersistence]. */
internal class RescuedProfileBackend(
    private val inner: ProfileBackend,
    private val file: File,
    private val rescue: MemoryRescue,
) : ProfileBackend {
    override fun read(): List<ProfileEntry> {
        if (!file.exists()) {
            val entries = rescue.fetch()?.profile.orEmpty()
            if (entries.isNotEmpty()) {
                inner.write(entries)
                return entries
            }
        }
        return inner.read()
    }

    override fun write(entries: List<ProfileEntry>) {
        inner.write(entries)
        rescue.requestMirror()
    }
}
