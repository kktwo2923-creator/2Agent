package com.openminis.app.sandbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.sync.withLock
import com.openminis.app.data.FileMentionIndex
import com.openminis.app.data.MountedFoldersStore
import java.io.File
import java.util.TimeZone
import kotlin.math.abs
/** Legacy class name retained for source compatibility. This is the Android
 * path registry, not a process launcher. No Linux image or tracer. */
object PRootKernel {
    private const val TAG = "PhonePaths"
    @Volatile var isBooted: Boolean = false
        private set
    private val bootMutex = kotlinx.coroutines.sync.Mutex()
    val customEnvironment = java.util.concurrent.ConcurrentHashMap<String,String>()
    val bindMounts: MutableMap<String,String> = java.util.concurrent.ConcurrentHashMap()
    @Volatile
    private var legacySessionId: String? = null

    @Volatile
    private var legacyFilesDir: File? = null

    fun noteLegacySession(context: Context, sessionId: String) = noteLegacySession(context.filesDir, sessionId)

    internal fun noteLegacySession(filesDir: File, sessionId: String) {
        legacyFilesDir = filesDir
        legacySessionId = sessionId
    }

    /** How many times the legacy fallback answered (diagnostics / tests). */
    @Volatile
    var legacyResolveCount: Long = 0
        private set


