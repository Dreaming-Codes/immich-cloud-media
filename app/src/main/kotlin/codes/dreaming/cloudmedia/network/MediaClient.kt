package codes.dreaming.cloudmedia.network

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.IOException

// A stale pooled connection can fail after a write. Prevent OkHttp from resending sync bodies.
internal fun RequestBody.oneShot(): RequestBody = object : RequestBody() {
  override fun contentType() = this@oneShot.contentType()
  override fun contentLength() = this@oneShot.contentLength()
  override fun writeTo(sink: BufferedSink) = this@oneShot.writeTo(sink)
  override fun isOneShot() = true
}

internal class MediaClient(
  private val primary: OkHttpClient,
  private val local: OkHttpClient,
  private val route: () -> LanRoute?,
) {
  // Consume the entire body before committing a result. A retry restarts from byte zero
  // of the requested file or range, so callers must discard partial output.
  fun <T> read(request: Request, onCall: (Call) -> Unit = {}, consume: (Response) -> T): T {
    val lanRequest = route()?.localRequest(request)
    if (lanRequest != null) {
      val attempt = checkNotNull(lanRequest.tag(LanRoute.Attempt::class.java))
      val call = local.newCall(lanRequest)
      onCall(call)
      var retryable = true
      try {
        call.execute().use { response ->
          if (response.code !in 502..504) {
            retryable = response.isSuccessful
            return consume(response)
          }
        }
      } catch (e: IOException) {
        if (!retryable || call.isCanceled()) throw e
      }
      attempt.route.failed(attempt.network)
    }
    val call = primary.newCall(request)
    onCall(call)
    return call.execute().use(consume)
  }

  fun download(request: Request, file: File) {
    read(request) { response ->
      if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
      val input = response.body?.byteStream() ?: throw IOException("Empty download")
      file.outputStream().use { output -> input.copyTo(output, 65536) }
    }
  }

  fun readText(request: Request): String = read(request) { response ->
    if (!response.isSuccessful) throw IOException("HTTP ${response.code} for ${request.url.encodedPath}")
    response.body?.string().orEmpty()
  }
}
