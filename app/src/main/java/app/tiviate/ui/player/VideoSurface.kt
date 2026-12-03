package app.tiviate.ui.player

import android.app.Activity
import android.graphics.Color
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.view.PixelCopy
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpSize
import app.tiviate.data.DisplayMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.tiviate.player.PlaybackEngine

/**
 * The video. A SurfaceView (PlayerView's default) is composited by the display hardware, which is
 * the smoothest path on TV chips. The last frame stays visible while switching channels.
 * Display mode and zoom size the view itself (see [videoFrame]); the video is stretched into it.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoSurface(engine: PlaybackEngine, mode: DisplayMode, zoomPercent: Int, videoWidth: Int, videoHeight: Int, modifier: Modifier = Modifier, blackOnSwitch: Boolean = false, textureView: Boolean = false, onFreeze: (Boolean) -> Unit = {}) {
    BoxWithConstraints(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val frame = videoFrame(mode, zoomPercent, constraints.maxWidth, constraints.maxHeight, videoWidth, videoHeight)
        val size = with(LocalDensity.current) { DpSize(frame.width.toDp(), frame.height.toDp()) }
        PlayerSurface(engine, Modifier.requiredSize(size), blackOnSwitch, textureView, onFreeze)
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerSurface(engine: PlaybackEngine, modifier: Modifier, blackOnSwitch: Boolean, textureView: Boolean = false, onFreeze: (Boolean) -> Unit = {}) {
    val playback by engine.state.collectAsStateWithLifecycle()
    val playerView = remember { mutableStateOf<PlayerView?>(null) }
    var frozen by remember { mutableStateOf<ImageBitmap?>(null) }
    var shownKey by remember { mutableStateOf<String?>(null) }

    // A channel switch clears the surface (decoder rebuild), which flashes black on a SurfaceView.
    // PixelCopy freezes the last picture into an overlay while the next channel loads — the
    // continuity a TextureView has on its own, brought over to the smooth hardware path. The engine
    // delays the new stream by a beat (SWITCH_GRACE_MS) so this copy still sees the old picture:
    // copying after the decoder flush would capture the uninitialized (green) buffer instead.
    LaunchedEffect(playback.channelKey) {
        val before = shownKey
        shownKey = playback.channelKey
        if (before == null || playback.channelKey == null || before == playback.channelKey) return@LaunchedEffect
        if (blackOnSwitch || textureView) return@LaunchedEffect
        if (android.os.Build.VERSION.SDK_INT < 26) return@LaunchedEffect // PixelCopy
        val sv = playerView.value?.videoSurfaceView as? android.view.SurfaceView ?: return@LaunchedEffect
        if (sv.width <= 0 || sv.height <= 0) return@LaunchedEffect
        val bmp = android.graphics.Bitmap.createBitmap(sv.width, sv.height, android.graphics.Bitmap.Config.ARGB_8888)
        PixelCopy.request(sv, bmp, PixelCopy.OnPixelCopyFinishedListener { r ->
            if (r == PixelCopy.SUCCESS) {
                frozen = bmp.asImageBitmap()
                onFreeze(true)
            } else android.util.Log.d("TiviateZap", "freeze copy failed r=$r")
        }, android.os.Handler(Looper.getMainLooper()))
    }
    // The new channel renders (or fails): the freeze has served its purpose.
    LaunchedEffect(playback.isBuffering, playback.issue) {
        if (frozen == null) return@LaunchedEffect
        if (playback.issue != null) {
            frozen = null
            onFreeze(false)
        } else if (!playback.isBuffering) {
            kotlinx.coroutines.delay(350)
            frozen = null
            onFreeze(false)
        }
    }

    Box(modifier) {
    // The view type is part of the factory: toggling the setting rebuilds the one surface (a rare, deliberate change).
    androidx.compose.runtime.key(textureView) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            (if (textureView) android.view.LayoutInflater.from(context)
                .inflate(app.tiviate.R.layout.player_view_texture, null) as PlayerView
            else PlayerView(context)).apply {
                useController = false
                setKeepContentOnPlayerReset(true)
                setShutterBackgroundColor(Color.BLACK)
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                isFocusable = false
                engine.bindView(this)
                playerView.value = this
            }
        },
        update = {
            it.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            // The surface buffer follows the view's size, never the stream's: setFixedSize rebuilds the
            // buffer, and an uninitialized buffer shows a green frame on channel switches (e.g. Mi TV).
            // The display hardware scales the stream into the buffer, so 1080p/4K both stay smooth.
            // Keep the last picture while the next channel loads, unless "black screen while switching" is on.
            it.setKeepContentOnPlayerReset(!blackOnSwitch)
            // Subtitles follow the TV's caption style (Settings → Accessibility → Captions).
            it.subtitleView?.setUserDefaultStyle()
            it.subtitleView?.setUserDefaultTextSize()
        },
        // Detach from the shared player when this view goes away (guide ⇄ fullscreen hand-over).
        onRelease = { it.player = null },
    )
    }
    frozen?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
    }
}

/**
 * Keeps the TV from dimming or starting its screen saver while [on]: while something plays, on whichever screen
 * shows it (one switch, so moving between screens can't turn it off). Android TV asks apps not to do this while paused.
 */
@Composable
fun KeepScreenOn(on: Boolean) {
    val activity = LocalContext.current as? Activity
    DisposableEffect(activity, on) {
        if (on) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}
