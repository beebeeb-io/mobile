package io.beebeeb.drive.live.system

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.StatFs
import io.beebeeb.drive.core.CacheKind
import io.beebeeb.drive.core.CacheUse
import io.beebeeb.drive.core.DriveError
import io.beebeeb.drive.core.StorageLocation
import io.beebeeb.drive.core.UsageSlice
import io.beebeeb.drive.live.DriveLive
import io.beebeeb.drive.live.files.FileCore
import io.beebeeb.drive.live.LiveContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Whether the phone has a reachable network and whether the default one is mobile data. One monitor per process,
 * shared by settings (speed test, upload choice) and system (the online flag of the screens).
 */
internal class LocalNetwork(app: Application) {
    private val manager = app.getSystemService(ConnectivityManager::class.java)
    private val _online = MutableStateFlow(true)
    private val _onMobileData = MutableStateFlow(false)
    val online: StateFlow<Boolean> = _online.asStateFlow()
    val onMobileData: StateFlow<Boolean> = _onMobileData.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { update(network) }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { update(network) }
        override fun onLost(network: Network) { update(manager?.activeNetwork) }
    }

    init {
        update(manager?.activeNetwork)
        try {
            manager?.registerDefaultNetworkCallback(callback)
        } catch (_: RuntimeException) {
            // Without the network permission the state stays as read once.
        }
    }

    private fun update(network: Network?) {
        val caps = if (network == null || manager == null) null else manager.getNetworkCapabilities(network)
        _online.value = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        _onMobileData.value = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
    }
}

internal object Networks {
    @Volatile private var monitor: LocalNetwork? = null

    fun of(app: Application): LocalNetwork {
        monitor?.let { return it }
        return synchronized(this) { monitor ?: LocalNetwork(app).also { monitor = it } }
    }
}

