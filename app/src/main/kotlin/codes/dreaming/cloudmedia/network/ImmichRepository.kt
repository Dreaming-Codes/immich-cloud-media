package codes.dreaming.cloudmedia.network

import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Point
import android.media.MediaDataSource
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.roundToLong

private const val TAG = "ImmichRepo"
private const val SYNC_PREFS = "immich_cloud_sync"

data class ImmichAsset(
  val id: String,
  val mimeType: String,
  val dateTakenMillis: Long,
  val width: Int,
  val height: Int,
  val sizeBytes: Long,
  val durationMillis: Long,
  val isFavorite: Boolean,
  val orientation: Int,
  val isImage: Boolean,
  val originalFileName: String? = null
)

data class ImmichAlbum(
  val id: String,
  val displayName: String,
  val mediaCount: Int,
  val coverAssetId: String?,
  val dateTakenMillis: Long
)

data class ImmichPerson(
  val id: String,
  val name: String,
  val coverAssetId: String?
)

data class QueryResult(
  val assets: List<ImmichAsset>,
  val nextPageToken: String?
)

object ImmichRepository {
  private lateinit var appContext: Context
  private lateinit var syncPrefs: SharedPreferences
  @Volatile
  private var syncGeneration: Long = 0

  private var cachedPeople: List<ImmichPerson>? = null
  private var peopleCacheTime: Long = 0
  private const val PEOPLE_CACHE_TTL_MS = 5 * 60 * 1000L

  // Track asset IDs returned by the main sync so album-only assets
  // (e.g. shared by other users) can be appended on the last page.
  private val mainSyncAssetIds = mutableSetOf<String>()

  // Sync stream events that detectAndApplyChanges() announced and the picker has not consumed yet.
  // queryDeletedAssets() takes and acks them, so the server keeps an event until the picker asks for deletions.
  private class PendingChanges(val deletedIds: List<String>, val ackIds: List<String>) {
    // SyncCompleteV1 gets a new ack on every stream, so it does not identify the unacked events.
    val eventAcks = ackIds.filterNot { it.startsWith("SyncCompleteV1|") }
  }

  private val pendingChanges = AtomicReference<PendingChanges?>(null)

  // Local MediaStore lookup for deduplication: (displayName, sizeBytes) -> MediaStore URI
  private var localMediaLookup: Map<Pair<String, Long>, Uri>? = null
  private var localMediaLookupTime: Long = 0
  private const val LOCAL_MEDIA_CACHE_TTL_MS = 2 * 60 * 1000L

  private const val CURRENT_COLLECTION_VERSION = "immich-cloud-v10"

  private const val MAX_SEARCH_PAGE_SIZE = 1000

  fun initialize(context: Context) {
    appContext = context.applicationContext
    syncPrefs = appContext.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
    syncGeneration = syncPrefs.getLong("sync_generation", 0)

    // Force-migrate collection ID to trigger a full re-sync when
    // upgrading from older versions that didn't include album assets.
    val storedId = syncPrefs.getString("media_collection_id", null)
    if (storedId != null && storedId.substringBefore('#') != CURRENT_COLLECTION_VERSION) {
      syncPrefs.edit().putString("media_collection_id", CURRENT_COLLECTION_VERSION).apply()
      Log.d(TAG, "Migrated media_collection_id from $storedId to $CURRENT_COLLECTION_VERSION")
    }

    ApiClient.initialize(appContext)
  }

  val isConfigured: Boolean get() = ApiClient.isLoggedIn

  fun getMediaCollectionId(): String =
    syncPrefs.getString("media_collection_id", CURRENT_COLLECTION_VERSION) ?: CURRENT_COLLECTION_VERSION

  fun getLastSyncGeneration(): Long {
    return syncGeneration
  }

  fun getAccountName(): String = ApiClient.accountName ?: ApiClient.serverUrl ?: "Immich"

  fun incrementSyncGeneration() {
    syncGeneration++
    syncPrefs.edit().putLong("sync_generation", syncGeneration).apply()
  }

  fun updateMediaCollectionId(newId: String) {
    syncPrefs.edit().putString("media_collection_id", newId).apply()
  }

  private val usesSyncStream: Boolean get() = ApiClient.getApiKey() == null

  private val changeCheckRunning = AtomicBoolean(false)

