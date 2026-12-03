package com.moviefox.moviefox

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import java.util.concurrent.atomic.AtomicInteger

class NativeExoPlayerPlugin private constructor(
    private val context: Context,
    private val engine: FlutterEngine
) : MethodChannel.MethodCallHandler {
    companion object {
        private const val CHANNEL = "moviefox/native_exoplayer"
        private const val VIEW = "moviefox/native_exoplayer_view"
        private val ids = AtomicInteger(1)
        private val players = mutableMapOf<Int, ExoPlayer>()
        private val sinks = mutableMapOf<Int, EventChannel.EventSink>()
        private val handlers = mutableMapOf<Int, Handler>()
        private val runnables = mutableMapOf<Int, Runnable>()

        fun register(context: Context, engine: FlutterEngine) {
            val plugin = NativeExoPlayerPlugin(context, engine)
            MethodChannel(engine.dartExecutor.binaryMessenger, CHANNEL).setMethodCallHandler(plugin)
            engine.platformViewsController.registry.registerViewFactory(VIEW, NativeExoPlayerViewFactory())
        }
        fun playerForView(id: Int): ExoPlayer = players[id] ?: error("Native ExoPlayer instance not found")
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            val args = call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()
            val id = (args["playerId"] as? Number)?.toInt()
            when (call.method) {
                "create" -> {
                    val playerId = ids.getAndIncrement()
                    val uri = Uri.parse(args["uri"]?.toString() ?: error("Missing media URI"))
                    val headers = (args["headers"] as? Map<*, *>)?.mapNotNull {
                        if (it.key == null || it.value == null) null else it.key.toString() to it.value.toString()
                    }?.toMap() ?: emptyMap()
                    val httpFactory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)
                    val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
                    val selector = DefaultTrackSelector(context).apply {
                        setParameters(buildUponParameters().clearVideoSizeConstraints()
                            .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                            .setExceedVideoConstraintsIfNecessary(true)
                            .setExceedRendererCapabilitiesIfNecessary(true).build())
                    }
                    val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
                    val player = ExoPlayer.Builder(context, renderers).setTrackSelector(selector)
                        .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dataSourceFactory))
                        .build()
                    player.repeatMode = Player.REPEAT_MODE_OFF
                    players[playerId] = player
                    attachEvents(playerId, player)
                    player.setMediaItem(MediaItem.fromUri(uri))
                    player.prepare()
                    result.success(playerId)
                }
                "play" -> { player(id).play(); result.success(null) }
                "pause" -> { player(id).pause(); result.success(null) }
                "seekTo" -> { player(id).seekTo((args["position"] as Number).toLong()); result.success(null) }
                "setVolume" -> { player(id).volume = (args["volume"] as Number).toFloat().coerceIn(0f, 1f); result.success(null) }
                "setSpeed" -> { player(id).setPlaybackSpeed((args["speed"] as Number).toFloat()); result.success(null) }
                "setLooping" -> {
                    player(id).repeatMode = if (args["looping"] == true) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                    result.success(null)
                }
                "getTracks" -> result.success(tracks(player(id)))
                "selectTrack" -> {
                    val p = player(id)
                    val groupIndex = (args["groupIndex"] as Number).toInt()
                    val trackIndex = (args["trackIndex"] as Number).toInt()
                    val group = p.currentTracks.groups.getOrNull(groupIndex) ?: error("Video track group no longer exists")
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(trackIndex))).build()
                    result.success(null)
                }
                "dispose" -> { if (id != null) release(id); result.success(null) }
                else -> result.notImplemented()
            }
        } catch (e: Exception) {
            result.error("NATIVE_EXOPLAYER_ERROR", e.message ?: e.javaClass.simpleName, null)
        }
    }

    private fun player(id: Int?): ExoPlayer {
        val playerId = id ?: error("Missing native ExoPlayer id")
        return players[playerId] ?: error("Native ExoPlayer instance not found")
    }

    private fun tracks(player: ExoPlayer): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        player.currentTracks.groups.forEachIndexed { groupIndex, group ->
            if (group.type == C.TRACK_TYPE_VIDEO) for (trackIndex in 0 until group.length) {
                val f = group.getTrackFormat(trackIndex)
                val label = f.label ?: if (f.height > 0) "${f.height}p" else "Video"
                out.add(mapOf("id" to "$groupIndex:$trackIndex", "width" to f.width,
                    "height" to f.height, "bitrate" to f.bitrate, "label" to label))
            }
        }
        return out
    }

    private fun attachEvents(id: Int, player: ExoPlayer) {
        val eventChannel = EventChannel(engine.dartExecutor.binaryMessenger, "moviefox/native_exoplayer/events/$id")
        eventChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) { sinks[id] = events; emit(id, player) }
            override fun onCancel(arguments: Any?) { sinks.remove(id) }
        })
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (!players.containsKey(id)) return
                emit(id, player)
                handler.postDelayed(this, 250)
            }
        }
        handlers[id] = handler
        runnables[id] = tick
        handler.post(tick)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) = emit(id, player)
            override fun onIsPlayingChanged(isPlaying: Boolean) = emit(id, player)
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = emit(id, player)
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) = emit(id, player)
            override fun onPlayerError(error: PlaybackException) = emit(id, player, error.message)
        })
    }

    private fun emit(id: Int, p: ExoPlayer, error: String? = null) {
        sinks[id]?.success(mapOf("initialized" to (p.playbackState == Player.STATE_READY || p.videoSize.width > 0),
            "isPlaying" to p.isPlaying, "isBuffering" to (p.playbackState == Player.STATE_BUFFERING),
            "isCompleted" to (p.playbackState == Player.STATE_ENDED),
            "duration" to p.duration.coerceAtLeast(0L), "position" to p.currentPosition.coerceAtLeast(0L),
            "bufferedPosition" to p.bufferedPosition.coerceAtLeast(0L),
            "width" to p.videoSize.width, "height" to p.videoSize.height,
            "volume" to p.volume.toDouble(), "error" to error))
    }

    private fun release(id: Int) {
        runnables.remove(id)?.let { handlers[id]?.removeCallbacks(it) }
        handlers.remove(id)
        sinks.remove(id)
        players.remove(id)?.release()
    }
}

private class NativeExoPlayerViewFactory : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        val id = ((args as? Map<*, *>)?.get("playerId") as? Number)?.toInt() ?: error("Missing player id")
        return NativeExoPlayerPlatformView(context, id)
    }
}

private class NativeExoPlayerPlatformView(context: Context, playerId: Int) : PlatformView {
    private val view = PlayerView(context).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        player = NativeExoPlayerPlugin.playerForView(playerId)
    }
    override fun getView() = view
    override fun dispose() { view.player = null }
}
