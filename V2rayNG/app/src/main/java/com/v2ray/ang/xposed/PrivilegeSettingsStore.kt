package com.v2ray.ang.xposed

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Normalized, immutable view of the hidevpn privilege settings.
 *
 * Keeping normalization here makes persisted data, in-memory data and dedupe keys
 * agree on one canonical representation (package order/duplicates and prefix).
 */
internal data class PrivilegeSettingsConfig(
    val enabled: Boolean = false,
    val packages: Set<String> = emptySet(),
    val interfaceRenameEnabled: Boolean = false,
    val interfacePrefix: String = DEFAULT_PREFIX,
    val hideSelfPackage: Boolean = false,
) {
    fun serialize(): String = buildString {
        append("version=1\n")
        append("enabled=")
        append(if (enabled) "1" else "0")
        append('\n')
        append("rename=")
        append(if (interfaceRenameEnabled) "1" else "0")
        append('\n')
        append("prefix=")
        append(interfacePrefix)
        append('\n')
        append("hide_self=")
        append(if (hideSelfPackage) "1" else "0")
        append('\n')
        append("packages=")
        append(packages.sorted().joinToString(","))
        append('\n')
    }

    companion object {
        const val DEFAULT_PREFIX = "en"
        val DEFAULT = PrivilegeSettingsConfig()

        fun normalized(
            enabled: Boolean,
            packages: Collection<String>,
            interfaceRenameEnabled: Boolean,
            interfacePrefix: String,
            hideSelfPackage: Boolean,
        ): PrivilegeSettingsConfig {
            val normalizedPackages = packages.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSortedSet()
            return PrivilegeSettingsConfig(
                enabled = enabled,
                packages = Collections.unmodifiableSet(normalizedPackages),
                interfaceRenameEnabled = interfaceRenameEnabled,
                interfacePrefix = normalizePrefix(interfacePrefix),
                hideSelfPackage = hideSelfPackage,
            )
        }

        fun parse(text: String): PrivilegeSettingsConfig {
            var enabled = false
            var rename = false
            var prefix = DEFAULT_PREFIX
            var hideSelf = false
            var packages: Set<String> = emptySet()
            text.lineSequence().forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEach
                val idx = line.indexOf('=')
                if (idx <= 0) return@forEach
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                when (key) {
                    "enabled" -> enabled = value == "1" || value.equals("true", ignoreCase = true)
                    "rename" -> rename = value == "1" || value.equals("true", ignoreCase = true)
                    "prefix" -> prefix = value
                    "hide_self" -> hideSelf = value == "1" || value.equals("true", ignoreCase = true)
                    "packages" -> {
                        packages = if (value.isEmpty()) {
                            emptySet()
                        } else {
                            value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        }
                    }
                }
            }
            return normalized(enabled, packages, rename, prefix, hideSelf)
        }

        fun normalizePrefix(prefix: String): String {
            val trimmed = prefix.trim()
            if (trimmed.isEmpty()) {
                return DEFAULT_PREFIX
            }
            val filtered = buildString(trimmed.length) {
                for (ch in trimmed) {
                    if (ch.isLetterOrDigit() || ch == '_') {
                        append(ch)
                    }
                }
            }
            return if (filtered.isEmpty()) DEFAULT_PREFIX else filtered
        }
    }
}

/**
 * Atomic publication unit. The per-UID cache belongs to this snapshot, so an
 * in-flight lookup from an older snapshot can never write into the new snapshot.
 */
internal class PrivilegeSettingsSnapshot(
    val config: PrivilegeSettingsConfig,
    val generation: Long,
) {
    internal val uidCache = ConcurrentHashMap<Int, Boolean>()
}

/**
 * Lock-free reads, serialized initial load/update, immutable snapshots.
 * A changed update publishes one whole snapshot; unchanged updates return null.
 */