  // At most one check runs at a time, so detection never races itself on the generation or the pending events.
  fun checkForChangesInBackground(onChange: () -> Unit) {
    if (!changeCheckRunning.compareAndSet(false, true)) return
    thread(name = "immich-change-check") {
      try {
        val start = SystemClock.elapsedRealtime()
        val changed = detectAndApplyChanges()
        Log.d(TAG, "change check: changed=$changed in ${SystemClock.elapsedRealtime() - start} ms")
        if (changed) onChange()
      } finally {
        changeCheckRunning.set(false)
      }
    }
  }

  private fun detectAndApplyChanges(): Boolean {
    return try {
      if (usesSyncStream) detectSyncStreamChange() else detectTimelineChange()
    } catch (e: Exception) {
      Log.e(TAG, "detectAndApplyChanges error", e)
      false
    }
  }

  private fun detectSyncStreamChange(): Boolean {
    val result = consumeAssetSyncStream()
    if (result.reset) {
      // consumeAssetSyncStream() acked the reset and set a new collection id, so the picker runs a full sync.
      pendingChanges.set(null)
      incrementSyncGeneration()
      return true
    }
    // Immich v3 acks a SyncCompleteV1 on every stream, so acks alone are not a change.
    if (result.mutationCount == 0) {
      ackSyncEvents(result.ackIds)
      return false
    }
    // The stream repeats unacked events until the picker consumes them, so announce each set only once.
    val changes = PendingChanges(result.deletedIds, result.ackIds)
    if (changes.eventAcks == pendingChanges.get()?.eventAcks) return false
    pendingChanges.set(changes)
    incrementSyncGeneration()
    Log.d(TAG, "detectSyncStreamChange: ${result.mutationCount} mutations, ${result.deletedIds.size} deletes, syncGen=$syncGeneration")
    return true
  }

  // Immich rejects sync endpoints for API keys, so API-key logins detect changes
  // from the per-month asset counts instead.
  private fun detectTimelineChange(): Boolean {
    val url = ApiClient.buildUrl("/timeline/buckets")?.newBuilder()
      ?.addQueryParameter("visibility", "timeline")
      ?.build() ?: return false
    val response = ApiClient.getClient().newCall(Request.Builder().url(url).get().build()).execute()
    val body = response.use {
      if (!it.isSuccessful) throw Exception("timeline/buckets HTTP ${it.code}")
      it.body?.string().orEmpty()
    }
    val fingerprint = body.hashCode()
    if (syncPrefs.getInt("timeline_fingerprint", 0) == fingerprint) return false
    syncPrefs.edit().putInt("timeline_fingerprint", fingerprint).apply()
    incrementSyncGeneration()
    Log.d(TAG, "detectTimelineChange: timeline changed, syncGen=$syncGeneration")
    return true
  }

  fun queryDeletedAssets(): List<String> {
    if (!usesSyncStream) return diffAgainstSnapshot()
    val changes = pendingChanges.getAndSet(null) ?: return emptyList()
    val acked = ackSyncEvents(changes.ackIds)
    // Keep a failed ack pending so the next check does not announce the same events again.
    if (!acked) pendingChanges.compareAndSet(null, changes)
    Log.d(TAG, "queryDeletedAssets: ${changes.deletedIds.size} deleted assets, ${changes.ackIds.size} acks, acked=$acked")
    return changes.deletedIds
  }

  private fun diffAgainstSnapshot(): List<String> {
    return try {
      val currentIds = fetchAllAssetIds()
      val previousIds = loadTrackedAssetIds()
      saveTrackedAssetIds(currentIds)
      val deleted = previousIds - currentIds
      Log.d(TAG, "diffAgainstSnapshot: previous=${previousIds.size}, current=${currentIds.size}, deleted=${deleted.size}")
      deleted.toList()
    } catch (e: Exception) {
      Log.e(TAG, "diffAgainstSnapshot error", e)
      emptyList()
    }
  }

  private fun fetchAllAssetIds(): Set<String> {
    val ids = mutableSetOf<String>()
    val pageSize = 1000
    var page = 1
    while (true) {
      val searchUrl = ApiClient.buildUrl("/search/metadata") ?: throw Exception("Invalid server URL")
      val body = JSONObject().apply {
        put("page", page)
        put("size", pageSize)
        put("visibility", "timeline")
      }
      val request = Request.Builder()
        .url(searchUrl)
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()
      val json = ApiClient.getClient().newCall(request).execute().use {
        if (!it.isSuccessful) throw Exception("search/metadata HTTP ${it.code}")
        JSONObject(it.body?.string() ?: "{}")
      }
      val assetsObj = json.getJSONObject("assets")
      val items = assetsObj.getJSONArray("items")
      for (i in 0 until items.length()) {
        ids.add(items.getJSONObject(i).getString("id"))
      }
      if (assetsObj.isNull("nextPage")) break
      page++
    }
    return ids
  }

