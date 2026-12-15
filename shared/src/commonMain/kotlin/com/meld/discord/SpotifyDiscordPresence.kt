package com.meld.discord

import com.metrolist.shared.discord.DiscordActivity
import com.metrolist.shared.settings.Settings
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile

/**
 * Shows what Meld plays in Discord the way Discord's own Spotify card looks: the name Spotify, no
 * application, no buttons and the Spotify cover as a `spotify:` asset key. Only the look changes; the
 * presence still leaves Meld's own Discord session, which is the only gateway a third-party app has.
 */
object SpotifyDiscordPresence {
    const val ACTIVITY_NAME = "Spotify"

    private const val OEMBED_URL = "https://open.spotify.com/oembed"
    private const val TRACK_URL = "https://open.spotify.com/track/"
    private const val USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The Spotify track a YouTube song plays for, read from the match table by Meld's Spotify module.
     * Answers null while that module is not set up, which only costs the cover.
     */
    @Volatile
    var trackIdForYoutubeId: suspend (String) -> String? = { null }

    private val lock = Mutex()

    // YouTube ids already asked about, which is what keeps this to one request per song.
    @Volatile private var asked: Set<String> = emptySet()

    // YouTube id to the Spotify image hash of its cover; null when Spotify had no cover for it.
    @Volatile private var covers: Map<String, String?> = emptyMap()

    fun isEnabled(): Boolean = Settings.shared.enableDiscordIntegration && Settings.shared.discordShowAsSpotify

    /** [activity] as Discord shows a Spotify one, or unchanged when the option is off. */
    fun style(activity: DiscordActivity): DiscordActivity =
        if (!isEnabled()) {
            activity
        } else {
            activity.copy(
                activityType = DiscordActivity.TYPE_LISTENING,
                name = ACTIVITY_NAME,
                smallImage = null,
                smallText = null,
                button1Label = null,
                button1Url = null,
                button2Label = null,
                button2Url = null,
            )
        }

    /** The `spotify:` asset key of the cover of [youtubeId], once [warm] found one. */
    fun coverKey(youtubeId: String?): String? =
        youtubeId?.let { id -> covers[id]?.let { "spotify:$it" } }

    /**
     * Asks Spotify, once per song, for the cover of the track [youtubeId] plays for, then calls [onReady]
     * so the presence can be sent again with it. A cover that cannot be found leaves the caller's own
     * image in place.
     */
    fun warm(
        youtubeId: String?,
        client: HttpClient,
        scope: CoroutineScope,
        onReady: () -> Unit,
    ) {
        if (!isEnabled() || youtubeId == null) return
        scope.launch {
            val firstAsk =
                lock.withLock {
                    if (youtubeId in asked) return@withLock false
                    asked = asked + youtubeId
                    true
                }
            if (!firstAsk) return@launch
            val hash = coverHashOf(youtubeId, client)
            lock.withLock { covers = covers + (youtubeId to hash) }
            if (hash != null) onReady()
        }
    }

    private suspend fun coverHashOf(
        youtubeId: String,
        client: HttpClient,
    ): String? =
        try {
            val trackId = trackIdForYoutubeId(youtubeId) ?: return null
            val response =
                client.get("$OEMBED_URL?url=$TRACK_URL$trackId") {
                    header(HttpHeaders.UserAgent, USER_AGENT)
                }
            if (response.status.value !in 200..299) return null
            // The oEmbed thumbnail is an i.scdn.co address, whose last segment is the key Discord resolves.
            json
                .parseToJsonElement(response.bodyAsText())
                .jsonObject["thumbnail_url"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.substringAfterLast('/')
                ?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
}