internal object FreeSpace {
    /** Bytes free for ordinary use on the volume that holds [dir]; null when it cannot be read. */
    fun on(dir: File): Long? = try {
        StatFs(dir.path).availableBytes
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** The cache folders on this phone, their sizes, clearing them, and the storage locations the server lists. */
internal class PhoneStorage(private val c: LiveContext) {
    private fun cacheDirs(uid: String): Map<CacheKind, File> {
        val cache = c.cacheDir(uid)
        return linkedMapOf(
            CacheKind.Thumbnails to File(cache, "thumbs"),
            CacheKind.Previews to File(cache, "photo-previews-v1"),
            CacheKind.Offline to c.dir("offline", uid),
            CacheKind.Temporary to File(cache, "core"),
        )
    }

    suspend fun cacheUse(): List<CacheUse> = withContext(Dispatchers.IO) {
        val uid = c.userId ?: return@withContext CacheKind.entries.map { CacheUse(it, 0L) }
        val cache = c.cacheDir(uid)
        cacheDirs(uid).map { (kind, dir) ->
            CacheUse(kind, if (kind == CacheKind.Temporary) temporaryBytes(cache) else sizeOf(dir))
        }
    }

    /** Core's own caches are emptied by core, so its index stays right. */
    suspend fun clear(kind: CacheKind) {
        val uid = c.userId ?: return
        when (kind) {
            CacheKind.Temporary -> {
                val h = FileCore.of(c).handles()
                c.core { h.downloads.clearCache() }
                withContext(Dispatchers.IO) { runCatching { File(c.cacheDir(uid), "open").deleteRecursively() } }
            }
            CacheKind.Thumbnails -> { val h = FileCore.of(c).handles(); c.core { h.thumbnails?.clear() }; Unit }
            CacheKind.Offline -> {
                val files = DriveLive.services.files
                for (item in files.offlineItems()) files.setOffline(item.id, false)
            }
            CacheKind.Previews -> withContext(Dispatchers.IO) {
                val dir = cacheDirs(uid).getValue(kind)
                if (dir.exists() && !deleteChildren(dir)) {
                    throw DriveError(DriveError.Kind.Other, "Couldn't clear everything on this phone.", "cache_clear")
                }
            }
        }
    }

    suspend fun downloadedBytes(): Long = withContext(Dispatchers.IO) {
        c.userId?.let { temporaryBytes(c.cacheDir(it)) } ?: 0L
    }

    /** Core's downloads, the readable copies in cache/open, and files directly in the account's cache folder. */
    private fun temporaryBytes(cache: File): Long {
        val direct = cache.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        return direct + sizeOf(File(cache, "open"))
    }

    suspend fun usage(): List<UsageSlice> {
        val store = c.openStore()
        val trashed = trashedBytes()
        val (used, kinds) = c.core {
            val files = c.client.files()
            files.storageUsage().usedBytes to files.storageByKind(store)
        }
        val photos = (kinds.photos.bytes + kinds.videos.bytes).toLong()
        val documents = (kinds.documents.bytes + kinds.other.bytes).toLong()
        val backups = kinds.backups.bytes.toLong()
        // What the account uses and no kind explains: Trash first, then the rest.
        val rest = (used - photos - documents - backups).coerceAtLeast(0L)
        val trash = minOf(trashed, rest)
        return listOf(
            UsageSlice("Photos", photos),
            UsageSlice("Files", documents),
            UsageSlice("Backups", backups),
            UsageSlice("Trash", trash),
            UsageSlice("Other storage", rest - trash),
        ).filter { it.bytes > 0 }
    }

    private suspend fun trashedBytes(): Long {
        var total = 0L
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        while (true) {
            val page = c.core { c.client.files().listPage(null, true, cursor, FileCore.SERVER_PAGE) }
            for (record in c.core { page.records() }) {
                if (!record.isFolder) total += record.sizeBytes.toLong()
            }
            val next = c.core { page.nextCursor() }
            if (next == null || !seen.add(next)) break
            cursor = next
        }
        return total
    }

    suspend fun locations(): List<StorageLocation> {
        val body = try {
            c.http.json("GET", "/api/v1/me/region")
        } catch (e: DriveError) {
            if (e.kind == DriveError.Kind.NotFound) c.http.json("GET", "/api/v1/storage-regions") else throw e
        }
        return parseLocations(body)
    }

    private fun parseLocations(body: JSONObject): List<StorageLocation> {
        val choices = body.optJSONArray("choices") ?: body.optJSONArray("regions") ?: JSONArray()
        val preferred = if (body.isNull("preferred_region")) null else body.optString("preferred_region").takeIf { it.isNotEmpty() }
        val strict = body.optBoolean("region_strict", false)
        val out = mutableListOf<StorageLocation>()
        for (i in 0 until choices.length()) {
            val row = choices.optJSONObject(i) ?: continue
            val kind = row.optString("kind")
            if (kind.isNotEmpty() && kind != "region" && kind != "country") continue
            val id = row.optString("id")
            if (id.isEmpty()) continue
            val name = row.optString("name").takeIf { it.isNotEmpty() } ?: id
            val status = row.optString("status")
            val selectable = if (row.has("selectable")) row.optBoolean("selectable", true) else true
            val isDefault = row.optBoolean("is_default", false)
            val selected = if (preferred != null) id == preferred else isDefault
            out.add(
                StorageLocation(
                    id = id,
                    name = name,
                    selected = selected,
                    isDefault = isDefault,
                    comingSoon = (status.isNotEmpty() && status != "live") || !selectable,
                    isCountry = kind == "country",
                    note = if (selected && strict) "\"Only store in $name\" is on." else null,
                )
            )
        }
        return out
    }

    private fun sizeOf(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { file -> if (file.isFile) total += file.length() }
        return total
    }

    private fun deleteChildren(dir: File): Boolean {
        val children = dir.listFiles() ?: return true
        var ok = true
        for (child in children) if (!child.deleteRecursively()) ok = false
        return ok
    }
}
