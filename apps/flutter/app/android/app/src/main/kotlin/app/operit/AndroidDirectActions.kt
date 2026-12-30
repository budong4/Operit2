package app.operit

import android.app.Activity
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject

/** Executes native Android direct actions (media intents, playback keys, deep links, alarms) without UI clicking. */
internal class AndroidDirectActions(
    private val context: Activity,
    private val uiServer: AndroidUiServer,
) {
    private companion object {
        private const val MEDIA_BROWSER_ACTION = "android.media.browse.MediaBrowserService"
        private val PREFERRED_MUSIC_PACKAGES = listOf(
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.apple.android.music",
            "com.netease.cloudmusic",
            "com.tencent.qqmusic",
            "com.kugou.android",
            "cn.kuwo.player",
            "com.miui.player",
            "com.amazon.mp3",
            "com.soundcloud.android",
            "deezer.android.app",
        )
        private val NON_MUSIC_DEPRIORITY = setOf(
            "com.google.android.youtube",
            "tv.danmaku.bili",
            "com.ss.android.ugc.aweme",
        )
    }

    private val pm = context.packageManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private data class MediaAppRecord(
        val packageName: String,
        val appName: String,
        val supportsDirectPlay: Boolean,
        val supportsMediaBrowser: Boolean,
        val launchable: Boolean,
        val directPlayComponent: String?,
    )

    /** Routes one structured direct action to its native Android handler. */
    fun execute(action: String, params: JSONObject): JSONObject = when (action) {
        "list_media_apps" -> listMediaApps()
        "play_media" -> playMedia(params)
        "media_control" -> mediaControl(params)
        "open_uri" -> openUri(params)
        "set_alarm" -> setAlarm(params)
        "set_timer" -> setTimer(params)
        else -> throw IllegalArgumentException("Unsupported Android direct action: $action")
    }

    /** Discovers installed music/media players and whether they accept direct search-and-play intents. */
    private fun discoverMediaApps(): List<MediaAppRecord> {
        val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
        val directHandlers = linkedMapOf<String, String>()
        for (info in pm.queryIntentActivities(searchIntent, PackageManager.MATCH_DEFAULT_ONLY)) {
            val activity = info.activityInfo ?: continue
            directHandlers.putIfAbsent(
                activity.packageName,
                ComponentName(activity.packageName, activity.name).flattenToString(),
            )
        }
        val browserPackages = pm.queryIntentServices(Intent(MEDIA_BROWSER_ACTION), 0)
            .mapNotNull { it.serviceInfo?.packageName }
            .toHashSet()
        val musicCategoryPackages = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC),
            0,
        ).mapNotNull { it.activityInfo?.packageName }.toHashSet()

        val candidates = linkedSetOf<String>()
        candidates.addAll(directHandlers.keys)
        candidates.addAll(musicCategoryPackages)
        for (pkg in PREFERRED_MUSIC_PACKAGES) {
            if (isInstalled(pkg)) candidates.add(pkg)
        }

        return candidates.mapNotNull { pkg ->
            val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
            val label = runCatching { pm.getApplicationLabel(appInfo)?.toString()?.trim() }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: pkg
            val launchable = pm.getLaunchIntentForPackage(pkg) != null
            val directComponent = directHandlers[pkg]
            if (directComponent == null && !launchable) return@mapNotNull null
            MediaAppRecord(
                packageName = pkg,
                appName = label,
                supportsDirectPlay = directComponent != null,
                supportsMediaBrowser = pkg in browserPackages,
                launchable = launchable,
                directPlayComponent = directComponent,
            )
        }.sortedWith(
            compareBy<MediaAppRecord>(
                { !it.supportsDirectPlay },
                { priorityRank(it.packageName) },
                { it.appName.lowercase() },
            ),
        )
    }

    private fun priorityRank(packageName: String): Int {
        val preferred = PREFERRED_MUSIC_PACKAGES.indexOf(packageName)
        if (preferred >= 0) return preferred
        if (packageName in NON_MUSIC_DEPRIORITY) return 1000
        return 500
    }

    private fun isInstalled(packageName: String): Boolean =
        runCatching { pm.getApplicationInfo(packageName, 0) }.isSuccess

    private fun serializeMediaApps(apps: List<MediaAppRecord>): JSONArray {
        val array = JSONArray()
        for (app in apps) {
            array.put(
                JSONObject()
                    .put("packageName", app.packageName)
                    .put("appName", app.appName)
                    .put("supportsDirectPlay", app.supportsDirectPlay)
                    .put("supportsMediaBrowser", app.supportsMediaBrowser)
                    .put("launchable", app.launchable),
            )
        }
        return array
    }

    private fun listMediaApps(): JSONObject {
        val apps = discoverMediaApps()
        return JSONObject()
            .put("apps", serializeMediaApps(apps))
            .put("audioActive", audioManager.isMusicActive)
            .put("recommendedPackage", apps.firstOrNull { it.supportsDirectPlay }?.packageName ?: JSONObject.NULL)
    }

    /** Plays or searches music in an installed media app, using a headless virtual display when privileged. */
    private fun playMedia(params: JSONObject): JSONObject {
        val query = params.optString("query", "").trim()
        val artist = params.optString("artist", "").trim()
        val title = params.optString("title", "").trim()
        val album = params.optString("album", "").trim()
        val requestedPackage = params.optString("package_name", "").trim()
        val background = params.optBoolean("background", true)

        val discovered = discoverMediaApps()
        val selected = if (requestedPackage.isNotEmpty()) {
            discovered.firstOrNull { it.packageName == requestedPackage }
                ?: run {
                    val info = runCatching { pm.getApplicationInfo(requestedPackage, 0) }.getOrNull()
                        ?: throw IllegalArgumentException("Requested media app is not installed: $requestedPackage")
                    val label = runCatching { pm.getApplicationLabel(info)?.toString()?.trim() }
                        .getOrNull()?.takeIf { it.isNotEmpty() } ?: requestedPackage
                    val resolved = pm.queryIntentActivities(
                        Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(requestedPackage),
                        PackageManager.MATCH_DEFAULT_ONLY,
                    ).firstOrNull()?.activityInfo?.let {
                        ComponentName(it.packageName, it.name).flattenToString()
                    }
                    MediaAppRecord(
                        packageName = requestedPackage,
                        appName = label,
                        supportsDirectPlay = resolved != null,
                        supportsMediaBrowser = false,
                        launchable = pm.getLaunchIntentForPackage(requestedPackage) != null,
                        directPlayComponent = resolved,
                    )
                }
        } else {
            discovered.firstOrNull { it.supportsDirectPlay }
                ?: throw IllegalStateException(
                    "No installed media app declares Android MEDIA_PLAY_FROM_SEARCH support. " +
                        "Discovered media apps: ${discovered.joinToString { "${it.appName} (${it.packageName})" }}",
                )
        }

        val effectiveQuery = when {
            query.isNotEmpty() -> query
            title.isNotEmpty() && artist.isNotEmpty() -> "$artist $title"
            title.isNotEmpty() -> title
            artist.isNotEmpty() -> artist
            album.isNotEmpty() -> album
            else -> ""
        }

        val focus = when {
            title.isNotEmpty() -> MediaStore.Audio.Media.ENTRY_CONTENT_TYPE
            artist.isNotEmpty() -> MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE
            album.isNotEmpty() -> MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE
            else -> "vnd.android.cursor.item/*"
        }

        val extras = JSONObject()
            .put(SearchManager.QUERY, effectiveQuery)
            .put(MediaStore.EXTRA_MEDIA_FOCUS, focus)
        if (artist.isNotEmpty()) extras.put(MediaStore.EXTRA_MEDIA_ARTIST, artist)
        if (title.isNotEmpty()) extras.put(MediaStore.EXTRA_MEDIA_TITLE, title)
        if (album.isNotEmpty()) extras.put(MediaStore.EXTRA_MEDIA_ALBUM, album)

        val directComponent = selected.directPlayComponent
            ?: throw IllegalStateException(
                "${selected.appName} (${selected.packageName}) does not handle MEDIA_PLAY_FROM_SEARCH directly. " +
                    "Direct-play capable apps installed: " +
                    discovered.filter { it.supportsDirectPlay }.joinToString { "${it.appName} (${it.packageName})" },
            )

        val wasActive = audioManager.isMusicActive
        val (executionMode, backgroundFallbackReason) = dispatchIntent(
            action = MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH,
            uri = null,
            packageName = selected.packageName,
            component = directComponent,
            extras = extras,
            background = background,
        )

        var audioActive = waitForAudioActive(if (wasActive) 600L else 2000L)
        if (!audioActive && effectiveQuery.isEmpty()) {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            audioActive = waitForAudioActive(1000L)
        }

        return JSONObject()
            .put("ok", true)
            .put("packageName", selected.packageName)
            .put("appName", selected.appName)
            .put("query", effectiveQuery)
            .put("executionMode", executionMode)
            .put("backgroundFallbackReason", backgroundFallbackReason ?: JSONObject.NULL)
            .put("audioActive", audioActive)
            .put("availableMediaApps", serializeMediaApps(discovered))
    }

    /** Controls system media transport keys and music volume entirely in the background. */
    private fun mediaControl(params: JSONObject): JSONObject {
        val command = params.getString("command").trim().lowercase()
        when (command) {
            "play" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            "pause" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            "play_pause", "toggle" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "next" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            "previous", "prev" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "stop" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
            "volume_up" -> audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            "volume_down" -> audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            "mute" -> audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            "unmute" -> audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            "set_volume" -> {
                require(params.has("volume_percent")) { "volume_percent is required for set_volume" }
                val percent = params.getDouble("volume_percent").coerceIn(0.0, 100.0)
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = Math.round(max * (percent / 100.0)).toInt().coerceIn(0, max)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
            else -> throw IllegalArgumentException("Unsupported media_control command: $command")
        }
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return JSONObject()
            .put("ok", true)
            .put("command", command)
            .put("audioActive", audioManager.isMusicActive)
            .put("streamVolume", current)
            .put("maxVolume", max)
            .put("volumePercent", Math.round(current * 100.0 / max))
    }

    /** Opens a URI or Android Action Intent directly (deep link, settings page, call/mail, or background intent). */
    private fun openUri(params: JSONObject): JSONObject {
        val uri = params.optString("uri", "").trim().takeIf { it.isNotEmpty() }
        val action = params.optString("action", "").trim().ifEmpty { Intent.ACTION_VIEW }
        val packageName = params.optString("package_name", "").trim().takeIf { it.isNotEmpty() }
        val background = params.optBoolean("background", false)
        val extras = params.optJSONObject("extras")
        require(uri != null || action != Intent.ACTION_VIEW) { "Provide either uri or a specific Android intent action" }

        val probe = buildAndroidIntent(action, uri, packageName, null, extras)
        val resolved = pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?: throw IllegalStateException("No Android activity can handle action=$action uri=${uri ?: ""} package=${packageName ?: ""}")
        val component = ComponentName(resolved.packageName, resolved.name).flattenToString()

        val (executionMode, backgroundFallbackReason) = dispatchIntent(
            action = action,
            uri = uri,
            packageName = packageName,
            component = component,
            extras = extras,
            background = background,
        )
        return JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("uri", uri ?: JSONObject.NULL)
            .put("resolvedPackage", resolved.packageName)
            .put("resolvedComponent", component)
            .put("executionMode", executionMode)
            .put("backgroundFallbackReason", backgroundFallbackReason ?: JSONObject.NULL)
    }

    /** Sets a system alarm directly via Android AlarmClock without navigating the Clock UI. */
    private fun setAlarm(params: JSONObject): JSONObject {
        val hour = params.getInt("hour")
        val minutes = params.getInt("minutes")
        require(hour in 0..23) { "hour must be between 0 and 23" }
        require(minutes in 0..59) { "minutes must be between 0 and 59" }
        val message = params.optString("message", "").trim()
        val skipUi = params.optBoolean("skip_ui", true)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minutes)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            if (message.isNotEmpty()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
            val daysJson = params.optJSONArray("days")
            if (daysJson != null && daysJson.length() > 0) {
                val days = ArrayList<Int>(daysJson.length())
                for (i in 0 until daysJson.length()) {
                    val day = daysJson.getInt(i)
                    require(day in 1..7) { "Alarm days must be Calendar day constants 1 (Sun) through 7 (Sat)" }
                    days.add(day)
                }
                putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, days)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        check(intent.resolveActivity(pm) != null) { "No system clock app handles ACTION_SET_ALARM" }
        context.startActivity(intent)
        return JSONObject()
            .put("ok", true)
            .put("hour", hour)
            .put("minutes", minutes)
            .put("message", message)
            .put("skipUi", skipUi)
    }

    /** Starts a countdown timer directly via Android AlarmClock without navigating the Clock UI. */
    private fun setTimer(params: JSONObject): JSONObject {
        val seconds = params.getInt("seconds")
        require(seconds > 0) { "seconds must be positive" }
        val message = params.optString("message", "").trim()
        val skipUi = params.optBoolean("skip_ui", true)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            if (message.isNotEmpty()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        check(intent.resolveActivity(pm) != null) { "No system clock app handles ACTION_SET_TIMER" }
        context.startActivity(intent)
        return JSONObject()
            .put("ok", true)
            .put("seconds", seconds)
            .put("message", message)
            .put("skipUi", skipUi)
    }

    private fun dispatchIntent(
        action: String,
        uri: String?,
        packageName: String?,
        component: String?,
        extras: JSONObject?,
        background: Boolean,
    ): Pair<String, String?> {
        var fallbackReason: String? = null
        if (background && uiServer.isAuthorized()) {
            try {
                uiServer.launchBackgroundIntent(
                    action = action,
                    uri = uri,
                    packageName = packageName,
                    component = component,
                    extras = extras,
                )
                return "background_virtual_display" to null
            } catch (error: Throwable) {
                fallbackReason = error.message ?: error.toString()
            }
        }
        val intent = buildAndroidIntent(action, uri, packageName, component, extras)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return "foreground_intent" to fallbackReason
    }

    private fun buildAndroidIntent(
        action: String,
        uri: String?,
        packageName: String?,
        component: String?,
        extras: JSONObject?,
    ): Intent {
        val intent = Intent(action)
        if (!uri.isNullOrBlank()) intent.data = Uri.parse(uri)
        if (!packageName.isNullOrBlank()) intent.setPackage(packageName)
        if (!component.isNullOrBlank()) {
            intent.component = ComponentName.unflattenFromString(component)
        }
        if (extras != null) {
            val keys = extras.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                when (val value = extras.opt(key)) {
                    is String -> intent.putExtra(key, value)
                    is Boolean -> intent.putExtra(key, value)
                    is Int -> intent.putExtra(key, value)
                    is Long -> intent.putExtra(key, value)
                    is Double -> intent.putExtra(key, value)
                }
            }
        }
        return intent
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now + 10, KeyEvent.ACTION_UP, keyCode, 0))
    }

    private fun waitForAudioActive(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (audioManager.isMusicActive) return true
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return audioManager.isMusicActive
    }
}