  private fun getTrackingFile(): File = File(appContext.filesDir, "tracked_asset_ids.txt")

  private fun loadTrackedAssetIds(): Set<String> {
    val file = getTrackingFile()
    if (!file.exists()) return emptySet()
    return try {
      file.readLines().filter { it.isNotBlank() }.toSet()
    } catch (e: Exception) {
      Log.e(TAG, "loadTrackedAssetIds error", e)
      emptySet()
    }
  }

  private fun saveTrackedAssetIds(ids: Set<String>) {
    try {
      getTrackingFile().writeText(ids.joinToString("\n"))
    } catch (e: Exception) {
      Log.e(TAG, "saveTrackedAssetIds error", e)
    }
  }

  private data class SyncStreamResult(
    val deletedIds: List<String>,
    val ackIds: List<String>,
    val mutationCount: Int,
    val reset: Boolean = false
  )

  private class SyncStreamException(val code: Int) : Exception("Sync stream HTTP $code")

  @Volatile
  private var assetSyncType = "AssetsV2"

  // Immich v3 rejects AssetsV1 with HTTP 400 and Immich v2 does not know AssetsV2.
  private fun consumeAssetSyncStream(): SyncStreamResult {
    val result = try {
      consumeSyncStream(listOf(assetSyncType))
    } catch (e: SyncStreamException) {
      if (e.code != 400) throw e
      assetSyncType = if (assetSyncType == "AssetsV2") "AssetsV1" else "AssetsV2"
      consumeSyncStream(listOf(assetSyncType))
    }
    if (!result.reset) return result
    // The server dropped this session's checkpoints, so deletions since then are lost; rebuild the picker's copy.
    ackSyncEvents(result.ackIds)
    updateMediaCollectionId("$CURRENT_COLLECTION_VERSION#${System.currentTimeMillis()}")
    return result.copy(ackIds = emptyList())
  }

  private fun consumeSyncStream(types: List<String>, reset: Boolean = false): SyncStreamResult {
    val url = ApiClient.buildUrl("/sync/stream") ?: return SyncStreamResult(emptyList(), emptyList(), 0)
    val bodyJson = JSONObject().apply {
      put("types", JSONArray(types))
      if (reset) put("reset", true)
    }
    val request = Request.Builder()
      .url(url)
      .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
      .build()

    val response = ApiClient.getClient().newCall(request).execute()
    if (!response.isSuccessful) {
      val code = response.code
      val errorBody = try { response.body?.string()?.take(500) } catch (_: Exception) { null }
      response.close()
      Log.e(TAG, "Sync stream HTTP $code body=$errorBody")
      throw SyncStreamException(code)
    }

    val deletedIds = mutableListOf<String>()
    // The server keeps only the last ack per type, so the stream never needs more than one each.
    val lastAckByType = LinkedHashMap<String, String>()
    var mutationCount = 0

    response.use {
      val source = it.body?.source() ?: return SyncStreamResult(emptyList(), emptyList(), 0)
      while (true) {
        val line = source.readUtf8Line() ?: break
        if (line.isNotBlank()) mutationCount += parseSyncEvent(line, deletedIds, lastAckByType)
      }
    }
    val ackIds = lastAckByType.values.toList()
    val reset = "SyncResetV1" in lastAckByType
    Log.d(TAG, "consumeSyncStream: ${deletedIds.size} deletes, ${ackIds.size} acks, $mutationCount mutations, reset=$reset")
    return SyncStreamResult(deletedIds, ackIds, mutationCount, reset)
  }

  private fun parseSyncEvent(
    line: String,
    deletedIds: MutableList<String>,
    lastAckByType: MutableMap<String, String>
  ): Int {
    val event = try {
      JSONObject(line)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to parse sync event: ${line.take(200)}", e)
      return 0
    }
    val type = event.optString("type")
    val data = event.optJSONObject("data")
    if (data != null) {
      if (type.contains("Delete", ignoreCase = true)) {
        val assetId = data.optString("assetId")
        if (assetId.isNotBlank()) deletedIds.add(assetId)
      } else if (type.contains("Asset", ignoreCase = true)) {
        val deletedAt = data.optString("deletedAt")
        val visibility = data.optString("visibility")
        // The picker drops cached rows only when onQueryDeletedMedia reports them.
        val gone = (deletedAt.isNotBlank() && deletedAt != "null") ||
          (visibility.isNotBlank() && visibility != "null" && visibility != "timeline")
        if (gone) {
          val id = data.optString("id")
          if (id.isNotBlank()) deletedIds.add(id)
        }
      }
    }
    val ack = event.optString("ack").ifBlank { data?.optString("ack").orEmpty() }
    if (ack.isNotBlank()) lastAckByType[ack.substringBefore('|')] = ack
    val isMutation = type.contains("Asset", ignoreCase = true) || type.contains("Reset", ignoreCase = true)
    return if (isMutation) 1 else 0
  }

