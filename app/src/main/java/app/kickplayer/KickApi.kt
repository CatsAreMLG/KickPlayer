package app.kickplayer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

class KickException(message: String) : Exception(message)

// One playable thing: a live channel or a VOD.
// mediaId is the channel slug for live, "vod:<uuid>" for VODs.
data class KickStream(
    val mediaId: String,
    val playbackUrl: String,
    val title: String,
    val streamer: String,
    val avatarUrl: String?,
    val isLive: Boolean,
    val thumbnailUrl: String? = null,
    val durationMs: Long = 0L,
    val channelSlug: String? = null,
)

const val EXTRA_CHANNEL_SLUG = "channelSlug"

data class KickVod(
    val uuid: String,
    val title: String,
    val startTime: String,
    val durationMs: Long,
    val thumbnailUrl: String?,
)

// A channel's current state, for the LIVE / OFFLINE badges on the home screen.
data class ChannelStatus(
    val slug: String,
    val streamer: String,
    val isLive: Boolean,
    val title: String,
    val thumbnailUrl: String?,
    val avatarUrl: String?,
)

// Speed locked at 1x so a paused stream stays where you left it instead of
// ExoPlayer slowly speeding up to catch the live edge. Only applies to live.
val LIVE_CONFIG: MediaItem.LiveConfiguration = MediaItem.LiveConfiguration.Builder()
    .setMinPlaybackSpeed(1f)
    .setMaxPlaybackSpeed(1f)
    .build()

fun KickStream.toMediaItem(): MediaItem {
    val uri = Uri.parse(playbackUrl)
    return MediaItem.Builder()
        .setMediaId(mediaId)
        .setUri(uri)
        .setMimeType(MimeTypes.APPLICATION_M3U8)
        // Media3 can strip the URI when an item crosses from controller to session;
        // requestMetadata survives, and PlaybackService rebuilds the URI from it.
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
        .apply { if (isLive) setLiveConfiguration(LIVE_CONFIG) }
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(streamer)
                .setArtworkUri(avatarUrl?.let(Uri::parse))
                // Lets the screen look up the streamer's picture if it's missing.
                .setExtras(Bundle().apply { putString(EXTRA_CHANNEL_SLUG, channelSlug) })
                .build()
        )
        .build()
}

private val UUID_REGEX =
    Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

// Pulls the VOD id out of kick.com/video/<uuid> or kick.com/<channel>/videos/<uuid>.
fun extractVodUuid(input: String): String? = UUID_REGEX.find(input)?.value?.lowercase()

// Android's optString turns JSON null into the text "null"; this returns "" instead.
private fun JSONObject?.str(key: String): String =
    if (this == null || isNull(key)) "" else optString(key)

// Kick returns thumbnails either as a plain URL or as {"src": ...} / {"url": ...}.
private fun JSONObject?.thumb(): String? {
    if (this == null || isNull("thumbnail")) return null
    val url = when (val value = opt("thumbnail")) {
        is String -> value
        is JSONObject -> value.str("src").ifBlank { value.str("url") }
        else -> ""
    }
    return url.takeIf { it.startsWith("http") }
}

object KickApi {
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private const val VOD_PREFIX = "vod:"

    private val client = OkHttpClient()

    fun vodUuidOf(mediaId: String?): String? =
        mediaId?.takeIf { it.startsWith(VOD_PREFIX) }?.removePrefix(VOD_PREFIX)

    suspend fun resolveById(context: Context, mediaId: String): KickStream =
        if (mediaId.startsWith(VOD_PREFIX)) resolveVod(context, mediaId.removePrefix(VOD_PREFIX))
        else resolve(context, mediaId)

    // Live channel
    suspend fun resolve(context: Context, slug: String): KickStream {
        val json = fetchJson(context, "https://kick.com/api/v2/channels/$slug", "Channel \"$slug\" not found.")
        val root = parseObject(json)
        val user = root.optJSONObject("user") ?: throw KickException("Channel \"$slug\" not found.")
        val streamer = user.str("username").ifBlank { slug }
        val live = root.optJSONObject("livestream") ?: throw KickException("$streamer is offline.")
        val url = root.str("playback_url")
        if (url.isBlank()) throw KickException("$streamer is live, but Kick returned no stream URL.")
        return KickStream(
            mediaId = slug,
            playbackUrl = url,
            title = live.str("session_title").ifBlank { "Live" },
            streamer = streamer,
            avatarUrl = user.str("profile_pic").takeIf { it.startsWith("http") },
            isLive = true,
            thumbnailUrl = live.thumb(),
            channelSlug = slug,
        )
    }

