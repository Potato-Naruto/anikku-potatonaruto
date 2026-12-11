package eu.kanade.tachiyomi.data.desktopsync

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The newest screen capture, ready for the desktop app to fetch from the local HTTP server.
 *
 * The capture service writes here and the server reads it, so nothing is encoded twice. Frames are
 * JPEG so the desktop can draw them without decoding video.
 */
object ScreenMirror {
    @Volatile
    var frame: ByteArray? = null
        private set

    /** True while a capture session is running, so the server can answer before the first frame. */
    @Volatile
    var active: Boolean = false

    /**
     * True from the moment the system picker opens until the capture stops.
     *
     * A window marked secure can never be captured, and some system pickers leave such an app out
     * of the single-app list, so Anikku must not mark its own windows secure while mirroring.
     */
    val mirroring = MutableStateFlow(false)

    @Volatile
    var width: Int = 0
        private set

    @Volatile
    var height: Int = 0
        private set

    /** Changes every time a new frame arrives, so a viewer can tell stale frames apart. */
    @Volatile
    var frameSeq: Long = 0L
        private set

    fun update(bytes: ByteArray, frameWidth: Int, frameHeight: Int) {
        frame = bytes
        width = frameWidth
        height = frameHeight
        frameSeq++
    }

    fun start() {
        active = true
        mirroring.value = true
    }

    fun reset() {
        active = false
        mirroring.value = false
        frame = null
        width = 0
        height = 0
    }
}