  private fun ackSyncEvents(ackIds: List<String>): Boolean {
    if (ackIds.isEmpty()) return true
    return try {
      val url = ApiClient.buildUrl("/sync/ack") ?: return false
      var acked = true
      ackIds.chunked(1000).forEach { batch ->
        val body = JSONObject().apply {
          put("acks", JSONArray(batch))
        }
        val request = Request.Builder()
          .url(url)
          .post(body.toString().toRequestBody("application/json".toMediaType()))
          .build()
        val response = ApiClient.getClient().newCall(request).execute()
        if (!response.isSuccessful) {
          Log.e(TAG, "ackSyncEvents failed: ${response.code}")
          acked = false
        }
        response.close()
      }
      acked
    } catch (e: Exception) {
      Log.e(TAG, "ackSyncEvents error", e)
      false
    }
  }

  fun queryAllAssets(
    syncGeneration: Long? = null,
    pageSize: Int = 1000,
    pageToken: String? = null
  ): QueryResult {
    Log.d(TAG, "queryAllAssets: pageSize=$pageSize, pageToken=$pageToken")
    return try {
      val page = pageToken?.toIntOrNull() ?: 1
      val size = pageSize.coerceIn(1, MAX_SEARCH_PAGE_SIZE)
      if (page == 1) mainSyncAssetIds.clear()
      val url = ApiClient.buildUrl("/search/metadata") ?: return QueryResult(emptyList(), null)
      val body = JSONObject().apply {
        put("page", page)
        put("size", size)
        put("order", "desc")
        put("withExif", true)
        // Immich v3 search returns archived and hidden assets unless asked not to.
        put("visibility", "timeline")
      }
      val request = Request.Builder()
        .url(url)
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()
      val response = ApiClient.getClient().newCall(request).execute()
      if (!response.isSuccessful) {
        Log.e(TAG, "queryAllAssets API failed: ${response.code}")
        response.close()
        return QueryResult(emptyList(), null)
      }
      val responseBody = response.body?.string() ?: "{}"
      response.close()
      val json = JSONObject(responseBody)
      val assetsObj = json.optJSONObject("assets") ?: return QueryResult(emptyList(), null)
      val items = assetsObj.optJSONArray("items") ?: return QueryResult(emptyList(), null)

      val assets = mutableListOf<ImmichAsset>()
      for (i in 0 until items.length()) {
        assetFromApiJson(items.getJSONObject(i))?.let { assets.add(it) }
      }
      assets.forEach { mainSyncAssetIds.add(it.id) }

      val nextToken = if (!assetsObj.isNull("nextPage")) (page + 1).toString() else null

      // When the main sync is complete, fetch all album assets and
      // include any that weren't in the /search/metadata results
      // (e.g. shared album items from other users).
      if (nextToken == null) {
        val albumAssets = fetchAllAlbumOnlyAssets()
        if (albumAssets.isNotEmpty()) {
          Log.d(TAG, "queryAllAssets: appending ${albumAssets.size} album-only assets to main sync")
          assets.addAll(albumAssets)
          albumAssets.forEach { mainSyncAssetIds.add(it.id) }
        }
      }

      Log.d(TAG, "queryAllAssets: returning ${assets.size} assets, nextToken=$nextToken")
      QueryResult(assets, nextToken)
    } catch (e: Exception) {
      Log.e(TAG, "queryAllAssets error", e)
      QueryResult(emptyList(), null)
    }
  }

  fun queryAlbumAssets(
    albumId: String,
    pageSize: Int = 1000,
    pageToken: String? = null
  ): QueryResult {
    Log.d(TAG, "queryAlbumAssets: albumId=$albumId")
    val page = pageToken?.toIntOrNull() ?: 1
    return retrying("album $albumId page $page") { fetchAlbumAssetsPage(albumId, page, pageSize) }
      ?: QueryResult(emptyList(), null)
  }

