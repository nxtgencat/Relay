package app.relay.sms.update

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * OkHttp [UpdateFeedFetcher]. The feed client carries a short call timeout;
 * the download client has no call timeout (large APK on a slow link) but a
 * bounded read timeout so a dead stream cannot hang forever. Executing
 * calls block, so all entry points run on IO.
 */
class OkHttpUpdateFetcher(
    private val feedClient: OkHttpClient = defaultClient(callTimeoutMs = 30_000),
    private val downloadClient: OkHttpClient = defaultClient(callTimeoutMs = 0),
) : UpdateFeedFetcher {

    override suspend fun fetchBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        val response = newCall(feedClient, url)
        response.use { resp ->
            val body = resp.body ?: throw IOException("empty feed body")
            // Streamed, capped read: never buffer an unbounded feed body.
            // Over [MAX_FEED_BYTES] aborts as FeedTooLargeException, which
            // AppUpdater maps to Failed(FEED_INVALID) (not NETWORK).
            body.byteStream().use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_FEED_BYTES) throw FeedTooLargeException()
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        }
    }

    override suspend fun openStream(url: String): InputStream = withContext(Dispatchers.IO) {
        val response = newCall(downloadClient, url)
        val body = response.body
        if (body == null) {
            response.close()
            throw IOException("empty download body")
        }
        // Closing the returned stream closes the response body (OkHttp contract).
        body.byteStream()
    }

    private fun newCall(client: OkHttpClient, url: String): Response {
        val request = Request.Builder().url(url).get().build()
        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw IOException("http $code")
        }
        return response
    }

    private companion object {
        fun defaultClient(callTimeoutMs: Long): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
            if (callTimeoutMs > 0) {
                builder.callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            }
            return builder.build()
        }
    }
}