internal class PrivilegeSettingsState(
    initialConfig: PrivilegeSettingsConfig = PrivilegeSettingsConfig.DEFAULT,
) {
    private val lock = Any()

    @Volatile
    private var current = PrivilegeSettingsSnapshot(initialConfig, 0L)

    @Volatile
    private var loaded = false

    val snapshot: PrivilegeSettingsSnapshot get() = current

    fun isLoaded(): Boolean = loaded

    fun ensureLoaded(loader: () -> PrivilegeSettingsConfig): PrivilegeSettingsSnapshot {
        if (loaded) return current
        synchronized(lock) {
            if (!loaded) {
                val config = try {
                    loader()
                } catch (_: Throwable) {
                    PrivilegeSettingsConfig.DEFAULT
                }
                current = PrivilegeSettingsSnapshot(config, current.generation + 1)
                loaded = true
            }
            return current
        }
    }

    /**
     * @return newly published snapshot, or null when the normalized config is unchanged.
     */
    fun update(config: PrivilegeSettingsConfig): PrivilegeSettingsSnapshot? = synchronized(lock) {
        if (loaded && current.config == config) {
            return null
        }
        val next = PrivilegeSettingsSnapshot(config, current.generation + 1)
        current = next
        loaded = true
        next
    }

    fun isUidSelected(uid: Int, packagesForUid: (Int) -> List<String>): Boolean {
        val snapshot = current
        snapshot.uidCache[uid]?.let { return it }
        val selected = packagesForUid(uid).any { snapshot.config.packages.contains(it) }
        return snapshot.uidCache.putIfAbsent(uid, selected) ?: selected
    }
}

/**
 * Small pure file helper for the privilege settings: 0600 temp file in the
 * target directory, fsync, then rename over the destination. The NIO fallback
 * is reflective so older Android releases only ever need the direct rename.
 */