  // Immich v3 dropped the assets array from GET /albums/{id}.
  private fun fetchAlbumAssetsPage(
    albumId: String,
    page: Int,
    pageSize: Int,
    timelineOnly: Boolean = false
  ): QueryResult {
    val url = ApiClient.buildUrl("/search/metadata")
      ?: throw Exception("Invalid server URL")
    val body = JSONObject().apply {
      put("albumIds", JSONArray().put(albumId))
      put("page", page)
      put("size", pageSize.coerceIn(1, MAX_SEARCH_PAGE_SIZE))
      put("order", "desc")
      put("withExif", true)
      if (timelineOnly) put("visibility", "timeline")
    }
    val request = Request.Builder()
      .url(url)
      .post(body.toString().toRequestBody("application/json".toMediaType()))
      .build()
    val response = ApiClient.getClient().newCall(request).execute()
    val responseBody = response.body?.string() ?: "{}"
    response.close()
    if (!response.isSuccessful) {
      throw Exception("search/metadata HTTP ${response.code}")
    }
    val assetsObj = JSONObject(responseBody).optJSONObject("assets")
      ?: throw Exception("search/metadata response missing assets")
    val items = assetsObj.optJSONArray("items")
      ?: throw Exception("search/metadata response missing assets.items")
    val assets = mutableListOf<ImmichAsset>()
    for (i in 0 until items.length()) {
      assetFromApiJson(items.getJSONObject(i))?.let { assets.add(it) }
    }
    val nextToken = if (!assetsObj.isNull("nextPage")) (page + 1).toString() else null
    Log.d(
      TAG,
      "fetchAlbumAssetsPage: album=$albumId page=$page -> ${items.length()} items, " +
        "total=${assetsObj.opt("total")}, nextPage=${assetsObj.opt("nextPage")}"
    )
    return QueryResult(assets, nextToken)
  }

  // The picker caches an empty result for a long time, so one transient failure would stick.
  private inline fun <T> retrying(what: String, block: () -> T): T? {
    var lastError: Exception? = null
    repeat(3) {
      try {
        return block()
      } catch (e: Exception) {
        lastError = e
      }
    }
    Log.e(TAG, "$what failed after 3 attempts", lastError)
    return null
  }

  fun queryAlbums(): List<ImmichAlbum> {
    return try {
      fetchAlbumsOrThrow()
    } catch (e: Exception) {
      Log.e(TAG, "queryAlbums error", e)
      emptyList()
    }
  }

  private fun fetchAlbumsOrThrow(): List<ImmichAlbum> {
    val url = ApiClient.buildUrl("/albums") ?: throw Exception("Invalid server URL")
    val request = Request.Builder().url(url).get().build()
    val response = ApiClient.getClient().newCall(request).execute()
    val body = response.body?.string() ?: "[]"
    response.close()
    if (!response.isSuccessful) {
      throw Exception("albums HTTP ${response.code}")
    }
    val arr = JSONArray(body)
    val albums = mutableListOf<ImmichAlbum>()
    for (i in 0 until arr.length()) {
      val obj = arr.getJSONObject(i)
      val assetCount = obj.optInt("assetCount", 0)
      if (assetCount == 0) continue
      val thumbId = obj.optString("albumThumbnailAssetId", "")
      albums.add(
        ImmichAlbum(
          id = obj.getString("id"),
          displayName = obj.getString("albumName"),
          coverAssetId = if (thumbId.isNotEmpty() && thumbId != "null") thumbId else null,
          dateTakenMillis = parseIso8601(obj.optString("updatedAt", "")),
          mediaCount = assetCount
        )
      )
    }
    return albums
  }

  fun queryPeople(): List<ImmichPerson> {
    val now = System.currentTimeMillis()
    cachedPeople?.let { cached ->
      if (now - peopleCacheTime < PEOPLE_CACHE_TTL_MS) return cached
    }
    val people = retrying("people") { fetchPeopleOrThrow() } ?: return emptyList()
    cachedPeople = people
    peopleCacheTime = now
    return people
  }