    suspend fun channelStatus(context: Context, slug: String): ChannelStatus {
        val json = fetchJson(context, "https://kick.com/api/v2/channels/$slug", "Channel \"$slug\" not found.")
        val root = parseObject(json)
        val user = root.optJSONObject("user")
        val live = root.optJSONObject("livestream")
        return ChannelStatus(
            slug = slug,
            streamer = user.str("username").ifBlank { slug },
            isLive = live != null,
            title = live.str("session_title"),
            thumbnailUrl = live.thumb(),
            avatarUrl = user.str("profile_pic").takeIf { it.startsWith("http") },
        )
    }

    // Kick's numeric channel id, which the newer VOD API is keyed by.
    private val channelIds = mutableMapOf<String, String>()

    private suspend fun channelId(context: Context, slug: String): String {
        channelIds[slug]?.let { return it }
        val root = parseObject(
            fetchJson(context, "https://kick.com/api/v2/channels/$slug", "Channel \"$slug\" not found.")
        )
        val id = root.opt("id")?.toString()?.takeIf { it.isNotBlank() && it != "null" }
            ?: throw KickException("Channel \"$slug\" not found.")
        channelIds[slug] = id
        return id
    }

    // VODs from Kick's current API (web.kick.com), newest first.
    private suspend fun videosForChannelId(context: Context, creatorId: String): List<JSONObject> {
        val json = fetchJson(context, "https://web.kick.com/api/v1/channels/$creatorId/videos", "Channel not found.")
        val root = runCatching { JSONObject(json) }.getOrNull()
        val arr = root?.optJSONArray("data") ?: runCatching { JSONArray(json) }.getOrNull()
            ?: throw KickException("Unexpected response from Kick.")
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    // The newer API gives thumbnails as a srcSet ("url 1280w, url 640w, ...").
    // Picks the size closest to 640 pixels wide, which suits list rows.
    private fun JSONObject.vodThumb(): String? {
        val t = optJSONObject("thumbnail")
        t?.str("src")?.takeIf { it.startsWith("http") }?.let { return it }
        val srcSet = t?.str("srcSet").orEmpty().ifBlank { t?.str("srcset").orEmpty() }
        val options = srcSet.split(",").mapNotNull { part ->
            val bits = part.trim().split(Regex("\\s+"))
            val url = bits.firstOrNull()?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val width = bits.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
            url to width
        }
        return options.minByOrNull { kotlin.math.abs(it.second - 640) }?.first ?: thumb()
    }

    private fun JSONObject.toKickVod(): KickVod? {
        val id = str("id").ifBlank { optJSONObject("video").str("uuid") }.ifBlank { return null }
        return KickVod(
            uuid = id.lowercase(),
            title = str("title").ifBlank { str("session_title") }.ifBlank { "Untitled" },
            startTime = str("start_time").ifBlank { str("created_at") },
            durationMs = optLong("duration") * 1000, // the newer API counts seconds
            thumbnailUrl = vodThumb(),
        )
    }

    // Single VOD by uuid. Kick's current API hands out the video link through a
    // "playback" request; the old kick.com/api/v1/video endpoint stopped
    // including it, which is what broke every VOD.
    suspend fun resolveVod(context: Context, uuid: String): KickStream {
        val playbackJson = fetchJson(
            context,
            "https://web.kick.com/api/v1/stream/$uuid/playback",
            "VOD not found.",
            postBody = """{"video_player":{"player":{}},"video_session":{},"user_session":{"non_personalised_ads":true}}""",
        )
        val playback = parseObject(playbackJson)
        val creatorId = playback.optJSONObject("video_session").str("creator_id").ifBlank { null }

        // Title, thumbnail, length, and streamer come from the channel's VOD list.
        val video = creatorId?.let { id ->
            runCatching { videosForChannelId(context, id) }.getOrNull()
                ?.firstOrNull { it.str("id").equals(uuid, ignoreCase = true) }
        }
        val channel = video?.optJSONObject("channel")
        val channelSlug = channel.str("slug").ifBlank { null }
        creatorId?.let { id -> channelSlug?.let { channelIds[it] = id } }

        val url = playback.optJSONObject("playback_url").str("vod")
        if (url.isBlank()) {
            val problem = playback.optJSONObject("data")
                ?.let { listOf(it.str("type"), it.str("details")).filter(String::isNotBlank).joinToString(": ") }
            throw KickException(
                when {
                    video?.str("status") == "sub_only" -> "This VOD is for subscribers only."
                    !problem.isNullOrBlank() -> "Kick couldn't play this VOD ($problem)."
                    else -> "Kick returned no video URL. The VOD may be subscriber-only or deleted."
                }
            )
        }
        val avatar = channelSlug?.let { slug ->
            runCatching { channelStatus(context, slug).avatarUrl }.getOrNull()
        }
        val vod = video?.toKickVod()
        return KickStream(
            mediaId = VOD_PREFIX + uuid,
            playbackUrl = url,
            title = vod?.title ?: "VOD",
            streamer = channel.str("username").ifBlank { channelSlug ?: "Kick" },
            avatarUrl = avatar,
            isLive = false,
            thumbnailUrl = vod?.thumbnailUrl,
            durationMs = vod?.durationMs ?: 0L,
            channelSlug = channelSlug,
        )
    }

    // Recent VODs for a channel, newest first (Kick only exposes a recent window).
    suspend fun listVods(context: Context, slug: String): List<KickVod> {
        val id = channelId(context, slug)
        return videosForChannelId(context, id).mapNotNull { it.toKickVod() }
    }

    private fun parseObject(json: String): JSONObject =
        runCatching { JSONObject(json) }.getOrNull()
            ?: throw KickException("Unexpected response from Kick.")

    private suspend fun fetchJson(
        context: Context, url: String, notFound: String, postBody: String? = null,
    ): String =
        fetchDirect(url, notFound, postBody)
            ?: fetchViaWebView(context, url, postBody)
            ?: throw KickException("Kick blocked the request. Try again in a minute.")

    private fun looksLikeJson(text: String) = text.trimStart().let { it.startsWith("{") || it.startsWith("[") }

    // Plain HTTP request. Fast, but Cloudflare sometimes rejects it.
    private suspend fun fetchDirect(url: String, notFound: String, postBody: String?): String? =
        withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .apply {
                if (postBody != null) {
                    post(postBody.toRequestBody("application/json".toMediaType()))
                }
            }
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (response.code == 404) throw KickException(notFound)
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful && looksLikeJson(body)) body else null
            }
        }.getOrElse { if (it is KickException) throw it else null }
    }

    // Fallback: an invisible WebView, which passes Cloudflare's browser check.
    // For a GET it loads the URL and reads the JSON off the page. For a POST it
    // loads a page on the same site, then sends the request from inside it.
    private suspend fun fetchViaWebView(context: Context, url: String, postBody: String?): String? =
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(20_000) {
                suspendCancellableCoroutine { cont ->
                    val webView = WebView(context.applicationContext)
                    webView.settings.javaScriptEnabled = true
                    webView.settings.userAgentString = USER_AGENT
                    val done = { text: String ->
                        if (looksLikeJson(text) && cont.isActive) {
                            cont.resume(text)
                            Handler(Looper.getMainLooper()).post { webView.destroy() }
                        }
                    }
                    webView.addJavascriptInterface(object {
                        @android.webkit.JavascriptInterface
                        fun result(text: String) = Handler(Looper.getMainLooper()).post { done(text) }
                    }, "KP")
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, pageUrl: String?) {
                            if (postBody == null) {
                                view.evaluateJavascript(
                                    "document.body ? document.body.innerText : ''"
                                ) { raw ->
                                    // A challenge page finishes loading first, then redirects;
                                    // only resume once actual JSON shows up.
                                    done(JSONTokener(raw).nextValue() as? String ?: "")
                                }
                            } else {
                                view.evaluateJavascript(
                                    "fetch(${JSONObject.quote(url)}, {method: 'POST', " +
                                        "headers: {'Content-Type': 'application/json', 'Accept': 'application/json'}, " +
                                        "body: ${JSONObject.quote(postBody)}, credentials: 'include'})" +
                                        ".then(r => r.text()).then(t => KP.result(t)).catch(() => {});",
                                    null,
                                )
                            }
                        }
                    }
                    cont.invokeOnCancellation {
                        Handler(Looper.getMainLooper()).post { webView.destroy() }
                    }
                    val page = if (postBody == null) url
                    else android.net.Uri.parse(url).let { "${it.scheme}://${it.host}/" }
                    webView.loadUrl(page)
                }
            }
        }
}
