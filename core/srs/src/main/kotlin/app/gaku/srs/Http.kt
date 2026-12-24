package app.gaku.srs

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(val code: Int, message: String) : IOException(message)

/** One shared OkHttp client; auth is passed per call (keys can change in settings without rebuilding). */
object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    /** For bulk sync calls (full Jiten export / batched imports). */
    val slowClient: OkHttpClient by lazy { client.newBuilder().readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS).build() }
    val gson = Gson()
    private val JSON = "application/json; charset=utf-8".toMediaType()

    suspend fun request(method: String, url: String, body: Any?, bearer: String? = null, apiKey: String? = null, slow: Boolean = false): JsonElement = withContext(Dispatchers.IO) {
        val b = Request.Builder().url(url).header("Accept", "application/json")
        if (!bearer.isNullOrBlank()) b.header("Authorization", "Bearer ${bearer.removePrefix("Bearer ").trim()}")
        if (!apiKey.isNullOrBlank()) b.header("Authorization", "ApiKey ${apiKey.removePrefix("ApiKey ").trim()}")
        when (method) {
            "GET" -> b.get()
            else -> b.method(method, gson.toJson(body ?: emptyMap<String, Any>()).toRequestBody(JSON))
        }
        (if (slow) slowClient else client).newCall(b.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) throw ApiException(resp.code, "API key rejected (HTTP ${resp.code}) – check Settings")
            if (!resp.isSuccessful) throw ApiException(resp.code, "HTTP ${resp.code}: ${text.take(300)}")
            if (text.isBlank()) com.google.gson.JsonNull.INSTANCE else JsonParser.parseString(text)
        }
    }

    suspend fun post(url: String, body: Any?, bearer: String? = null, apiKey: String? = null) = request("POST", url, body, bearer, apiKey)
    suspend fun get(url: String, bearer: String? = null) = request("GET", url, null, bearer)
}