    suspend fun boot(context: Context) {
        if (isBooted) return
        bootMutex.withLock {
            if (isBooted) return
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val app = context.applicationContext
                val tools = RootfsManager.getInstance(app).rootfsDir
                customEnvironment["TZ"] = posixTz()
                customEnvironment.putAll(systemProxyEnv(app))
                registerGlobalBindMounts(app)
                NativeOffloadServer.start(tools)
                isBooted = true
            }
        }
    }
    fun addBindMount(linuxPath: String, hostPath: String) {
        if (isPerSessionPath(linuxPath)) {
            // Would reintroduce last-writer-wins for every global reader.
            Log.e(TAG, "refusing per-session bind mount in the global table: $linuxPath -> $hostPath")
            return
        }
        bindMounts[linuxPath] = hostPath
    }

    /** True for `/var/minis/<attachments|offloads|workspace|browser>` and below. */
    fun isPerSessionPath(linuxPath: String): Boolean {
        if (!linuxPath.startsWith("/var/minis/")) return false
        val sub = linuxPath.removePrefix("/var/minis/").substringBefore('/')
        return sub in perSessionSubdirs
    }

    /**
     * Register the global (session-independent) Minis bind mounts so direct
     * file I/O tools (file_read, file_edit) can resolve
     * `/var/minis/{memory,skills,shared}/...` without needing PRoot to be
     * booted or any shell to have started. Safe to call repeatedly.
     */
    fun registerGlobalBindMounts(context: Context) {
        val globalBase = File(context.filesDir, "minis-global")
        // [T-mcp-integration-android] mcp-servers is global (like memory/skills):
        // binding it here makes the in-PRoot minis-mcp-cli read/write the SAME
        // servers.json the Android Settings UI does (host: minis-global/mcp-servers).
        // [FEAT-261103-02] docs (the Minis manual) rides the same list.
        SessionMounts.GLOBAL_SUBDIRS.forEach { subdir ->
            val hostDir = File(globalBase, subdir).also { it.mkdirs() }
            bindMounts["/var/minis/$subdir"] = hostDir.absolutePath
        }
        // [DOC-261106-05] /var/minis/docs is read-only inside PRoot too.
        MinisManual.configureReadOnly(context.filesDir)
    }

    fun removeBindMount(linuxPath: String) {
        bindMounts.remove(linuxPath)
    }

    fun clearBindMounts() {
        bindMounts.clear()
    }
    private const val MOUNTS_LINUX_PREFIX = "/var/minis/mounts/"

    // Sentinel in the read-only write-guard wrapper scripts so we can recognize
    // and remove our own wrappers (vs a user/busybox binary of the same name).
    private const val GUARD_MARKER = "minis-mount-readonly-guard"

    /**
     * Reference to the user-mounted folders store, set by [MinisApp] at
     * launch (the file is owned by T219-1 / worker A — we cannot touch it
     * from here, so we receive the instance via this setter instead of a
     * top-level singleton). Nullable: tools and the file-mention index
     * tolerate `null` and treat it as "no mounts".
     */
    @Volatile
    var mountedFoldersStore: MountedFoldersStore? = null

    /**
     * Reconcile [bindMounts] keys under `/var/minis/mounts/` with the
     * current snapshot of [mountedFoldersStore]. Removes stale entries,
     * adds new ones, updates host paths in place when the user re-points
     * a mount. Idempotent — call from boot + after every CRUD on the
     * store.
     *
     * Mounts whose tree URI doesn't decode to a POSIX path readable by
     * us (cloud-only providers, `Android/data/<otherPkg>` under strict
     * scoped storage, etc.) are skipped silently — surfacing an error
     * is the responsibility of the picker UI in T219-2.
     */
    fun applyMountedFoldersSnapshot(context: Context) {
        val store = mountedFoldersStore
        val desired: Map<String, String> = if (store == null) {
            emptyMap()
        } else {
            store.entries.value
                .mapNotNull { entry ->
                    val host = resolveTreeUriToHostPath(entry.treeUri, context) ?: return@mapNotNull null
                    "$MOUNTS_LINUX_PREFIX${entry.name}" to host
                }
                .toMap()
        }

        // Remove stale /var/minis/mounts/* keys not in desired.
        val stale = bindMounts.keys
            .filter { it.startsWith(MOUNTS_LINUX_PREFIX) }
            .filter { it !in desired }
        for (key in stale) bindMounts.remove(key)

        // Add or update.
        for ((linuxPath, hostPath) in desired) {
            bindMounts[linuxPath] = hostPath
        }

        materializeMountTargets(context, desired.keys)
    }
    private fun materializeMountTargets(context: Context, desiredLinuxPaths: Set<String>) {
        val rootfs = try {
            RootfsManager.getInstance(context).rootfsDir
        } catch (t: Throwable) {
            Log.w(TAG, "materializeMountTargets: rootfs not yet available: ${t.message}")
            return
        }
        val mountsRoot = File(rootfs, "var/minis/mounts").also { it.mkdirs() }

        // Create placeholder dirs for desired names.
        for (linuxPath in desiredLinuxPaths) {
            val name = linuxPath.removePrefix(MOUNTS_LINUX_PREFIX)
            File(mountsRoot, name).also { d ->
                if (!d.exists()) d.mkdirs()
            }
        }

        // Clean placeholder dirs that no longer correspond to a mount.
        val desiredNames = desiredLinuxPaths.map { it.removePrefix(MOUNTS_LINUX_PREFIX) }.toSet()
        mountsRoot.listFiles()?.forEach { f ->
            if (f.isDirectory && f.name !in desiredNames) {
                f.deleteRecursively()
            }
        }
    }

    fun isLinuxPathUnderReadOnlyMount(linuxPath: String): Boolean {
        if (!linuxPath.startsWith(MOUNTS_LINUX_PREFIX)) return false
        val store = mountedFoldersStore ?: return false
        val rest = linuxPath.removePrefix(MOUNTS_LINUX_PREFIX)
        val name = rest.substringBefore('/')
        if (name.isEmpty()) return false
        val entry = store.entries.value.firstOrNull { it.name == name } ?: return false
        return !entry.effectiveWritable
    }

    /**
     * Snapshot of mount roots for the @-mention index. Skips entries
     * whose tree URI doesn't resolve to a POSIX path on this device.
     */
    fun mountEntriesForIndex(context: Context): List<FileMentionIndex.MountEntry> {
        val store = mountedFoldersStore ?: return emptyList()
        return store.entries.value.mapNotNull { entry ->
            val host = resolveTreeUriToHostPath(entry.treeUri, context) ?: return@mapNotNull null
            FileMentionIndex.MountEntry(name = entry.name, root = File(host))
        }
    }

    /**
     * Decode a SAF tree URI (the `content://com.android.externalstorage.documents/tree/<volume>:<rel>`
     * form returned by `ACTION_OPEN_DOCUMENT_TREE`) into an absolute POSIX
     * path on the host filesystem so PRoot's `-b` flag can bind it. This
     * is "Option A" from the T219 spec: the dominant Obsidian-vault /
     * Downloads / DCIM use cases all live under `/storage/emulated/0` or
     * a removable volume's mount directory and are openable directly by
     * our app uid.
     *
     * Returns null when:
     *   - the URI is from a non-`externalstorage` provider (Drive,
     *     Dropbox, OneDrive — those have no POSIX path),
     *   - the volume id can't be resolved (rare — likely a removed
     *     SD card),
     *   - the resolved path doesn't exist or isn't readable by us
     *     (e.g. another app's `Android/data/<pkg>` under strict scoped
     *     storage).
     *
     * Workers A's later `MountedFolderCoordinator` will likely hoist
     * this exact algorithm into the data layer with a `resolvedHostPath`
     * cache field on `MountedFoldersStore.Entry`. Kept inline here so
     * T219-3 can ship before A finishes.
     */
    private fun resolveTreeUriToHostPath(treeUriString: String, context: Context): String? = try {
        val treeUri = Uri.parse(treeUriString)
        if (treeUri.authority != "com.android.externalstorage.documents") {
            null
        } else {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(':', limit = 2)
            val volumeId = parts.getOrNull(0).orEmpty()
            val relPath = parts.getOrNull(1).orEmpty()
            val volumeRoot = resolveVolumeRoot(volumeId, context)
            if (volumeRoot == null) {
                Log.w(TAG, "resolveTreeUriToHostPath: unknown volume '$volumeId' for $treeUriString")
                null
            } else {
                val candidate = if (relPath.isEmpty()) File(volumeRoot) else File(volumeRoot, relPath)
                // Diagnose the common "mounted folder reads empty" failure: the
                // resolved host dir exists but the app process (raw POSIX, via
                // proot) can't readdir it because the ROM only grants the
                // /mnt/runtime/default FUSE view. list() returning null == EACCES.
                if (candidate.exists() && candidate.canRead()) {
                    val childCount = candidate.list()?.size
                    if (childCount == null) {
                        Log.w(
                            TAG,
                            "resolveTreeUriToHostPath: host=${candidate.absolutePath} canRead=true " +
                                "but list() returned null (readdir EACCES / scoped-storage filtered) — " +
                                "mount will appear empty. ${storageAccessDiag(context)}",
                        )
                    } else {
                        Log.i(
                            TAG,
                            "resolveTreeUriToHostPath: host=${candidate.absolutePath} readable childCount=$childCount",
                        )
                    }
                    candidate.absolutePath
                } else {
                    Log.w(
                        TAG,
                        "resolveTreeUriToHostPath: host=${candidate.absolutePath} " +
                            "exists=${candidate.exists()} canRead=${candidate.canRead()} — bind skipped",
                    )
                    null
                }
            }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "resolveTreeUriToHostPath failed for $treeUriString: ${t.message}")
        null
    }

    /**
     * One-line summary of the app's effective external-storage access, for the
     * mount log trail. Explains *why* a resolved host dir might readdir empty:
     * on Android 11+ it's MANAGE_EXTERNAL_STORAGE; on Android 10 base ROMs
     * (HarmonyOS/EMUI) it's whether legacy READ_EXTERNAL_STORAGE was granted.
     */
    private fun storageAccessDiag(context: Context): String {
        val sdk = Build.VERSION.SDK_INT
        return when {
            sdk >= Build.VERSION_CODES.R ->
                "sdk=$sdk allFilesAccess=${Environment.isExternalStorageManager()}"
            else -> {
                val granted = context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                // Issue #118: Environment.isExternalStorageLegacy() is API 29.
                // This branch covers everything below R (30), so on our minSdk
                // 26..28 floor the unguarded call was a hard NoSuchMethodError —
                // and because it sits on the boot path it killed the process in
                // Application.onCreate, ~250ms restart loop, before any user data
                // was touched (hence "clear app data" not helping). Below 29 the
                // scoped-storage opt-out doesn't exist as a concept: storage is
                // unconditionally legacy, so report that statically.
                val legacyOptIn = if (sdk >= Build.VERSION_CODES.Q) {
                    Environment.isExternalStorageLegacy().toString()
                } else {
                    "n/a(pre-Q)"
                }
                "sdk=$sdk legacyStorageGranted=$granted legacyExtStorageOptIn=$legacyOptIn"
            }
        }
    }

    private fun resolveVolumeRoot(volumeId: String, context: Context): String? {
        if (volumeId.equals("primary", ignoreCase = true) || volumeId.isEmpty()) {
            return Environment.getExternalStorageDirectory()?.absolutePath
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return null
            for (volume in sm.storageVolumes) {
                if (volume.uuid?.equals(volumeId, ignoreCase = true) == true) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        return volume.directory?.absolutePath
                    }
                }
            }
        }
        return null
    }

    /**
     * Build a POSIX TZ string from the current system timezone.
     *
     * Matches iOS ISHShellExecutor.m:335-353 byte-for-byte:
     *   UTC+8:00 → "LCL-8"
     *   UTC+5:30 → "LCL-5:30"
     *   UTC-3:00 → "LCL+3"
     *
     * POSIX TZ sign is inverted relative to UTC offset, and we use the fixed
     * name "LCL" to avoid musl's confused parsing of abbreviations like
     * "GMT+8" (which contain an embedded sign).
     */
    fun posixTz(): String {
        val offsetMs = TimeZone.getDefault().getOffset(System.currentTimeMillis())
        val secs = offsetMs / 1000L
        val hrs = (secs / 3600).toInt()
        val mins = ((abs(secs) % 3600) / 60).toInt()
        // POSIX sign is reversed: UTC+8 → "LCL-8"
        val posixHrs = -hrs
        val sign = if (posixHrs >= 0) "+" else "-"
        return if (mins != 0) {
            "LCL$sign${abs(posixHrs)}:${"%02d".format(mins)}"
        } else {
            "LCL$sign${abs(posixHrs)}"
        }
    }

    /**
     * Recompute TZ and update customEnvironment. Returns the new TZ string.
     * Callers should also propagate the new value to live shells via
     * [ExecutionCoordinator.broadcastTimezoneChange].
     */
    fun updateTimezone(): String {
        val tz = posixTz()
        customEnvironment["TZ"] = tz
        Log.i(TAG, "Updated TZ=$tz")
        return tz
    }

    /**
     * Env-variable keys for HTTP proxy injection. All six are always set as a
     * block — even when no system proxy is configured the values are empty
     * strings, which (a) signals "no proxy" to curl/wget/pip/npm (they treat
     * empty as unset) and (b) lets a proxy-disabled transition overwrite any
     * previously exported value in a live shell without a separate `unset`.
     */
    private val PROXY_KEYS = listOf(
        "http_proxy", "https_proxy",
        "HTTP_PROXY", "HTTPS_PROXY",
        "no_proxy", "NO_PROXY",
    )

    /** Standard bypass list for localhost traffic — matches the `curl` convention. */
    private const val PROXY_NO_PROXY = "localhost,127.0.0.1,::1"

    /**
     * Read the system HTTP proxy configuration and produce the env-var block
     * to inject into every sandboxed process. Returns all six keys even when
     * no proxy is set (values are empty strings) so callers can unconditionally
     * `export` the block and get the right behavior on both transitions:
     *
     *   proxy set → values carry http://host:port
     *   proxy unset → values are empty, tools fall back to direct connection
     */
    fun systemProxyEnv(context: Context): Map<String, String> {
        val proxyUri = try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val info = cm?.defaultProxy
            if (info != null && info.host.isNotBlank() && info.port > 0) {
                "http://${info.host}:${info.port}"
            } else {
                ""
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read system proxy: ${t.message}")
            ""
        }

        val out = linkedMapOf<String, String>()
        for (key in PROXY_KEYS) {
            out[key] = when (key) {
                "no_proxy", "NO_PROXY" -> if (proxyUri.isNotEmpty()) PROXY_NO_PROXY else ""
                else -> proxyUri
            }
        }
        return out
    }

    /**
     * Recompute proxy env vars and update customEnvironment. Returns the map
     * that was written so callers can propagate to live shells via
     * [ExecutionCoordinator.broadcastProxyChange].
     */
    fun updateProxy(context: Context): Map<String, String> {
        val env = systemProxyEnv(context)
        customEnvironment.putAll(env)
        val hasProxy = env["http_proxy"].orEmpty().isNotEmpty()
        Log.i(TAG, "Updated proxy — ${if (hasProxy) "active=${env["http_proxy"]}" else "cleared"}")
        return env
    }

    private val perSessionSubdirs = SessionMounts.SESSION_SUBDIRS.toSet()
    private fun inside(base:File, rel:String):File? {
        val path = if (rel.isEmpty()) base else File(base,rel)
        if (rel.isEmpty()) return path
        return runCatching { val root=base.canonicalFile; val dest=path.canonicalFile
            path.takeIf { dest==root || dest.path.startsWith(root.path+"/") }
        }.getOrNull()
    }
    fun resolveSessionHostPath(sessionId:String,linuxPath:String,context:Context): File? {
        if (linuxPath.isBlank()) return null
        if (!linuxPath.startsWith('/')) return inside(HostPaths.workspace(context,sessionId),linuxPath)
        if (!isPerSessionPath(linuxPath)) return resolveHostPath(linuxPath)
        val rest=linuxPath.removePrefix("/var/minis/")
        return inside(SessionMounts.sessionDir(context.filesDir,sessionId,rest.substringBefore('/')), rest.substringAfter('/',""))
    }
    fun resolveHostPath(linuxPath:String):File? {
        if(!linuxPath.startsWith('/') || linuxPath.indexOf('\u0000')>=0) return null
        if (linuxPath == "/var/minis" || linuxPath == "/var/minis/mounts" || linuxPath == "/var") return null
        if(!linuxPath.startsWith("/var/minis/")) return File(linuxPath)
        val mount=bindMounts.keys.filter { linuxPath==it || linuxPath.startsWith("$it/") }.maxByOrNull { it.length }
        if (mount != null) return inside(File(bindMounts[mount] ?: return null),linuxPath.removePrefix(mount).trimStart('/'))
        if (isPerSessionPath(linuxPath)) {
            val sid=legacySessionId ?: return null
            val files=legacyFilesDir ?: return null
            val rest=linuxPath.removePrefix("/var/minis/")
            return inside(SessionMounts.sessionDir(files,sid,rest.substringBefore('/')),rest.substringAfter('/',""))
        }
        return null
    }
}