  private fun fetchPeopleOrThrow(): List<ImmichPerson> {
    val people = mutableListOf<ImmichPerson>()
    var page = 1
    while (true) {
      val base = ApiClient.buildUrl("/people") ?: throw Exception("Invalid server URL")
      val url = base.newBuilder()
        .addQueryParameter("page", page.toString())
        .addQueryParameter("size", "1000")
        .build()
      val request = Request.Builder().url(url).get().build()
      val response = ApiClient.getClient().newCall(request).execute()
      val body = response.body?.string() ?: "{}"
      response.close()
      if (!response.isSuccessful) {
        throw Exception("people HTTP ${response.code}")
      }
      val json = JSONObject(body)
      val arr = json.optJSONArray("people") ?: throw Exception("people response missing people[]")
      for (i in 0 until arr.length()) {
        val p = arr.getJSONObject(i)
        val name = p.optString("name", "")
        if (name.isBlank()) continue
        val personId = p.getString("id")
        people.add(ImmichPerson(id = personId, name = name, coverAssetId = "person:$personId"))
      }
      if (!json.optBoolean("hasNextPage", false)) break
      page++
    }
    return people
  }

  fun queryPersonAssets(
    personId: String,
    pageSize: Int = 1000,
    pageToken: String? = null
  ): QueryResult {
    return try {
      val page = pageToken?.toIntOrNull() ?: 1
      val url = ApiClient.buildUrl("/search/metadata") ?: return QueryResult(emptyList(), null)
      val body = JSONObject().apply {
        put("personIds", JSONArray().put(personId))
        put("page", page)
        put("size", pageSize.coerceIn(1, MAX_SEARCH_PAGE_SIZE))
        put("withExif", true)
      }
      val request = Request.Builder()
        .url(url)
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()
      val response = ApiClient.getClient().newCall(request).execute()
      if (!response.isSuccessful) {
        response.close()
        return QueryResult(emptyList(), null)
      }
      val responseBody = response.body?.string() ?: "{}"
      response.close()
      val result = JSONObject(responseBody)
      val assetsObj = result.optJSONObject("assets") ?: return QueryResult(emptyList(), null)
      val items = assetsObj.optJSONArray("items") ?: return QueryResult(emptyList(), null)
      val assets = mutableListOf<ImmichAsset>()
      for (i in 0 until items.length()) {
        assetFromApiJson(items.getJSONObject(i))?.let { assets.add(it) }
      }
      val nextToken = if (!assetsObj.isNull("nextPage")) (page + 1).toString() else null
      QueryResult(assets, nextToken)
    } catch (e: Exception) {
      Log.e(TAG, "queryPersonAssets error", e)
      QueryResult(emptyList(), null)
    }
  }

  fun searchAssets(
    query: String,
    pageSize: Int = 100,
    pageToken: String? = null
  ): QueryResult {
    return try {
      val page = pageToken?.toIntOrNull() ?: 1
      val url = ApiClient.buildUrl("/search/smart") ?: return QueryResult(emptyList(), null)
      val body = JSONObject().apply {
        put("query", query)
        put("page", page)
        put("size", pageSize.coerceIn(1, MAX_SEARCH_PAGE_SIZE))
        put("withExif", true)
        put("visibility", "timeline")
      }
      val request = Request.Builder()
        .url(url)
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()
      val response = ApiClient.getClient().newCall(request).execute()
      if (!response.isSuccessful) {
        response.close()
        return QueryResult(emptyList(), null)
      }
      val responseBody = response.body?.string() ?: "{}"
      response.close()
      val result = JSONObject(responseBody)
      val assetsObj = result.optJSONObject("assets") ?: return QueryResult(emptyList(), null)
      val items = assetsObj.optJSONArray("items") ?: return QueryResult(emptyList(), null)
      val assets = mutableListOf<ImmichAsset>()
      for (i in 0 until items.length()) {
        assetFromApiJson(items.getJSONObject(i))?.let { assets.add(it) }
      }
      val nextToken = if (!assetsObj.isNull("nextPage")) (page + 1).toString() else null
      QueryResult(assets, nextToken)
    } catch (e: Exception) {
      Log.e(TAG, "searchAssets error", e)
      QueryResult(emptyList(), null)
    }
  }

  fun openMedia(assetId: String): ParcelFileDescriptor? {
    if (assetId.startsWith("person:")) {
      val personId = assetId.removePrefix("person:")
      val url = ApiClient.buildUrl("/people/$personId/thumbnail") ?: return null
      return downloadToTempFile(Request.Builder().url(url).get().build(), "person_$personId")
    }
    val url = ApiClient.buildUrl("/assets/$assetId/original") ?: return null
    return downloadToTempFile(Request.Builder().url(url).get().build(), "media_$assetId")
  }

