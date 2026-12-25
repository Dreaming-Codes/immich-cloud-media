package codes.dreaming.cloudmedia.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun apiBase(url: String): HttpUrl? {
  val base = url.toHttpUrlOrNull() ?: return null
  if (base.username.isNotEmpty() || base.password.isNotEmpty() || base.query != null || base.fragment != null) {
    return null
  }
  val prefix = base.encodedPath.trimEnd('/').removeSuffix("/api").trimEnd('/')
  return base.newBuilder().encodedPath("$prefix/api/").build()
}

private fun HttpUrl.sameOrigin(other: HttpUrl) =
  scheme == other.scheme && host == other.host && port == other.port

// OkHttp copies custom headers on redirects. Only send credentials to the selected origin.
internal fun Interceptor.Chain.proceedWithServerCredentials(primary: HttpUrl?, route: LanRoute?): Response {
  val request = request()
  val attempt = request.tag(LanRoute.Attempt::class.java)
  if (attempt != null && route?.isCurrent(attempt) != true) throw IOException("Local network changed")
  val server = attempt?.route?.local ?: primary
  return if (server != null && request.url.sameOrigin(server)) {
    proceed(request)
  } else {
    proceed(request.newBuilder().removeHeader("x-api-key").removeHeader("Cookie").build())
  }
}

// Immich assigns each version history entry a UUID in the server database. An existing
// entry survives upgrades and distinguishes unrelated NASes using the same private IP.
// This public identifier is a mix-up check. Only HTTPS authenticates the server.
internal fun OkHttpClient.versionIds(base: HttpUrl): List<String> {
  val url = base.newBuilder().addPathSegments("server/version-history").build()
  return try {
    newCall(Request.Builder().url(url).build()).execute().use { response ->
      if (!response.isSuccessful) return emptyList()
      val entries = JSONArray(response.peekBody(256 * 1024L).string())
      (0 until entries.length()).mapNotNull { i ->
        val id = entries.optJSONObject(i)?.opt("id") as? String
        id?.takeIf { it.isNotBlank() }
      }
    }
  } catch (_: IOException) {
    emptyList()
  } catch (_: JSONException) {
    emptyList()
  }
}

internal class LanRoute(
  private val primary: HttpUrl,
  val local: HttpUrl,
  private val versionId: String,
  private val networkId: () -> Long?,
  private val probe: OkHttpClient,
) : Interceptor {
  data class Attempt(val route: LanRoute, val network: Long)

  private var checkedNetwork: Long? = null
  private var checkedAt = 0L
  private var available = false

  // A picker page may start dozens of thumbnail requests together. Share one check.
  @Synchronized
  fun preferredNetwork(): Long? {
    val network = networkId() ?: return null
    if (network != checkedNetwork || System.nanoTime() - checkedAt >= TimeUnit.SECONDS.toNanos(60)) {
      val matched = versionId in probe.versionIds(local)
      if (networkId() != network) return null
      available = matched
      checkedNetwork = network
      checkedAt = System.nanoTime()
    }
    return network.takeIf { available }
  }

  @Synchronized
  private fun failed(network: Long) {
    if (network == checkedNetwork) available = false
  }

  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val url = request.url
    if (!url.sameOrigin(primary) || !url.encodedPath.startsWith(primary.encodedPath)) {
      return chain.proceed(request)
    }
    val path = url.encodedPath.removePrefix(primary.encodedPath)
    if (path.startsWith("auth/") || path.startsWith("oauth/")) return chain.proceed(request)
    val network = preferredNetwork() ?: return chain.proceed(request)
    val lanUrl = local.newBuilder()
      .encodedPath(local.encodedPath + path)
      .encodedQuery(url.encodedQuery)
      .build()
    val lanRequest = request.newBuilder()
      .url(lanUrl)
      .tag(Attempt::class.java, Attempt(this, network))
      .build()
    // Search uses POST for reads. Never replay a sync acknowledgement or reset.
    val canRetry = request.method == "GET" || path.startsWith("search/")
    try {
      val response = chain.withConnectTimeout(2, TimeUnit.SECONDS).proceed(lanRequest)
      if (response.code !in 502..504) return response
      failed(network)
      if (!canRetry) return response
      response.close()
    } catch (e: IOException) {
      if (chain.call().isCanceled()) throw e
      failed(network)
      if (!canRetry) throw e
    }
    return chain.proceed(request)
  }

  fun isCurrent(attempt: Attempt): Boolean = attempt.route === this && networkId() == attempt.network
}
