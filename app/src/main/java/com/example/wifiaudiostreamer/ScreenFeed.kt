package com.example.wifiaudiostreamer

import android.content.Context
import android.graphics.*
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.*
import java.io.ByteArrayOutputStream

class ScreenFeed(context: Context, projection: MediaProjection, saver: Boolean) {
    private val metrics = context.resources.displayMetrics
    private val scale = minOf(1f, 960f / maxOf(metrics.widthPixels,metrics.heightPixels))
    private val width = (metrics.widthPixels * scale).toInt()
    private val height = (metrics.heightPixels * scale).toInt()
    private val thread = HandlerThread("screen-feed").apply { start() }
    private val reader = ImageReader.newInstance(width,height,PixelFormat.RGBA_8888,2)
    private val display = projection.createVirtualDisplay("WiFi Audio",width,height,metrics.densityDpi,
        android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,reader.surface,null,null)
    @Volatile var jpeg: ByteArray? = null
        private set

    init {
        var last = 0L
        reader.setOnImageAvailableListener({ source ->
            source.acquireLatestImage()?.use { image ->
                val now = SystemClock.elapsedRealtime()
                if (now - last >= (if (saver) 500 else 125)) {
                    last = now
                    val plane = image.planes[0]
                    val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride,height,Bitmap.Config.ARGB_8888)
                    padded.copyPixelsFromBuffer(plane.buffer)
                    val bitmap = Bitmap.createBitmap(padded,0,0,width,height)
                    jpeg = ByteArrayOutputStream().apply { bitmap.compress(Bitmap.CompressFormat.JPEG,60,this) }.toByteArray()
                    bitmap.recycle()
                    if (bitmap !== padded) padded.recycle()
                }
            }
        },Handler(thread.looper))
    }

    fun close() {
        display.release()
        reader.setOnImageAvailableListener(null,null)
        Handler(thread.looper).post { reader.close(); thread.quitSafely() }
    }
}
