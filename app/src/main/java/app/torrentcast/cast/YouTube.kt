package app.torrentcast.cast

import app.torrentcast.net.readAtMost
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** What a form POST was answered with. */
data class FormAnswer(val code: Int, val body: String)

/** A form POST, as a function, so that the YouTube session can be tried without the internet. */
fun interface FormPoster {
    fun post(url: String, query: Map<String, String>, form: Map<String, String>, headers: Map<String, String>): FormAnswer
}

/**
 * A YouTube video is not sent to the TV as a file: the TV's own YouTube app is opened and told which video to
 * play, through YouTube's "lounge" (what the phone app's Cast button does). This is the session with that
 * lounge, worked out after the casttube package.
 */
class YouTubeLounge(private val screenId: String, private val poster: FormPoster = HttpFormPoster) {
    init {
        // The TV names its screen, and that name goes on to YouTube: only what such a name looks like is passed on.
        if (!SCREEN_ID.matches(screenId)) throw IOException("the TV's YouTube app did not say which screen it is")
    }

    private var loungeToken = ""
    private var sid = ""
    private var gsessionId = ""
    private var rid = 0
    private var requestCount = 0

    /** Plays the video now, in a new session (so with an empty queue). Blocks; not for the main thread. */
    fun playVideo(videoId: String, listId: String = "", startSeconds: Int = 0) {
        fetchLoungeToken()
        bind()
        val prefix = "req$requestCount"
        val form = linkedMapOf(
            "${prefix}_listId" to listId,
            "${prefix}__sc" to "setPlaylist",  // the command: a field of the message like the others, so under its number too
            "${prefix}_currentTime" to startSeconds.toString(),
            "${prefix}_currentIndex" to "-1",
            "${prefix}_audioOnly" to "false",
            "${prefix}_videoId" to videoId,
            "count" to "1",
        )
        val query = linkedMapOf("SID" to sid, "gsessionid" to gsessionId, "RID" to rid.toString(), "VER" to "8", "CVER" to "1")
        post(BIND_URL, query, form, mapOf(LOUNGE_HEADER to loungeToken))
        requestCount++
    }

    private fun fetchLoungeToken() {
        val answer = post(TOKEN_URL, emptyMap(), mapOf("screen_ids" to screenId), emptyMap())
        loungeToken = try {
            JSONObject(answer.body).getJSONArray("screens").getJSONObject(0).getString("loungeToken")
        } catch (_: Exception) {
            throw IOException("YouTube did not give this TV a session")
        }
    }

    private fun bind() {
        rid = 0
        requestCount = 0
        val query = linkedMapOf("RID" to rid.toString(), "VER" to "8", "CVER" to "1")
        val answer = post(BIND_URL, query, BIND_DATA, mapOf(LOUNGE_HEADER to loungeToken))
        sid = SID.find(answer.body)?.groupValues?.get(1) ?: throw IOException("YouTube did not start a session with the TV")
        gsessionId = GSESSION.find(answer.body)?.groupValues?.get(1)
            ?: throw IOException("YouTube did not start a session with the TV")
    }

    private fun post(url: String, query: Map<String, String>, form: Map<String, String>, headers: Map<String, String>): FormAnswer {
        val all = LinkedHashMap(headers)
        all["Origin"] = BASE
        val answer = poster.post(url, query, form, all)
        rid++
        if (answer.code !in 200..299) throw IOException("YouTube answered ${answer.code}")
        return answer
    }

    companion object {
        private const val BASE = "https://www.youtube.com/"
        private const val BIND_URL = BASE + "api/lounge/bc/bind"
        private const val TOKEN_URL = BASE + "api/lounge/pairing/get_lounge_token_batch"
        private const val LOUNGE_HEADER = "X-YouTube-LoungeId-Token"
        private val SCREEN_ID = Regex("^[A-Za-z0-9_-]{8,128}$")
        private val SID = Regex("\"c\",\"(.*?)\",\"")
        private val GSESSION = Regex("\"S\",\"(.*?)\"]")
        private val BIND_DATA = linkedMapOf(
            "device" to "REMOTE_CONTROL", "id" to "aaaaaaaaaaaaaaaaaaaaaaaaaa", "name" to "Torrent Cast",
            "mdx-version" to "3", "pairing_type" to "cast", "app" to "android-phone-13.14.55",
        )
    }
}

object HttpFormPoster : FormPoster {
    override fun post(url: String, query: Map<String, String>, form: Map<String, String>, headers: Map<String, String>): FormAnswer {
        val full = if (query.isEmpty()) url else url + "?" + encode(query)
        val connection = URL(full).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.outputStream.use { it.write(encode(form).toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readAtMost(MAX_ANSWER).toString(Charsets.UTF_8) } ?: ""
            return FormAnswer(code, body)
        } finally {
            connection.disconnect()
        }
    }

    private fun encode(values: Map<String, String>): String =
        values.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }

    private const val MAX_ANSWER = 256 * 1024
}

/**
 * Opens the TV's YouTube app and has it play the video. Throws when the TV has no YouTube app, the app does
 * not say which screen it is, or YouTube does not answer.
 */
suspend fun CastClient.castYouTube(video: Links.YouTube, poster: FormPoster = HttpFormPoster) {
    launch(APP_YOUTUBE)
    val ask = JSONObject().put("type", "getMdxSessionStatus")
    val screenId = coroutineScope {
        var asking: Job? = null
        try {
            withTimeoutOrNull(15_000) {
                messages
                    .onSubscription {
                        // The app has only just opened: it may not answer the first time it is asked.
                        asking = this@coroutineScope.launch {
                            repeat(15) {
                                runCatching { sendToApp(NS_YOUTUBE, JSONObject(ask.toString())) }
                                delay(1000)
                            }
                        }
                    }
                    .mapNotNull { message -> screenIdIn(message) }
                    .first()
            }
        } finally {
            asking?.cancel()
        }
    } ?: throw CastException("the TV's YouTube app did not answer")
    withContext(Dispatchers.IO) {
        YouTubeLounge(screenId, poster).playVideo(video.videoId, video.listId, video.startSeconds)
    }
}

private fun screenIdIn(message: CastMessage): String? {
    if (message.namespace != NS_YOUTUBE) return null
    val data = runCatching { JSONObject(message.payload) }.getOrNull() ?: return null
    if (data.optString("type") != "mdxSessionStatus") return null
    return data.optJSONObject("data")?.optString("screenId")?.takeIf { it.isNotEmpty() }
}
