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

// A primary proxy can upgrade HTTP to HTTPS on a different port on the same host.
internal fun HttpUrl.permitsPrimary(target: HttpUrl) =
  host == target.host && (target.isHttps || !isHttps)

internal fun Interceptor.Chain.proceedWithServerCredentials(primary: HttpUrl?, route: LanRoute?): Response {
  val request = request()
  val attempt = request.tag(LanRoute.Attempt::class.java)
  val allowed = if (attempt != null) {
    if (route?.isCurrent(attempt) != true) throw IOException("Local network changed")
    request.url.sameOrigin(route.local)
  } else {
    primary?.permitsPrimary(request.url) == true
  }
  val response = if (allowed) {
    proceed(request)
  } else {
    proceed(request.newBuilder().removeHeader("x-api-key").removeHeader("Cookie").build())
  }
  // Also keep cookies from local and redirected responses out of the shared disk cache.
  return if (attempt != null || !allowed) response.newBuilder().removeHeader("Set-Cookie").build()
  else response
}

internal fun OkHttpClient.primaryVersionId(base: HttpUrl): String? {
  val setup = newBuilder()
    .followRedirects(true)
    .addNetworkInterceptor { chain ->
      val response = chain.proceed(chain.request())
      val target = response.header("Location")?.let { response.request.url.resolve(it) }
      if (target != null && !response.request.url.permitsPrimary(target)) {
        response.newBuilder().removeHeader("Location").build()
      } else response
    }
    .build()
  return setup.versionIds(base).firstOrNull()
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
) {
  data class Attempt(val route: LanRoute, val network: Long)

  private var checkedNetwork: Long? = null
  private var checkedAt = 0L
  private var available = false

  // A picker page may start dozens of thumbnail requests together. Share one check.
  fun preferredNetwork(): Long? = networkId()?.let { checkNetwork(it) }

  @Synchronized
  private fun checkNetwork(network: Long): Long? {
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
  fun failed(network: Long) {
    if (network == checkedNetwork) available = false
  }

  fun localRequest(request: Request): Request? {
    val url = request.url
    if (!url.sameOrigin(primary) || !url.encodedPath.startsWith(primary.encodedPath)) return null
    val path = url.encodedPath.removePrefix(primary.encodedPath)
    val read = when (request.method) {
      "GET" -> path.substringBefore('/') in setOf("assets", "albums", "people", "timeline")
      "POST" -> path == "search/metadata" || path == "search/smart"
      else -> false
    }
    if (!read || request.body?.isOneShot() == true) return null
    val network = preferredNetwork() ?: return null
    val lanUrl = local.newBuilder()
      .encodedPath(local.encodedPath + path)
      .encodedQuery(url.encodedQuery)
      .build()
    return request.newBuilder()
      .url(lanUrl)
      .tag(Attempt::class.java, Attempt(this, network))
      .build()
  }

  fun isCurrent(attempt: Attempt): Boolean = attempt.route === this && networkId() == attempt.network
}