internal class PrivilegeSettingsFileStore(
    private val directory: File,
    private val fileName: String = "privilege_hidevpn.conf",
) {
    val file: File get() = File(directory, fileName)

    fun read(): PrivilegeSettingsConfig {
        val target = file
        if (!target.exists()) return PrivilegeSettingsConfig.DEFAULT
        return PrivilegeSettingsConfig.parse(target.readText(Charsets.UTF_8))
    }

    fun write(config: PrivilegeSettingsConfig) {
        val dir = directory
        var createdDir = false
        if (!dir.exists()) {
            if (!dir.mkdirs() && !dir.isDirectory) {
                throw IOException("Failed to create settings dir: ${dir.path}")
            }
            createdDir = true
        }
        if (!dir.isDirectory) {
            throw IOException("Settings dir is not a directory: ${dir.path}")
        }
        if (createdDir) {
            restrictOwnerOnly(dir, true)
        }

        val bytes = config.serialize().toByteArray(Charsets.UTF_8)
        val target = file
        val temp = File.createTempFile(".$fileName.", ".tmp", dir)
        try {
            restrictOwnerOnly(temp, false)
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            restrictOwnerOnly(temp, false)
            if (!replaceAtomically(temp, target)) {
                throw IOException("Failed to replace ${target.path} atomically")
            }
            restrictOwnerOnly(target, false)
        } finally {
            if (temp.exists()) {
                temp.delete()
            }
        }
    }

    private fun restrictOwnerOnly(target: File, directory: Boolean) {
        try {
            target.setExecutable(false, false)
            target.setReadable(false, false)
            target.setWritable(false, false)
        } catch (_: Throwable) {
        }
        try {
            if (directory) {
                target.setExecutable(true, true)
            }
            target.setReadable(true, true)
            target.setWritable(true, true)
        } catch (_: Throwable) {
        }
    }

    private fun replaceAtomically(temp: File, target: File): Boolean {
        if (temp.renameTo(target)) return true
        if (!target.exists()) return false
        // Windows' File.renameTo does not replace an existing destination.
        // Use NIO reflectively so this path stays safe on pre-N Android.
        return try {
            val pathClass = Class.forName("java.nio.file.Path")
            val copyOptionClass = Class.forName("java.nio.file.CopyOption")
            val filesClass = Class.forName("java.nio.file.Files")
            val move = filesClass.getMethod("move", pathClass, pathClass, copyOptionClass.arrayType())
            val toPath = File::class.java.getMethod("toPath")
            val source = toPath.invoke(temp)
            val destination = toPath.invoke(target)
            val options = Class.forName("java.nio.file.StandardCopyOption")
                .enumConstants
                ?.filterIsInstance<Enum<*>>()
                .orEmpty()
                .associateBy { it.name }

            val atomic = options["ATOMIC_MOVE"]
            val replace = options["REPLACE_EXISTING"]
            if (atomic != null && replace != null) {
                val pair = java.lang.reflect.Array.newInstance(copyOptionClass, 2)
                java.lang.reflect.Array.set(pair, 0, atomic)
                java.lang.reflect.Array.set(pair, 1, replace)
                try {
                    move.invoke(null, source, destination, pair)
                    return true
                } catch (_: Throwable) {
                }
            }
            if (replace != null) {
                val single = java.lang.reflect.Array.newInstance(copyOptionClass, 1)
                java.lang.reflect.Array.set(single, 0, replace)
                move.invoke(null, source, destination, single)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Bounded single-worker coalescing writer. Producers only publish the newest
 * pending value; the worker serializes disk writes and skips superseded ones.
 */
internal class CoalescingWriter<T : Any>(
    name: String,
    private val write: (T) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    },
) {
    private val lock = Object()
    private var pending: T? = null
    private var submittedSeq = 0L
    private var completedSeq = 0L
    private var scheduled = false
    private var closed = false

    fun submit(value: T) {
        var scheduleError: Throwable? = null
        synchronized(lock) {
            if (closed) return
            pending = value
            submittedSeq++
            if (!scheduled) {
                scheduled = true
                try {
                    executor.execute(::drain)
                } catch (t: Throwable) {
                    scheduled = false
                    pending = null
                    completedSeq = submittedSeq
                    scheduleError = t
                    lock.notifyAll()
                }
            }
        }
        scheduleError?.let { onError(it) }
    }

    private fun drain() {
        while (true) {
            var value: T? = null
            var seq = 0L
            synchronized(lock) {
                val next = pending
                if (next == null) {
                    scheduled = false
                    lock.notifyAll()
                    return
                }
                value = next
                seq = submittedSeq
                pending = null
            }
            try {
                write(value!!)
            } catch (t: Throwable) {
                try {
                    onError(t)
                } catch (_: Throwable) {
                }
            }
            synchronized(lock) {
                if (seq > completedSeq) completedSeq = seq
                if (pending == null) {
                    scheduled = false
                    lock.notifyAll()
                    return
                }
            }
        }
    }

    fun flush(timeoutMs: Long = 5_000L): Boolean {
        val deadline = if (timeoutMs > 0) {
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        } else {
            System.nanoTime()
        }
        synchronized(lock) {
            return awaitDrainedLocked(deadline)
        }
    }

    fun close(timeoutMs: Long = 5_000L): Boolean {
        val deadline = if (timeoutMs > 0) {
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        } else {
            System.nanoTime()
        }
        synchronized(lock) {
            closed = true
        }
        val drained = synchronized(lock) { awaitDrainedLocked(deadline) }
        if (!drained) {
            executor.shutdownNow()
            return false
        }
        executor.shutdown()
        return try {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) {
                executor.isTerminated
            } else {
                executor.awaitTermination(remaining, TimeUnit.NANOSECONDS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun awaitDrainedLocked(deadlineNanos: Long): Boolean {
        val target = submittedSeq
        while (completedSeq < target) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0) return false
            try {
                lock.wait(
                    remaining / 1_000_000L,
                    (remaining % 1_000_000L).toInt(),
                )
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }
}

object PrivilegeSettingsStore {
    private const val SETTINGS_DIR = "/data/system/v2rayng"
    private const val SETTINGS_FILE = "privilege_hidevpn.conf"
    private const val TAG = "PrivilegeSettingsStore"

    private val fileStore = PrivilegeSettingsFileStore(File(SETTINGS_DIR), SETTINGS_FILE)
    private val state = PrivilegeSettingsState()
    private val writer = CoalescingWriter<PrivilegeSettingsConfig>(
        name = "v2rayng-privilege-settings",
        write = { config -> fileStore.write(config) },
        onError = { error -> HookErrorStore.e(TAG, "Failed to write privilege settings file", error) },
    )

    private val appGlobalsClass by lazy { Class.forName("android.app.AppGlobals") }
    private val getPackageManagerMethod by lazy { appGlobalsClass.getMethod("getPackageManager") }
    @Volatile
    private var getPackagesForUidMethod: Method? = null

    private val currentHideSelfPackage: Boolean
        get() = state.snapshot.config.hideSelfPackage

    @Volatile
    var onUpdated: (() -> Unit)? = null

    fun update(
        enabled: Boolean,
        packages: Set<String>,
        interfaceRenameEnabled: Boolean,
        interfacePrefix: String,
        hideSelfPackage: Boolean = currentHideSelfPackage,
    ) {
        val config = PrivilegeSettingsConfig.normalized(
            enabled = enabled,
            packages = packages,
            interfaceRenameEnabled = interfaceRenameEnabled,
            interfacePrefix = interfacePrefix,
            hideSelfPackage = hideSelfPackage,
        )
        val snapshot = state.update(config) ?: return
        val committed = snapshot.config
        HookErrorStore.i(
            TAG,
            "PrivilegeSettings updated: enabled=${committed.enabled} size=${committed.packages.size} " +
                "rename=${committed.interfaceRenameEnabled} prefix=${committed.interfacePrefix} " +
                "hideSelf=${committed.hideSelfPackage} gen=${snapshot.generation}",
        )
        // State is visible before disk I/O; Binder callers never wait on the file system.
        writer.submit(committed)
        runCatching { onUpdated?.invoke() }
    }

    fun isEnabled(): Boolean = ensureLoaded().config.enabled

    fun shouldRenameInterface(): Boolean = ensureLoaded().config.interfaceRenameEnabled

    fun interfacePrefix(): String = ensureLoaded().config.interfacePrefix

    fun shouldHideSelfPackage(): Boolean = ensureLoaded().config.hideSelfPackage

    fun isPackageSelected(packageName: String): Boolean =
        ensureLoaded().config.packages.contains(packageName)

    fun isUidSelected(uid: Int): Boolean {
        ensureLoaded()
        return state.isUidSelected(uid, ::getPackagesForUid)
    }

    fun shouldHideUid(uid: Int): Boolean {
        if (!isEnabled()) {
            return false
        }
        return isUidSelected(uid)
    }

    /** Wait until settings published so far have been persisted or failed. */
    fun flush(timeoutMs: Long = 5_000L): Boolean = writer.flush(timeoutMs)

    /** Stop accepting settings updates, drain pending writes, and terminate the writer. */
    fun close(timeoutMs: Long = 5_000L): Boolean = writer.close(timeoutMs)

    private fun ensureLoaded(): PrivilegeSettingsSnapshot = state.ensureLoaded {
        val config = try {
            fileStore.read()
        } catch (e: Throwable) {
            HookErrorStore.e(TAG, "Failed to load privilege settings file", e)
            PrivilegeSettingsConfig.DEFAULT
        }
        HookErrorStore.i(
            TAG,
            "loaded privilege settings: enabled=${config.enabled} size=${config.packages.size} " +
                "rename=${config.interfaceRenameEnabled} prefix=${config.interfacePrefix} " +
                "hideSelf=${config.hideSelfPackage}",
        )
        config
    }

    private fun getPackagesForUid(uid: Int): List<String> {
        val pm = getPackageManager() ?: return emptyList()
        return try {
            val method = getPackagesForUidMethod ?: run {
                pm.javaClass.getMethod("getPackagesForUid", Int::class.javaPrimitiveType).also {
                    getPackagesForUidMethod = it
                }
            }
            val result = method.invoke(pm, uid)
            when (result) {
                is Array<*> -> result.filterIsInstance<String>()
                is List<*> -> result.filterIsInstance<String>()
                else -> emptyList()
            }
        } catch (e: Throwable) {
            HookErrorStore.e(TAG, "getPackagesForUid failed for uid=$uid", e)
            emptyList()
        }
    }

    private fun getPackageManager(): Any? = try {
        getPackageManagerMethod.invoke(null)
    } catch (e: Throwable) {
        HookErrorStore.e(TAG, "getPackageManager failed", e)
        null
    }
}
