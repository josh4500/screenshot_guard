package com.ajibolaak.screenshot_shield

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import java.nio.ByteBuffer

/**
 * Registers the platform view behind `ScreenshotShieldSensitiveView` on Android.
 *
 * The region is drawn twice: Flutter paints the live subtree and then an opaque cover
 * over it, and this view shows the copy the user sees. The copy is rendered onto a
 * secure [SurfaceView], which the system leaves out of screenshots, screen recordings
 * and the app-switcher snapshot - so a capture sees only the cover, while the user
 * keeps seeing (and interacting with) the live subtree underneath.
 */
internal class ScreenshotShieldSensitiveViewFactory(
    private val messenger: BinaryMessenger,
) : PlatformViewFactory(StandardMessageCodec.INSTANCE) {

    override fun create(context: Context, viewId: Int, args: Any?): PlatformView =
        ScreenshotShieldSensitivePlatformView(context, viewId, messenger, args)

    companion object {
        /** The view type shared with the Dart side and the iOS factory. */
        const val VIEW_TYPE = "screenshot_shield/sensitive_view"
    }
}

private class ScreenshotShieldSensitivePlatformView(
    context: Context,
    viewId: Int,
    messenger: BinaryMessenger,
    args: Any?,
) : PlatformView, MethodChannel.MethodCallHandler {

    private val snapshotView = SecureSnapshotView(context)
    private val channel = MethodChannel(messenger, "${ScreenshotShieldSensitiveViewFactory.VIEW_TYPE}/$viewId")
    private var enabled = (args as? Map<*, *>)?.get("enabled") as? Boolean ?: true

    init {
        channel.setMethodCallHandler(this)
    }

    override fun getView(): View = snapshotView

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "setEnabled" -> {
                enabled = call.arguments as? Boolean ?: true
                snapshotView.setProtectionEnabled(enabled)
                result.success(null)
            }
            "setSnapshot" -> {
                val arguments = call.arguments as? Map<*, *>
                val bytes = arguments?.get("bytes") as? ByteArray
                val width = (arguments?.get("width") as? Number)?.toInt()
                val height = (arguments?.get("height") as? Number)?.toInt()
                // ARGB is unsigned 32-bit: large colours arrive as a Long.
                val backdrop = (arguments?.get("backdropColor") as? Number)?.toLong()?.toInt()
                    ?: Color.TRANSPARENT
                if (bytes == null || width == null || height == null || width <= 0 || height <= 0 ||
                    bytes.size < width * height * 4
                ) {
                    result.error(
                        "invalid_snapshot",
                        "setSnapshot needs raw RGBA bytes and a positive width and height",
                        null,
                    )
                } else {
                    snapshotView.submitSnapshot(bytes, width, height, backdrop, result)
                }
            }
            else -> result.notImplemented()
        }
    }

    override fun dispose() {
        channel.setMethodCallHandler(null)
        snapshotView.dispose()
    }
}

/**
 * Shows the last raw-RGBA copy Flutter sent, scaled to this view.
 *
 * The surface is secure, so the system omits it from captures, and translucent, so
 * that until the first copy arrives the live Flutter subtree shows through instead of
 * the surface. Must be constructed (and [setSecure] called) before it is attached to
 * a window, as [SurfaceView.setSecure] requires.
 */
private class SecureSnapshotView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    private var snapshot: Bitmap? = null
    private var backdropColor: Int = Color.TRANSPARENT
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var enabled = true
    private var surfaceReady = false
    // Snapshots that arrived before the surface was ready. Each is answered only once
    // its copy is actually on the surface, so Dart never covers the live subtree before
    // the user can see the copy that replaces it.
    private val pendingResults = mutableListOf<MethodChannel.Result>()

    init {
        setSecure(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        holder.addCallback(this)
    }

    fun submitSnapshot(
        bytes: ByteArray,
        width: Int,
        height: Int,
        backdrop: Int,
        result: MethodChannel.Result,
    ) {
        var bitmap = snapshot
        if (bitmap == null || bitmap.isRecycled || bitmap.width != width || bitmap.height != height) {
            bitmap?.recycle()
            // Raw RGBA matches ARGB_8888's in-memory byte order on Android's little-endian ABIs.
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            snapshot = bitmap
        }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        backdropColor = backdrop
        when (render()) {
            RenderOutcome.DRAWN -> {
                result.success(null)
                // Any earlier snapshot was superseded; the surface now shows this one.
                answerPending()
            }
            // The surface does not exist yet (first frame, or a resize in progress):
            // the callback draws this snapshot and answers then.
            RenderOutcome.NOT_READY -> pendingResults.add(result)
            RenderOutcome.FAILED -> result.error("snapshot_failed", "the copy could not be drawn", null)
        }
    }

    fun setProtectionEnabled(enabled: Boolean) {
        this.enabled = enabled
        render()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        if (render() == RenderOutcome.DRAWN) answerPending()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        // A resize clears the surface: redraw the last copy at the new size.
        if (render() == RenderOutcome.DRAWN) answerPending()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
    }

    private enum class RenderOutcome { DRAWN, NOT_READY, FAILED }

    private fun answerPending() {
        val results = pendingResults.toList()
        pendingResults.clear()
        for (result in results) result.success(null)
    }

    /** Draws (or clears) the surface. Call on the main thread. */
    private fun render(): RenderOutcome {
        if (!surfaceReady) return RenderOutcome.NOT_READY
        val surface = holder.surface
        if (!surface.isValid) return RenderOutcome.NOT_READY
        val canvas: Canvas = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                surface.lockHardwareCanvas()
            } else {
                surface.lockCanvas(null)
            }
        } catch (error: Exception) {
            debugLog("sensitive view could not lock its surface: $error")
            return RenderOutcome.FAILED
        } ?: return RenderOutcome.FAILED
        try {
            // Start from a fully transparent frame: until the first copy arrives (and
            // whenever protection is off) the live Flutter subtree shows through.
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val bitmap = snapshot
            if (enabled && bitmap != null && !bitmap.isRecycled) {
                if (Color.alpha(backdropColor) != 0) {
                    canvas.drawColor(backdropColor)
                }
                canvas.drawBitmap(bitmap, null, Rect(0, 0, canvas.width, canvas.height), paint)
            }
        } catch (error: Exception) {
            // The surface can go away between the checks and the draw; Dart retries.
            debugLog("sensitive view could not draw its copy: $error")
            try {
                surface.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {}
            return RenderOutcome.FAILED
        }
        return try {
            surface.unlockCanvasAndPost(canvas)
            RenderOutcome.DRAWN
        } catch (error: Exception) {
            debugLog("sensitive view could not post its copy: $error")
            RenderOutcome.FAILED
        }
    }

    /** Releases the copy held for the view. */
    fun dispose() {
        holder.removeCallback(this)
        val results = pendingResults.toList()
        pendingResults.clear()
        for (result in results) result.error("disposed", "the sensitive view was disposed", null)
        snapshot?.recycle()
        snapshot = null
    }
}
