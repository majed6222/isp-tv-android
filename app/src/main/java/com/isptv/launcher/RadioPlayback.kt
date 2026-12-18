package com.isptv.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor

/**
 * The radio keeps playing when its screen is left: one player for the whole app, a notification while it
 * plays, and a small bar on Home. All calls come from the main thread.
 */
object RadioPlayback {

    val spectrum = RadioActivity.Spectrum()
    var player: ExoPlayer? = null
        private set
    var name = ""
        private set
    var logo = ""
        private set
    var song = ""
        private set
    private var app: Context? = null
    private val listeners = LinkedHashSet<() -> Unit>()

    val active get() = player != null && name.isNotEmpty()
    val playing get() = player?.playWhenReady == true

    fun listen(listener: () -> Unit) { listeners.add(listener) }
    fun unlisten(listener: () -> Unit) { listeners.remove(listener) }
    private fun changed() {
        for (listener in listeners.toList()) try { listener() } catch (e: Exception) { }
        app?.let { RadioService.refresh(it) }
    }

    // Some streams send a fixed text in place of the song: the server program's own sample song
    // ("DJ Mike Llama - Llama Whippin' Intro"), "Unknown", the address, or the station's own name.
    private val junk = Regex("(?i)llama|whippin|winamp|shoutcast|icecast|unknown|untitled|no ?name|advert|commercial|stream ?title|^live$|^on ?air$|https?:|www\\.|\\.(mp3|aac|m3u8?)\\b|^[\\W\\d_]*$")

    private fun junkTitle(text: String): Boolean {
        if (junk.containsMatchIn(text.trim())) return true
        return name.isNotEmpty() && AllChannels.key(text).let { it.isNotEmpty() && AllChannels.key(name).contains(it) }
    }

    fun player(context: Context): ExoPlayer? {
        player?.let { return it }
        val appContext = context.applicationContext
        app = appContext
        return try {
            // The sound passes through the spectrum on its way to the speaker, so the bars follow the music.
            val renderers = object : DefaultRenderersFactory(appContext) {
                override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                    DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(TeeAudioProcessor(spectrum))).build()
            }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            val made = ExoPlayer.Builder(appContext, renderers).build()
            // A phone call or another app's sound pauses the radio.
            made.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            made.addListener(object : Player.Listener {
                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    // Many internet radios send the song as "Artist - Title" with the stream.
                    val title = mediaMetadata.title?.toString()?.trim().orEmpty()
                    val artist = mediaMetadata.artist?.toString()?.trim().orEmpty()
                    val text = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" – ")
                    if (text.isNotEmpty() && text != song && !junkTitle(text) && !text.equals(name, ignoreCase = true)) {
                        song = text
                        changed()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) = changed()
            })
            player = made
            made
        } catch (e: Exception) {
            null
        }
    }

    fun play(context: Context, stationName: String, url: String, stationLogo: String) {
        val p = player(context) ?: return
        name = stationName
        logo = stationLogo
        song = ""
        spectrum.reset()
        p.setMediaItem(MediaItem.fromUri(Uri.parse(url)))
        p.prepare()
        p.playWhenReady = true
        RadioService.start(context)
        changed()
    }

    fun toggle() {
        val p = player ?: return
        p.playWhenReady = !p.playWhenReady
    }

    fun stop(context: Context) {
        val wasActive = player != null
        player?.release()
        player = null
        name = ""
        song = ""
        spectrum.reset()
        if (wasActive) {
            context.applicationContext.stopService(Intent(context.applicationContext, RadioService::class.java))
            for (listener in listeners.toList()) try { listener() } catch (e: Exception) { }
        }
    }
}

/** Keeps the app alive while the radio plays in the background, with a notification to open or stop it. */
class RadioService : Service() {

    companion object {
        private const val ID = 7
        private const val CHANNEL = "radio"

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, RadioService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.applicationContext.startForegroundService(intent)
                else context.applicationContext.startService(intent)
            } catch (e: Exception) {
            }
        }

        fun refresh(context: Context) {
            if (!RadioPlayback.active) return
            try {
                (context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ID, build(context))
            } catch (e: Exception) {
            }
        }

        private fun build(context: Context): Notification {
            val manager = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "রেডিও", NotificationManager.IMPORTANCE_LOW))
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(context, 1, Intent(context, RadioActivity::class.java), flags)
            val stop = PendingIntent.getService(context, 2, Intent(context, RadioService::class.java).setAction("stop"), flags)
            val toggle = PendingIntent.getService(context, 3, Intent(context, RadioService::class.java).setAction("toggle"), flags)
            @Suppress("DEPRECATION")
            val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
            val playing = RadioPlayback.playing
            return builder
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("♪ " + RadioPlayback.name)
                .setContentText(RadioPlayback.song.ifEmpty { if (playing) "রেডিও চলছে" else "থেমে আছে" })
                .setContentIntent(open)
                .setOngoing(playing)
                .addAction(Notification.Action.Builder(
                    Icon.createWithResource(context, if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play),
                    if (playing) "থামান" else "চালান", toggle).build())
                .addAction(Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel), "বন্ধ", stop).build())
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "stop" -> {
                android.os.Handler(mainLooper).post { RadioPlayback.stop(this) }
                stopSelf()
                return START_NOT_STICKY
            }
            "toggle" -> android.os.Handler(mainLooper).post { RadioPlayback.toggle() }
        }
        if (!RadioPlayback.active) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, build(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(ID, build(this))
        } catch (e: Exception) {
        }
        return START_NOT_STICKY
    }

    // Swiping the app away from recent apps stops the radio too.
    override fun onTaskRemoved(rootIntent: Intent?) {
        RadioPlayback.stop(this)
        stopSelf()
    }
}
