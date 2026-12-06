package com.yani.client.download

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.yani.client.data.ApiException
import com.yani.client.data.Prefs
import com.yani.client.data.Video
import com.yani.client.data.YummyApi
import com.yani.client.data.isFinished
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/** How far an episode was watched, in seconds; [date] (Unix seconds) tells which of two marks is newer. */
@Serializable
data class WatchMark(val position: Double, val duration: Double = 0.0, val date: Long = 0) {
    /** 0..1 of the episode, or null while its length is unknown; [fallbackDuration] is used when the mark has none. */
    fun fraction(fallbackDuration: Double?): Float? =
        (duration.takeIf { it > 0 } ?: fallbackDuration?.takeIf { it > 0 })?.let { (position / it).toFloat().coerceIn(0f, 1f) }

    fun finished(fallbackDuration: Double?): Boolean =
        isFinished(position, duration.takeIf { it > 0 } ?: fallbackDuration ?: 0.0)
}

/** Progress of one episode watched offline that has not reached the server yet. */
@Serializable
data class PendingProgress(
    val videoId: Long,
    /** The account that was active while watching. */
    val userId: Int,
    val position: Int,
    val duration: Int,
    val times: List<Int>,
)

/**
 * Watch progress of downloaded episodes, per account: the downloads list shows it, the offline player resumes from it,
 * and what was watched offline is sent to the account (the same request the online player makes) as soon as there is
 * a connection. Progress from the account (watched online or on another device) is kept for downloaded episodes,
 * so the list is right without a connection too.
 */
class OfflineProgress(
    context: Context,
    private val json: Json,
    private val api: YummyApi,
    private val prefs: Prefs,
    private val scope: CoroutineScope,
    private val isDownloaded: (videoId: Long) -> Boolean,
) {
    private val sp = context.getSharedPreferences("offline_progress", Context.MODE_PRIVATE)
    private val serializer = ListSerializer(PendingProgress.serializer())
    private val marksSerializer = MapSerializer(Long.serializer(), WatchMark.serializer())
    private val syncLock = Mutex()

    /** Positions the offline player saved before progress was kept per account: they count for every account until a newer mark. */
    private val legacy: Map<Long, WatchMark> = sp.all.mapNotNull { (key, value) ->
        val videoId = key.takeIf { it.startsWith(LEGACY_POSITION) }?.removePrefix(LEGACY_POSITION)?.toLongOrNull()
        val position = (value as? Float)?.toDouble()?.takeIf { it >= 0 }
        if (videoId != null && position != null) videoId to WatchMark(position) else null
    }.toMap()

    private val _marks = MutableStateFlow(legacy + readMarks(prefs.session.value?.userId))
    /** Progress of the active account (or of nobody logged in) by video id. */
    val marks: StateFlow<Map<Long, WatchMark>> = _marks.asStateFlow()

    init {
        scope.launch {
            prefs.session.collect { session -> synchronized(this@OfflineProgress) { _marks.value = legacy + readMarks(session?.userId) } }
        }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        runCatching {
            connectivity?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch { sync() }
                }
            })
        }
    }

    /** Where watching stopped last time, seconds: in the offline player, online or on another device. */
    fun position(videoId: Long): Double? = _marks.value[videoId]?.position

    /** Saves the position and queues [times] (seconds seen) for the account. */
    @Synchronized
    fun record(videoId: Long, position: Double, duration: Double, times: Collection<Int>) {
        val editor = sp.edit()
        val userId = prefs.session.value?.userId
        putMarks(editor, userId, mapOf(videoId to WatchMark(position, duration, System.currentTimeMillis() / 1000)))
        if (userId != null && times.isNotEmpty()) {
            val pending = readPending()
            val previous = pending.find { it.videoId == videoId && it.userId == userId }
            val merged = PendingProgress(
                videoId = videoId,
                userId = userId,
                position = position.toInt(),
                duration = duration.toInt(),
                times = ((previous?.times ?: emptyList()) + times).distinct().sorted(),
            )
            editor.putString(K_PENDING, json.encodeToString(serializer, pending.filter { it !== previous } + merged))
        }
        editor.apply()
    }

    /** Keeps the account's progress of downloaded episodes from a fresh list of [videos] where it is newer than the one known. */
    @Synchronized
    fun remember(videos: List<Video>) {
        val known = _marks.value
        val newer = videos.mapNotNull { video ->
            val watched = video.watched ?: return@mapNotNull null
            if (known[video.id]?.let { it.date >= watched.date } == true || !isDownloaded(video.id)) return@mapNotNull null
            video.id to WatchMark(watched.endTime, video.duration ?: 0.0, watched.date)
        }.toMap()
        if (newer.isEmpty()) return
        val editor = sp.edit()
        putMarks(editor, prefs.session.value?.userId, newer)
        editor.apply()
    }

    /**
     * Loads the account's progress of these anime, e.g. episodes watched on the website since they were downloaded.
     * Stops at the first network error: without a connection the stored progress is shown.
     */
    suspend fun refresh(animeIds: Collection<Int>) {
        if (prefs.session.value == null) return
        for (animeId in animeIds) {
            try {
                remember(api.videos(animeId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                Log.w(TAG, "progress of anime $animeId not loaded", e)
            } catch (_: IOException) {
                return
            } catch (e: Exception) {
                Log.w(TAG, "progress of anime $animeId not loaded", e)
            }
        }
    }

    /** Sends queued progress. Entries of accounts that were logged out are dropped; network errors keep them. */
    suspend fun sync() = syncLock.withLock {
        for (item in synchronized(this) { readPending() }) {
            val account = prefs.accounts.value.find { it.userId == item.userId }
            val sent = account == null || try {
                api.markWatched(item.videoId, item.position, item.duration, item.times, token = account.token)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // Refused by the server (e.g. the video is gone): retrying would not help, unless the anti-bot layer answered.
                Log.w(TAG, "offline progress of ${item.videoId} rejected", e)
                !e.isRejectedAsBot
            } catch (_: Exception) {
                false
            }
            if (sent) removePending(item)
        }
    }

    @Synchronized
    private fun removePending(item: PendingProgress) {
        // Compared by value: the entry may have been replaced by newer progress meanwhile.
        val rest = readPending().filter { it != item }
        sp.edit().putString(K_PENDING, json.encodeToString(serializer, rest)).apply()
    }

    private fun readPending(): List<PendingProgress> =
        sp.getString(K_PENDING, null)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() } ?: emptyList()

    private fun readMarks(userId: Int?): Map<Long, WatchMark> =
        sp.getString(marksKey(userId), null)?.let { runCatching { json.decodeFromString(marksSerializer, it) }.getOrNull() } ?: emptyMap()

    private fun putMarks(editor: SharedPreferences.Editor, userId: Int?, changes: Map<Long, WatchMark>) {
        val own = readMarks(userId) + changes
        editor.putString(marksKey(userId), json.encodeToString(marksSerializer, own))
        if (userId == prefs.session.value?.userId) _marks.value = legacy + own
    }

    private fun marksKey(userId: Int?) = "marks_" + (userId?.toString() ?: "guest")

    private companion object {
        const val TAG = "OfflineProgress"
        const val K_PENDING = "pending"
        const val LEGACY_POSITION = "pos_"
    }
}
