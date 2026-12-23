package com.fem.linexa.service.distro

import android.content.Context
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.distro.DistroCatalog
import com.fem.linexa.domain.distro.DistroManifest
import com.fem.linexa.domain.distro.LrsCatalogConfig
import com.fem.linexa.domain.distro.LrsCatalogParser
import com.fem.linexa.domain.version.AppVersionProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The app's single source of installable distros.
 *
 * Order of authority:
 *  1. the last catalog document that was fetched and validated (cached in
 *     internal storage, so it survives process death and works offline);
 *  2. the bundled [DistroCatalog] entries for every distribution family the
 *     catalog does not publish at all.
 *
 * A valid catalog document is authoritative for the families it publishes: an
 * artifact that is draft, deprecated, under-validated, malformed, or built for
 * another architecture is simply absent. It is never silently replaced by a
 * bundled entry with the same id, because that would install a different
 * artifact than the one the publisher's catalog named.
 *
 * Families the catalog is silent about keep their bundled entries, so adding a
 * verified catalog for one distribution does not remove the others from the
 * picker.
 *
 * Refreshes are fail-soft: a network or parse failure keeps the last-known-good
 * document. Nothing is uploaded or mutated outside the app's private storage.
 */
@Singleton
class LrsCatalogRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val textFetcher: SimpleHttpTextFetcher,
    private val appVersionProvider: AppVersionProvider
) {

    private val cacheDir = File(context.filesDir, CACHE_DIR_NAME)
    private val cacheFile = File(cacheDir, CACHE_FILE_NAME)
    // Variant builds append suffixes such as "-lab"; the catalog's
    // min_app_version is dotted numeric, so compare the numeric base.
    private val parser = LrsCatalogParser(appVersionProvider.versionName?.substringBefore('-'))
    private val refreshMutex = Mutex()

    private val _installable = MutableStateFlow(loadInitialCatalog())
    val installable: StateFlow<List<DistroManifest>> = _installable.asStateFlow()

    @Volatile
    private var lastRefreshAttemptAtMillis: Long = 0L

    fun findById(id: String): DistroManifest? =
        _installable.value.firstOrNull { it.selectionId == id }
            // A workspace installed before `entry_id` existed records only the
            // family id; the parser orders the family's preferred release
            // first, so this resolves to a sensible single entry.
            ?: _installable.value.firstOrNull { it.id == id }

    /**
     * Refresh when the cached document is older than [LrsCatalogConfig.REFRESH_INTERVAL_MS].
     * A blank catalog URL means the first linexa-rootfs release has not been
     * published yet: the app stays on its bundled catalog and makes no request.
     */
    suspend fun refreshIfStale(catalogUrl: String = LrsCatalogConfig.CATALOG_URL) {
        if (catalogUrl.isBlank()) return
        val now = System.currentTimeMillis()
        val cachedAt = cacheFile.lastModified().takeIf { it > 0L } ?: 0L
        if (now - cachedAt < LrsCatalogConfig.REFRESH_INTERVAL_MS) return
        if (now - lastRefreshAttemptAtMillis < RETRY_BACKOFF_MS) return
        refresh(catalogUrl)
    }

    /** Fetch, validate, cache, and publish a catalog. Returns true when it was accepted. */
    suspend fun refresh(catalogUrl: String = LrsCatalogConfig.CATALOG_URL): Boolean {
        if (catalogUrl.isBlank()) return false
        return refreshMutex.withLock {
            lastRefreshAttemptAtMillis = System.currentTimeMillis()
            val raw = try {
                // A full catalog can exceed the 1 MiB sidecar cap; 4 MiB still
                // bounds a malicious response while allowing ~1,000 assets.
                textFetcher.getText(catalogUrl, maxBodyBytes = MAX_CATALOG_BYTES)
            } catch (e: Exception) {
                Logger.w(TAG, "Catalog fetch failed ($catalogUrl): ${e.message}; keeping last-known-good")
                return@withLock false
            }
            val parsed = parser.parse(raw).getOrElse { error ->
                Logger.w(TAG, "Catalog rejected ($catalogUrl): ${error.message}; keeping last-known-good")
                return@withLock false
            }
            if (parsed.problems.isNotEmpty()) {
                parsed.problems.forEach { Logger.w(TAG, "Catalog entry rejected: $it") }
            }
            withContext(Dispatchers.IO) {
                runCatching { writeCache(raw) }
                    .onFailure { Logger.w(TAG, "Could not persist catalog cache: ${it.message}") }
            }
            _installable.value = mergeWithBundled(parsed.entries)
            Logger.i(
                TAG,
                "Catalog accepted: ${parsed.entries.size} installable artifact(s), " +
                    "${parsed.declaredIds.size} declared id(s), " +
                    "${_installable.value.size} offered in total"
            )
            true
        }
    }

    private fun loadInitialCatalog(): List<DistroManifest> {
        if (!cacheFile.isFile) return DistroCatalog.installable
        val raw = runCatching { cacheFile.readText() }.getOrElse {
            Logger.w(TAG, "Could not read cached catalog: ${it.message}")
            return DistroCatalog.installable
        }
        val parsed = parser.parse(raw).getOrElse {
            Logger.w(TAG, "Cached catalog rejected: ${it.message}")
            return DistroCatalog.installable
        }
        if (parsed.problems.isNotEmpty()) {
            parsed.problems.forEach { Logger.w(TAG, "Cached catalog entry rejected: $it") }
        }
        return mergeWithBundled(parsed.entries)
    }

    private fun writeCache(raw: String) {
        cacheDir.mkdirs()
        val temp = File(cacheDir, "$CACHE_FILE_NAME.tmp")
        temp.writeText(raw)
        if (!temp.renameTo(cacheFile)) {
            cacheFile.delete()
            if (!temp.renameTo(cacheFile)) {
                temp.delete()
                throw IllegalStateException("could not replace ${cacheFile.absolutePath}")
            }
        }
    }

    private companion object {
        const val TAG = "LrsCatalog"
        const val CACHE_DIR_NAME = "lrs-catalog"
        const val CACHE_FILE_NAME = "catalog.json"
        const val RETRY_BACKOFF_MS = 15L * 60L * 1000L
        const val MAX_CATALOG_BYTES = 4L * 1024L * 1024L
    }
}

/**
 * Catalog entries first, then the bundled [DistroCatalog] families the catalog
 * does not publish at all.
 *
 * A family the catalog publishes (e.g. `debian`) is taken solely from the
 * catalog, so an artifact that was withdrawn, deprecated, or rejected by
 * validation cannot reappear as a bundled substitute under the same family —
 * while adding a verified catalog for one distribution no longer removes the
 * other distributions from the picker.
 */
internal fun mergeWithBundled(catalogEntries: List<DistroManifest>): List<DistroManifest> {
    if (catalogEntries.isEmpty()) return DistroCatalog.installable
    val publishedFamilies = catalogEntries.mapTo(HashSet()) { it.id }
    return catalogEntries + DistroCatalog.installable.filter { it.id !in publishedFamilies }
}