  fun videoDataSource(assetId: String): MediaDataSource? =
    ApiClient.buildUrl("/assets/$assetId/video/playback")?.let { HttpRangeDataSource(ApiClient.getClient(), it) }

  fun openMediaStreaming(assetId: String): ParcelFileDescriptor? {
    Log.d(TAG, "openMediaStreaming: assetId=$assetId")
    if (assetId.startsWith("person:")) {
      val personId = assetId.removePrefix("person:")
      val url = ApiClient.buildUrl("/people/$personId/thumbnail") ?: return null
      return downloadToTempFile(Request.Builder().url(url).get().build(), "person_$personId")
    }
    val url = ApiClient.buildUrl("/assets/$assetId/original") ?: return null
    val request = Request.Builder().url(url).get().build()
    return try {
      val pipe = ParcelFileDescriptor.createPipe()
      val readFd = pipe[0]
      val writeFd = pipe[1]
      Thread {
        try {
          val response = ApiClient.getClient().newCall(request).execute()
          if (!response.isSuccessful) {
            Log.e(TAG, "openMediaStreaming: HTTP ${response.code} for $assetId")
            response.close()
            writeFd.close()
            return@Thread
          }
          ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { output ->
            response.body?.byteStream()?.use { input ->
              input.copyTo(output, 65536)
            }
          }
          response.close()
          Log.d(TAG, "openMediaStreaming: completed streaming $assetId")
        } catch (e: Exception) {
          Log.e(TAG, "openMediaStreaming: error streaming $assetId", e)
          try { writeFd.close() } catch (_: Exception) {}
        }
      }.start()
      readFd
    } catch (e: Exception) {
      Log.e(TAG, "openMediaStreaming: pipe creation failed for $assetId", e)
      null
    }
  }

  fun openPreview(assetId: String, size: Point): ParcelFileDescriptor? {
    if (assetId.startsWith("person:")) {
      val personId = assetId.removePrefix("person:")
      val url = ApiClient.buildUrl("/people/$personId/thumbnail") ?: return null
      return downloadToTempFile(Request.Builder().url(url).get().build(), "person_$personId")
    }
    val sizeParam = if (size.x <= 250 && size.y <= 250) "thumbnail" else "preview"
    val url = ApiClient.buildUrl("/assets/$assetId/thumbnail") ?: return null
    val urlWithParams = url.newBuilder().addQueryParameter("size", sizeParam).build()
    return downloadToTempFile(Request.Builder().url(urlWithParams).get().build(), "preview_${assetId}_$sizeParam")
  }

  private fun downloadToTempFile(request: Request, prefix: String): ParcelFileDescriptor? {
    return try {
      val response = ApiClient.getClient().newCall(request).execute()
      if (!response.isSuccessful) {
        Log.e(TAG, "Download failed: ${response.code} for $prefix url=${request.url.encodedPath}")
        response.close()
        return null
      }
      val tempFile = File.createTempFile(prefix, null, appContext.cacheDir)
      response.body?.byteStream()?.use { input ->
        tempFile.outputStream().use { output -> input.copyTo(output, 65536) }
      }
      response.close()
      ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
    } catch (e: Exception) {
      Log.e(TAG, "downloadToTempFile error", e)
      null
    }
  }

  private fun assetFromApiJson(a: JSONObject): ImmichAsset? {
    val id = a.getString("id")
    val type = a.optString("type", "IMAGE")
    if (type != "IMAGE" && type != "VIDEO") return null
    val isImage = type == "IMAGE"
    val createdAt = a.optString("fileCreatedAt", a.optString("createdAt", ""))
    val originalMimeType = a.optString("originalMimeType", "")
    val originalFileName = a.optString("originalFileName", "").let {
      if (it.isNotBlank() && it != "null") it else null
    }
    val exifInfo = a.optJSONObject("exifInfo")
    val fileSize = exifInfo?.optLong("fileSizeInByte", 1) ?: 1L
    val orientation = exifOrientationToDegrees(exifInfo?.optString("orientation", "")?.toIntOrNull() ?: 0)
    val width = exifInfo?.optInt("exifImageWidth", 0) ?: 0
    val height = exifInfo?.optInt("exifImageHeight", 0) ?: 0
    val duration = a.optString("duration", "")
    val durationMillis = parseDuration(duration)

    val mimeType = when {
      originalMimeType.isNotBlank() && originalMimeType != "null" -> originalMimeType
      isImage -> "image/jpeg"
      else -> "video/mp4"
    }

    return ImmichAsset(
      id = id,
      mimeType = mimeType,
      dateTakenMillis = parseIso8601(createdAt),
      width = width, height = height,
      sizeBytes = if (fileSize > 0) fileSize else 1L,
      durationMillis = durationMillis,
      isFavorite = a.optBoolean("isFavorite", false),
      orientation = orientation,
      isImage = isImage,
      originalFileName = originalFileName
    )
  }

