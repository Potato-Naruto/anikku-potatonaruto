package eu.kanade.tachiyomi.data.desktopsync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.util.LocalHttpServerHolder
import eu.kanade.tachiyomi.util.LocalHttpServerService
import exh.log.xLogE
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.ank.AMR
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Mirrors the phone's screen to the Anikku desktop app, as a fallback for when casting an episode
 * does not work.
 *
 * The capture runs through [MediaProjection], so on Android 14 and newer the system dialog lets the
 * user share a single app instead of the whole screen. Frames are turned into JPEGs and served by
 * the small local HTTP server, which the desktop polls at `/mirror/frame`.
 *
 * MediaProjection carries a picture but no sound, so the playback the phone is sharing is recorded
 * alongside it (Android 10+) and streamed from `/mirror/audio` as raw PCM.
 */
class ScreenMirrorService : Service() {
    companion object {
        const val CHANNEL_ID = "ScreenMirrorChannel"
        const val NOTIFICATION_ID = 3
        const val ACTION_START = "eu.kanade.tachiyomi.ACTION_START_SCREEN_MIRROR"
        const val ACTION_STOP = "eu.kanade.tachiyomi.ACTION_STOP_SCREEN_MIRROR"

        private const val EXTRA_RESULT_CODE = "mirrorResultCode"
        private const val EXTRA_RESULT_DATA = "mirrorResultData"

        /** Fallbacks for a mirror whose quality was never picked; the preferences decide these. */
        private const val DEFAULT_MAX_WIDTH = 960
        private const val DEFAULT_JPEG_QUALITY = 55
        private const val DEFAULT_FRAME_RATE = 9

        /** Bounds for a stored quality, so an old or odd value cannot break the capture. */
        private const val MIN_WIDTH = 360
        private const val MAX_WIDTH_LIMIT = 2400

        /** 100 ms of stereo 16-bit audio per read: small enough to keep the sound in step. */
        private const val AUDIO_CHUNK_BYTES = 17_640

        /** Safety cap on the screen wake lock, so a forgotten mirror does not drain the phone. */
        private const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

        /**
         * The system picker that grants capture permission. On Android 14 and newer the user can
         * choose a single app there, which is the preferred way to mirror Anikku itself.
         */
        fun captureIntent(context: Context): Intent {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
            } else {
                manager.createScreenCaptureIntent()
            }
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, ScreenMirrorService::class.java).apply { action = ACTION_STOP },
                )
            }
        }
    }

    private val syncPreferences: SyncPreferences by injectLazy()
    private val serverHolder: LocalHttpServerHolder by injectLazy()

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var width = 0
    private var height = 0
    private var lastFrameAt = 0L
    private var maxWidth = DEFAULT_MAX_WIDTH
    private var jpegQuality = DEFAULT_JPEG_QUALITY
    private var frameIntervalMs = 1000L / DEFAULT_FRAME_RATE
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // The user stopped sharing from the system UI, or the shared app was closed.
            stopSelf()
        }

        override fun onCapturedContentResize(newWidth: Int, newHeight: Int) {
            // Single-app capture reports the app window's size; keep the frames readable.
            if (newWidth > 0 && newHeight > 0) {
                resize(newWidth, newHeight)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val worker = HandlerThread("anikku-screen-mirror").also { it.start() }
        thread = worker
        handler = Handler(worker.looper)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                // Required before getMediaProjection() on Android 14+, and it keeps the capture
                // alive while the user switches apps.
                startInForeground()
                startCapture(resultCode, data)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        endCapture()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startInForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentText(stringResource(AMR.strings.screen_cast_notification))
            .setSmallIcon(R.drawable.cast_ic_notification_0)
            .setOngoing(true)
            .addAction(
                R.drawable.quantum_ic_stop_white_24,
                stringResource(AMR.strings.screen_cast_stop),
                PendingIntent.getService(
                    this,
                    0,
                    Intent(this, ScreenMirrorService::class.java).apply { action = ACTION_STOP },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            },
        )
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val created = runCatching { manager.getMediaProjection(resultCode, data) }.getOrNull()
        if (created == null) {
            xLogE("Screen mirror: the system did not grant screen capture")
            stopSelf()
            return
        }
        projection = created
        created.registerCallback(projectionCallback, handler)

        // Read once per capture: changing the quality mid-cast would resize the display under the
        // shared app, so the preferences apply the next time the cast is started.
        maxWidth = syncPreferences.mirrorMaxWidth().get().coerceIn(MIN_WIDTH, MAX_WIDTH_LIMIT)
        jpegQuality = syncPreferences.mirrorJpegQuality().get().coerceIn(10, 95)
        frameIntervalMs = 1000L / syncPreferences.mirrorFrameRate().get().coerceIn(1, 30)

        val metrics = resources.displayMetrics
        val scale = captureScale(metrics.widthPixels)
        val targetWidth = ((metrics.widthPixels * scale).roundToInt() / 2 * 2).coerceAtLeast(2)
        val targetHeight = ((metrics.heightPixels * scale).roundToInt() / 2 * 2).coerceAtLeast(2)

        startCaptureOnDisplay(created, targetWidth, targetHeight, metrics.densityDpi)
        startAudio(created)
        keepScreenOn()

        // The desktop fetches frames from this server, so make sure it is up.
        runCatching { startService(Intent(this, LocalHttpServerService::class.java)) }
        ScreenMirror.start()
        announce(active = true)
    }

    private fun startCaptureOnDisplay(mediaProjection: MediaProjection, w: Int, h: Int, density: Int) {
        releaseDisplay()
        width = w
        height = h
        val imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader.setOnImageAvailableListener({ source -> onFrameAvailable(source) }, handler)
        reader = imageReader
        display = mediaProjection.createVirtualDisplay(
            "AnikkuScreenMirror",
            w,
            h,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface,
            null,
            handler,
        )
        logcat(LogPriority.DEBUG) { "Screen mirror: capturing ${w}x$h" }
    }

    /**
     * Records the sound of the app being mirrored, so the desktop plays it with the picture.
     *
     * Playback capture needs the microphone permission (the system treats it as a recording) and
     * Android 10, where it was introduced; without either the mirror simply stays silent.
     */
    private fun startAudio(mediaProjection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            logcat(LogPriority.DEBUG) { "Screen mirror: no playback capture before Android 10" }
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            logcat(LogPriority.DEBUG) { "Screen mirror: no microphone permission, mirroring silently" }
            return
        }

        // Stereo is what a mirror normally carries; a device that refuses it still gets sound in
        // mono instead of none at all.
        val record = createAudioRecord(mediaProjection, AudioFormat.CHANNEL_IN_STEREO)
            ?: createAudioRecord(mediaProjection, AudioFormat.CHANNEL_IN_MONO)

        if (record == null) {
            xLogE("Screen mirror: the phone would not start playback capture")
            return
        }

        audioRecord = record
        MirrorAudio.start(record.sampleRate, record.channelCount)
        val started = runCatching { record.startRecording() }.isSuccess
        if (!started) {
            xLogE("Screen mirror: playback capture did not start")
            stopAudio()
            return
        }

        audioThread = Thread({ pumpAudio(record) }, "anikku-mirror-audio").also { it.start() }
        logcat(LogPriority.DEBUG) {
            "Screen mirror: recording ${record.sampleRate}Hz ${record.channelCount}ch audio"
        }
    }

    /**
     * Opens a playback capture at [channelMask], or null when the device has no room for it.
     *
     * The configuration is built per attempt because a projection only gives one of them away: a
     * second record reusing the first one is refused, which would end the mono fallback silently.
     */
    private fun createAudioRecord(
        mediaProjection: MediaProjection,
        channelMask: Int,
    ): AudioRecord? {
        val minimum = AudioRecord.getMinBufferSize(
            MirrorAudio.DEFAULT_SAMPLE_RATE,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimum <= 0) return null
        val configuration = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(MirrorAudio.DEFAULT_SAMPLE_RATE)
            .setChannelMask(channelMask)
            .build()
        val created = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minimum, AUDIO_CHUNK_BYTES * 2))
                .setAudioPlaybackCaptureConfig(configuration)
                .build()
        }.getOrNull()
        if (created != null && created.state == AudioRecord.STATE_INITIALIZED) return created
        runCatching { created?.release() }
        return null
    }

    /**
     * Keeps the display awake for as long as anything is mirrored.
     *
     * A phone left alone turns its screen off, which also blacks the capture out on the desktop,
     * so the screen stays on until the cast ends or the preference turns this off.
     */
    @Suppress("DEPRECATION")
    private fun keepScreenOn() {
        if (!syncPreferences.mirrorKeepAwake().get()) return
        releaseWakeLock()
        val lock = runCatching {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "anikku:screen-mirror",
            )
        }.getOrNull() ?: return
        lock.setReferenceCounted(false)
        runCatching { lock.acquire(WAKE_LOCK_TIMEOUT_MS) }
        wakeLock = lock
        logcat(LogPriority.DEBUG) { "Screen mirror: keeping the screen awake" }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    /** Copies the recorded sound into [MirrorAudio] until the capture stops. */
    private fun pumpAudio(record: AudioRecord) {
        val buffer = ByteArray(AUDIO_CHUNK_BYTES)
        while (MirrorAudio.active) {
            val read = runCatching { record.read(buffer, 0, buffer.size) }.getOrDefault(-1)
            if (read < 0) break
            if (read == 0) continue
            MirrorAudio.push(buffer, read)
        }
    }

    private fun stopAudio() {
        MirrorAudio.stop()
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        audioThread?.let { worker ->
            runCatching { worker.join(500) }
        }
        audioThread = null
    }

    /** Scale from a source width down to the width the user picked, never magnifying it. */
    private fun captureScale(sourceWidth: Int): Float =
        (maxWidth.toFloat() / sourceWidth.coerceAtLeast(1)).coerceAtMost(1f)

    /** Single-app capture can change size when the shared app is resized or rotated. */
    private fun resize(newWidth: Int, newHeight: Int) {
        val mediaProjection = projection ?: return
        val scale = captureScale(newWidth)
        val w = ((newWidth * scale).roundToInt() / 2 * 2).coerceAtLeast(2)
        val h = ((newHeight * scale).roundToInt() / 2 * 2).coerceAtLeast(2)
        if (w == width && h == height) return
        startCaptureOnDisplay(mediaProjection, w, h, resources.displayMetrics.densityDpi)
    }

    private fun onFrameAvailable(source: ImageReader) {
        val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now = System.currentTimeMillis()
            if (now - lastFrameAt < frameIntervalMs) return
            lastFrameAt = now

            val plane = image.planes.firstOrNull() ?: return
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val bitmapWidth = width + rowPadding / pixelStride

            val bitmap = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(plane.buffer)
            val cropped = if (bitmapWidth == width) bitmap else Bitmap.createBitmap(bitmap, 0, 0, width, height)

            val output = ByteArrayOutputStream(48 * 1024)
            cropped.compress(Bitmap.CompressFormat.JPEG, jpegQuality, output)
            ScreenMirror.update(output.toByteArray(), width, height)

            if (cropped !== bitmap) cropped.recycle()
            bitmap.recycle()
        } catch (e: Exception) {
            xLogE("Screen mirror: frame failed: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun endCapture() {
        releaseWakeLock()
        stopAudio()
        ScreenMirror.reset()
        // Announced even when no capture ever ran: a refused permission otherwise left the
        // desktop waiting for a mirror that is not there.
        announce(active = false)
        runCatching { projection?.unregisterCallback(projectionCallback) }
        releaseDisplay()
        runCatching { projection?.stop() }
        projection = null
        thread?.quitSafely()
        thread = null
        handler = null
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    private fun releaseDisplay() {
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
    }

    /** Tells the desktop app where to fetch frames from, so it can open the mirror by itself. */
    private fun announce(active: Boolean) {
        val host = DesktopCastSource.localAddress() ?: return
        val port = runCatching { serverHolder.port().get() }.getOrDefault("8181")
        val url = if (active) "http://$host:$port/mirror/frame" else ""
        runCatching {
            DesktopSync(syncPreferences).announceMirror(active = active, url = url)
        }.onFailure {
            xLogE("Screen mirror: could not tell the desktop: ${it.message}")
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            stringResource(AMR.strings.screen_cast_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }
}
