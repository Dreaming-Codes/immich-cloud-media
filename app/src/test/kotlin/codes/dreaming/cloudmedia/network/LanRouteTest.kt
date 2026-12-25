package codes.dreaming.cloudmedia.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class LanRouteTest {
  private val wan = MockWebServer()
  private val lan = MockWebServer()
  private val primary = apiBase(wan.url("/proxy/api/").toString())!!
  private val local = apiBase(lan.url("/nas").toString())!!
  private var network: Long? = 1L
  private val probe = OkHttpClient.Builder().followRedirects(false).callTimeout(2, TimeUnit.SECONDS).build()
  private val route = LanRoute(primary, local, "home", { network }, probe)
  private val client = OkHttpClient.Builder()
    .callTimeout(4, TimeUnit.SECONDS)
    .retryOnConnectionFailure(false)
    .addInterceptor(route)
    .addNetworkInterceptor { it.proceedWithServerCredentials(primary, route) }
    .build()

  @After fun close() {
    wan.shutdown()
    lan.shutdown()
  }

  private fun match() {
    lan.enqueue(MockResponse().setBody("""[{"id":"upgrade"},{"id":"home"}]"""))
  }

  private fun fetch(path: String, post: Boolean = false): String? {
    val request = Request.Builder()
      .url(primary.resolve(path)!!)
      .header("Cookie", "immich_access_token=token")
      .header("x-api-key", "key")
      .header("Range", "bytes=0-100")
      .apply { if (post) post("{}".toRequestBody()) }
      .build()
    return client.newCall(request).execute().use { it.body?.string() }
  }

  @Test fun validatesAndNormalizesServerUrls() {
    assertEquals("http://[::1]:2283/api/", apiBase("http://[::1]:2283/api/").toString())
    assertEquals("https://nas/home/api/", apiBase("https://nas/home/").toString())
    for (url in listOf("https://", "not a URL", "ftp://nas", "http://user@nas", "https://nas?q", "https://nas#f")) {
      assertNull(apiBase(url))
    }
  }

  @Test fun checksOnceWithoutCredentialsThenRoutesVideoAndSearch() {
    match()
    lan.enqueue(MockResponse().setBody("video"))
    lan.enqueue(MockResponse().setBody("results"))
    assertEquals("video", fetch("assets/id/video/playback?foo=a%2Fb&foo=b"))
    assertEquals("results", fetch("search/metadata", post = true))
    assertEquals(0, wan.requestCount)
    val check = lan.takeRequest()
    assertEquals("/nas/api/server/version-history", check.path)
    assertNull(check.getHeader("Cookie"))
    assertNull(check.getHeader("x-api-key"))
    val video = lan.takeRequest()
    assertEquals("/nas/api/assets/id/video/playback?foo=a%2Fb&foo=b", video.path)
    assertEquals("bytes=0-100", video.getHeader("Range"))
    assertEquals("key", video.getHeader("x-api-key"))
    assertEquals("immich_access_token=token", video.getHeader("Cookie"))
    val search = lan.takeRequest()
    assertEquals("POST", search.method)
    assertEquals("{}", search.body.readUtf8())
  }

  @Test fun switchesNetworksAndRejectsAnUnrelatedServerAtTheSameAddress() {
    match()
    lan.enqueue(MockResponse().setBody("home"))
    assertEquals("home", fetch("albums"))
    network = null
    wan.enqueue(MockResponse().setBody("mobile"))
    assertEquals("mobile", fetch("albums"))
    network = 2L
    lan.enqueue(MockResponse().setBody("""[{"id":"other"}]"""))
    repeat(2) {
      wan.enqueue(MockResponse().setBody("away"))
      assertEquals("away", fetch("albums"))
    }
    assertEquals(3, lan.requestCount)
    network = 3L
    match()
    lan.enqueue(MockResponse().setBody("home again"))
    assertEquals("home again", fetch("albums"))
  }

  @Test fun ignoresRedirectedAndMalformedProbes() {
    lan.enqueue(MockResponse().setResponseCode(302).setHeader("Location", wan.url("/")))
    lan.enqueue(MockResponse().setBody("<html>sign in</html>"))
    repeat(2) {
      network = it.toLong()
      wan.enqueue(MockResponse().setBody("wan"))
      assertEquals("wan", fetch("albums"))
      assertEquals("/proxy/api/albums", wan.takeRequest().path)
    }
  }

  @Test fun doesNotForwardCredentialsOnLocalRedirectsToAnotherPort() {
    match()
    lan.enqueue(MockResponse().setResponseCode(302).setHeader("Location", wan.url("/cdn")))
    wan.enqueue(MockResponse().setBody("file"))
    assertEquals("file", fetch("assets/id/original"))
    val redirected = wan.takeRequest()
    assertNull(redirected.getHeader("x-api-key"))
    assertNull(redirected.getHeader("Cookie"))
  }

  @Test fun retriesReadsOnWanAfterConnectionLossAndSkipsTheFailedRoute() {
    match()
    lan.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    repeat(2) {
      wan.enqueue(MockResponse().setBody("wan"))
      assertEquals("wan", fetch("assets/id/original"))
    }
    assertEquals(2, lan.requestCount)
  }

  @Test fun retriesGatewayFailuresButLeavesAuthenticationErrorsAlone() {
    match()
    lan.enqueue(MockResponse().setResponseCode(401).setBody("expired"))
    assertEquals("expired", fetch("albums"))
    lan.enqueue(MockResponse().setResponseCode(503))
    wan.enqueue(MockResponse().setBody("wan"))
    assertEquals("wan", fetch("search/smart", post = true))
    assertEquals("/proxy/api/search/smart", wan.takeRequest().path)
  }

  @Test fun networkChangeDuringProbeUsesPrimary() {
    match()
    var calls = 0
    val switching = LanRoute(primary, local, "home", { (++calls).toLong() }, probe)
    assertNull(switching.preferredNetwork())
  }

  @Test fun doesNotReplaySyncAfterConnectionLoss() {
    match()
    lan.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
    assertThrows(IOException::class.java) { fetch("sync/ack", post = true) }
    assertEquals(0, wan.requestCount)
  }

  @Test fun keepsLoginOnPrimary() {
    wan.enqueue(MockResponse().setBody("login"))
    assertEquals("login", fetch("auth/login", post = true))
    assertEquals(0, lan.requestCount)
  }
}