  // Same mapping as androidx ExifInterface.getRotationDegrees.
  private fun exifOrientationToDegrees(value: Int): Int = when (value) {
    3, 4 -> 180
    6, 7 -> 90
    5, 8 -> 270
    else -> 0
  }

  private fun fetchAllAlbumOnlyAssets(): List<ImmichAsset> {
    return try {
      val albumList = retrying("album list") { fetchAlbumsOrThrow() } ?: return emptyList()
      val albumOnlyAssets = mutableListOf<ImmichAsset>()
      for (album in albumList) {
        var page = 1
        while (true) {
          val result = retrying("album ${album.id} page $page") {
            fetchAlbumAssetsPage(album.id, page, MAX_SEARCH_PAGE_SIZE, timelineOnly = true)
          } ?: break
          for (asset in result.assets) {
            if (asset.id !in mainSyncAssetIds) {
              albumOnlyAssets.add(asset)
              mainSyncAssetIds.add(asset.id)
            }
          }
          page = result.nextPageToken?.toIntOrNull() ?: break
        }
      }
      Log.d(TAG, "fetchAllAlbumOnlyAssets: found ${albumOnlyAssets.size} assets across ${albumList.size} albums")
      albumOnlyAssets
    } catch (e: Exception) {
      Log.e(TAG, "fetchAllAlbumOnlyAssets error", e)
      emptyList()
    }
  }

  fun findLocalMediaStoreUri(asset: ImmichAsset): Uri? {
    val fileName = asset.originalFileName ?: return null
    val lookup = getLocalMediaLookup() ?: return null
    return lookup[Pair(fileName, asset.sizeBytes)]
  }

  private fun getLocalMediaLookup(): Map<Pair<String, Long>, Uri>? {
    val now = System.currentTimeMillis()
    localMediaLookup?.let { cached ->
      if (now - localMediaLookupTime < LOCAL_MEDIA_CACHE_TTL_MS) return cached
    }
    return try {
      buildLocalMediaLookup().also {
        localMediaLookup = it
        localMediaLookupTime = now
        Log.d(TAG, "Built local media lookup: ${it.size} entries")
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to build local media lookup", e)
      null
    }
  }

  private fun buildLocalMediaLookup(): Map<Pair<String, Long>, Uri> {
    val result = mutableMapOf<Pair<String, Long>, Uri>()
    val resolver = appContext.contentResolver

    val projection = arrayOf(
      MediaStore.MediaColumns._ID,
      MediaStore.MediaColumns.DISPLAY_NAME,
      MediaStore.MediaColumns.SIZE
    )

    val collections = arrayOf(
      MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
      MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    )

    for (collection in collections) {
      try {
        resolver.query(collection, projection, null, null, null)?.use { cursor ->
          val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
          val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
          val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)

          while (cursor.moveToNext()) {
            val id = cursor.getLong(idCol)
            val name = cursor.getString(nameCol) ?: continue
            val size = cursor.getLong(sizeCol)
            if (size <= 0) continue
            val uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id)
            result[Pair(name, size)] = uri
          }
        }
      } catch (e: SecurityException) {
        Log.w(TAG, "No permission to query MediaStore: ${e.message}")
        return emptyMap()
      }
    }
    return result
  }

  private fun parseDuration(duration: String): Long {
    if (duration.isBlank() || duration == "null" || duration == "0:00:00.00000") return 0
    duration.toLongOrNull()?.let { return it }
    return try {
      val parts = duration.split(":")
      if (parts.size == 3) {
        val h = parts[0].toLong()
        val m = parts[1].toLong()
        val s = parts[2].toDouble()
        (h * 3600 + m * 60) * 1000 + (s * 1000).roundToLong()
      } else 0
    } catch (_: Exception) { 0 }
  }

  private fun parseIso8601(dateStr: String): Long {
    return try {
      java.time.Instant.parse(dateStr).toEpochMilli()
    } catch (_: Exception) {
      try {
        java.time.LocalDateTime.parse(dateStr)
          .atZone(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
      } catch (_: Exception) {
        System.currentTimeMillis()
      }
    }
  }
}
