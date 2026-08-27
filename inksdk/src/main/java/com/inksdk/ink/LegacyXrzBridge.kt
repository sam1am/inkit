package com.inksdk.ink

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android 11-era XRZ bridge. This firmware exposes `com.xrz.Handwritten`
 * instead of the newer `HandwrittenClient` API. The vendor `NoteView` obtains
 * its overlay through hidden methods on the host [Surface], then connects that
 * Surface's client id to `handwrittenservice`.
 */
internal class LegacyXrzBridge {

    private var client: Any? = null
    private var clientClass: Class<*>? = null
    private var listener: Any? = null
    private var listenerClass: Class<*>? = null
    private var surface: Surface? = null
    private var daemonCanvas: Canvas? = null
    private var geometry: Geometry? = null
    private var serviceVersion: String? = null
    private var clientId: Int = -1
    private var contentPrimed: Boolean = false

    private var pendingWidth: Float = InkDefaults.DEFAULT_STROKE_WIDTH_PX
    private var pendingColor: Int = InkDefaults.DEFAULT_STROKE_COLOR

    fun setStrokeStyle(widthPx: Float, color: Int) {
        pendingWidth = widthPx
        pendingColor = color
    }

    fun attach(
        view: SurfaceView,
        limit: Rect,
        callback: StrokeCallback,
        strokeIndex: AtomicInteger,
    ): Boolean {
        var localClient: Any? = null
        var localClientClass: Class<*>? = null
        var localListener: Any? = null
        var localListenerClass: Class<*>? = null
        var localSurface: Surface? = null
        var localCanvas: Canvas? = null
        return try {
            val cls = Class.forName(LEGACY_HANDWRITTEN)
            val inputCls = Class.forName(LEGACY_INPUT_LISTENER)
            Log.i(TAG, "legacy Handwritten class found: ${cls.name}")

            val c = cls.getConstructor().newInstance()
            localClient = c
            localClientClass = cls
            val version = cls.getMethod("getVersion").invoke(c) as? String
            check(!version.isNullOrBlank()) {
                "com.xrz.Handwritten could not obtain handwrittenservice version"
            }

            val hostSurface = view.holder.surface
            check(hostSurface.isValid) { "host Surface is not valid" }
            localSurface = hostSurface
            val requestedMapping = Geometry.from(view, canvasWidth = 0, canvasHeight = 0)
            val requestedWidth = requestedMapping.physicalLayout.width()
            val requestedHeight = requestedMapping.physicalLayout.height()
            val canvas = Surface::class.java.getMethod(
                "startHandwritten",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).invoke(hostSurface, requestedWidth, requestedHeight) as Canvas
            localCanvas = canvas
            check(canvas.width > 0 && canvas.height > 0) {
                "Surface.startHandwritten returned ${canvas.width}x${canvas.height} canvas " +
                    "for requested ${requestedWidth}x$requestedHeight"
            }
            val id = Surface::class.java.getMethod("getClientId").invoke(hostSurface) as Int
            check(id >= 0) { "Surface.getClientId returned $id" }

            val mapping = requestedMapping.copy(
                canvasWidth = canvas.width,
                canvasHeight = canvas.height,
            )
            Log.i(
                TAG,
                "legacy XRZ surface ready: clientId=$id service=$version " +
                    "canvas=${canvas.width}x${canvas.height} rotation=${mapping.rotationDegrees} " +
                    "viewLayout=${mapping.viewLayout} phyLayout=${mapping.physicalLayout} limit=$limit",
            )

            cls.getMethod("setId", Int::class.javaPrimitiveType).invoke(c, id)
            cls.getMethod("connect").invoke(c)
            Log.i(TAG, "legacy handwrittenservice connection invoked: clientId=$id service=$version")

            cls.getMethod("setLayoutRect", Rect::class.java)
                .invoke(c, Rect(mapping.physicalLayout))
            Log.i(TAG, "legacy XRZ physical layout bound: ${mapping.physicalLayout}")

            val inValidate = cls.getMethod(
                "inValidate",
                Rect::class.java,
                Int::class.javaPrimitiveType,
            )
            val inputListener = Proxy.newProxyInstance(
                inputCls.classLoader,
                arrayOf(inputCls),
                InputProxy(
                    callback = callback,
                    view = view,
                    canvas = canvas,
                    geometry = mapping,
                    invalidate = { dirty, mode ->
                        inValidate.invoke(c, mapping.canvasToPhysical(dirty), mode)
                    },
                    getStrokeWidth = { pendingWidth },
                    getStrokeColor = { pendingColor },
                    strokeIndex = strokeIndex,
                ),
            )
            localListener = inputListener
            localListenerClass = inputCls
            cls.getMethod("registerInputListener", inputCls).invoke(c, inputListener)
            Log.i(TAG, "legacy Handwritten input listener registered")

            // Publish state before enabling input: the service may dispatch an
            // event immediately when the input channel becomes active.
            client = c
            clientClass = cls
            listener = inputListener
            listenerClass = inputCls
            surface = hostSurface
            daemonCanvas = canvas
            geometry = mapping
            serviceVersion = version
            clientId = id

            runCatching {
                cls.getMethod("setBlendEnabled", Boolean::class.javaPrimitiveType)
                    .invoke(c, false)
            }
            cls.getMethod("setInputEnabled", Boolean::class.javaPrimitiveType).invoke(c, true)
            // On v1.2.x, overlay=true delegates presentation to
            // SurfaceFlinger and handwrittenservice deliberately logs
            // "Skip commit for overlay layer". Vendor NoteView defaults both
            // blend and overlay to false so handwrittenservice commits the
            // duplicate canvas directly to the EPD.
            cls.getMethod("setOverlayEnabled", Boolean::class.javaPrimitiveType).invoke(c, false)
            Log.i(TAG, "legacy XRZ direct-commit input enabled (overlay layer disabled)")
            true
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.cause ?: t
            Log.w(
                TAG,
                "legacy attach failed: ${cause.javaClass.simpleName}: ${cause.message}",
                cause,
            )
            cleanup(
                c = localClient,
                cls = localClientClass,
                inputListener = localListener,
                inputCls = localListenerClass,
                hostSurface = localSurface,
                canvas = localCanvas,
            )
            reset()
            false
        }
    }

    fun setEnabled(enabled: Boolean) {
        val c = client ?: return
        val cls = clientClass ?: return
        try {
            cls.getMethod("setInputEnabled", Boolean::class.javaPrimitiveType).invoke(c, enabled)
        } catch (t: Throwable) {
            Log.w(TAG, "legacy setEnabled($enabled) failed: ${t.message}")
        }
    }

    fun syncOverlay(bitmap: Bitmap, region: Rect?, force: Boolean) {
        val c = client ?: return
        val cls = clientClass ?: return
        val canvas = daemonCanvas ?: return
        val mapping = geometry ?: return
        // The first call primes the duplicate canvas with the host document.
        // Thereafter, normal pen strokes are already present because this
        // bridge drew them directly. Copying a stale host bitmap on every UP
        // can race the following DOWN and erase part of the new stroke.
        if (!force && contentPrimed) return
        try {
            val paint = Paint().apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
            }
            canvas.drawBitmap(bitmap, mapping.hostToCanvasMatrix(), paint)
            contentPrimed = true
            if (!force) return

            val canvasRect = if (region == null) {
                Rect(0, 0, canvas.width, canvas.height)
            } else {
                mapping.hostToCanvas(region)
            }
            val physicalRect = mapping.canvasToPhysical(canvasRect)
            cls.getMethod("inValidate", Rect::class.java, Int::class.javaPrimitiveType)
                .invoke(c, physicalRect, MODE_GU16)
            Log.i(TAG, "legacy syncOverlay: GU16 refresh $physicalRect")
        } catch (t: Throwable) {
            Log.w(TAG, "legacy syncOverlay failed: ${t.message}", t)
        }
    }

    fun clearRegion(region: Rect) {
        if (region.isEmpty) return
        val canvas = daemonCanvas ?: return
        val mapping = geometry ?: return
        try {
            val canvasRect = mapping.hostToCanvas(region)
            canvas.save()
            canvas.clipRect(canvasRect)
            canvas.drawColor(Color.WHITE)
            canvas.restore()
        } catch (t: Throwable) {
            Log.w(TAG, "legacy clearRegion failed: ${t.message}", t)
        }
    }

    fun mirrorOverlay(@Suppress("UNUSED_PARAMETER") target: Bitmap): Boolean {
        // The duplicated Surface canvas is native-backed and exposes no stable
        // Bitmap on this firmware. The host never requires mirroring for the
        // normal stroke/commit path.
        return false
    }

    fun diagnostics(): String {
        val canvas = daemonCanvas ?: return "legacy XRZ not attached"
        val mapping = geometry
        return buildString {
            appendLine("=== Legacy XRZ ===")
            appendLine("service: $serviceVersion")
            appendLine("clientId: $clientId")
            appendLine("canvas: ${canvas.width} x ${canvas.height}")
            appendLine("rotation: ${mapping?.rotationDegrees}")
            appendLine("viewLayout: ${mapping?.viewLayout}")
            appendLine("physicalLayout: ${mapping?.physicalLayout}")
        }.also { Log.i(TAG, "diagnostics:\n$it") }
    }

    fun paintFixture(x: Int, y: Int) {
        val c = client ?: return
        val cls = clientClass ?: return
        val canvas = daemonCanvas ?: return
        val mapping = geometry ?: return
        try {
            val mapped = mapping.hostToCanvas(PointF(x.toFloat(), y.toFloat()))
            val paint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.FILL
                isAntiAlias = false
            }
            val rect = Rect(
                mapped.x.toInt() - 15,
                mapped.y.toInt() - 15,
                mapped.x.toInt() + 15,
                mapped.y.toInt() + 15,
            )
            canvas.drawRect(rect, paint)
            val refresh = Rect(rect).apply { inset(-2, -2) }
            val physical = mapping.canvasToPhysical(refresh)
            cls.getMethod("inValidate", Rect::class.java, Int::class.javaPrimitiveType)
                .invoke(c, physical, MODE_HANDWRITE)
            Log.i(TAG, "legacy paintFixture: host=($x,$y) canvas=$rect physical=$physical")
        } catch (t: Throwable) {
            Log.w(TAG, "legacy paintFixture failed: ${t.message}", t)
        }
    }

    fun detach() {
        cleanup(client, clientClass, listener, listenerClass, surface, daemonCanvas)
        reset()
        Log.i(TAG, "legacy XRZ bridge detached")
    }

    private fun cleanup(
        c: Any?,
        cls: Class<*>?,
        inputListener: Any?,
        inputCls: Class<*>?,
        hostSurface: Surface?,
        canvas: Canvas?,
    ) {
        if (c != null && cls != null) {
            runCatching {
                cls.getMethod("setInputEnabled", Boolean::class.javaPrimitiveType).invoke(c, false)
            }
            if (inputListener != null && inputCls != null) {
                runCatching {
                    cls.getMethod("unRegisterInputListener", inputCls).invoke(c, inputListener)
                }
            }
            runCatching { cls.getMethod("disconnect").invoke(c) }
        }
        if (hostSurface != null && canvas != null) {
            runCatching {
                Surface::class.java.getMethod("stopHandwritten", Canvas::class.java)
                    .invoke(hostSurface, canvas)
            }.onFailure { Log.w(TAG, "legacy stopHandwritten failed: ${it.message}") }
        }
    }

    private fun reset() {
        client = null
        clientClass = null
        listener = null
        listenerClass = null
        surface = null
        daemonCanvas = null
        geometry = null
        serviceVersion = null
        clientId = -1
        contentPrimed = false
    }

    private class InputProxy(
        private val callback: StrokeCallback,
        view: SurfaceView,
        private val canvas: Canvas,
        private val geometry: Geometry,
        private val invalidate: (Rect, Int) -> Unit,
        private val getStrokeWidth: () -> Float,
        private val getStrokeColor: () -> Int,
        private val strokeIndex: AtomicInteger,
    ) : InvocationHandler {
        private val mainHandler = Handler(view.context.mainLooper)
        private val paint = Paint().apply {
            isAntiAlias = false
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val dirty = Rect()
        private var lastX = 0f
        private var lastY = 0f
        private var lastCommitMs = 0L
        private var droppingStroke = false
        private var strokeActive = false

        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
            if (method.name == "onInputTouch" && args != null && args.size >= 5) {
                val action = args[0] as Int
                val rawX = args[1] as Int
                val rawY = args[2] as Int
                val pressure = (args[3] as Int).toFloat() / 4096f
                val tool = args[4] as Int
                if (tool == TOOL_FINGER) return 0
                val timestamp = SystemClock.uptimeMillis()

                val canvasPoint = geometry.rawToCanvas(rawX, rawY)
                val viewPoint = geometry.rawToView(rawX, rawY)
                var dispatchCallback = false
                try {
                    when (action) {
                        ACTION_DOWN -> {
                            strokeActive = true
                            dispatchCallback = true
                            droppingStroke = !geometry.containsCanvas(canvasPoint)
                            dirty.setEmpty()
                            lastX = canvasPoint.x
                            lastY = canvasPoint.y
                            lastCommitMs = timestamp
                            if (!droppingStroke) {
                                paint.strokeWidth = getStrokeWidth()
                                paint.color = getStrokeColor()
                                canvas.drawPoint(canvasPoint.x, canvasPoint.y, paint)
                                val pad = paint.strokeWidth.toInt() + 2
                                invalidate(
                                    Rect(
                                        canvasPoint.x.toInt() - pad,
                                        canvasPoint.y.toInt() - pad,
                                        canvasPoint.x.toInt() + pad,
                                        canvasPoint.y.toInt() + pad,
                                    ),
                                    MODE_HANDWRITE,
                                )
                                val index = strokeIndex.incrementAndGet()
                                Log.i(
                                    TAG,
                                    "legacy DOWN #$index raw=($rawX,$rawY) " +
                                        "canvas=(${canvasPoint.x},${canvasPoint.y}) " +
                                        "view=(${viewPoint.x},${viewPoint.y})",
                                )
                            }
                        }

                        ACTION_MOVE -> {
                            dispatchCallback = strokeActive
                            if (strokeActive && !droppingStroke) {
                                canvas.drawLine(lastX, lastY, canvasPoint.x, canvasPoint.y, paint)
                                val pad = paint.strokeWidth.toInt() + 2
                                dirty.union(
                                    minOf(lastX, canvasPoint.x).toInt() - pad,
                                    minOf(lastY, canvasPoint.y).toInt() - pad,
                                    maxOf(lastX, canvasPoint.x).toInt() + pad,
                                    maxOf(lastY, canvasPoint.y).toInt() + pad,
                                )
                                if (timestamp - lastCommitMs >= COMMIT_INTERVAL_MS) flush(timestamp)
                                lastX = canvasPoint.x
                                lastY = canvasPoint.y
                            }
                        }

                        ACTION_UP, ACTION_LEAVE -> {
                            dispatchCallback = strokeActive
                            if (strokeActive && !droppingStroke) flush(timestamp)
                            strokeActive = false
                            droppingStroke = false
                        }
                    }
                } catch (t: Throwable) {
                    val cause = (t as? InvocationTargetException)?.cause ?: t
                    Log.w(TAG, "legacy paint threw: ${cause.message}", cause)
                }

                if (dispatchCallback) {
                    val hostCallback = Runnable {
                        when (action) {
                            ACTION_DOWN -> callback.onStrokeBegin(
                                viewPoint.x,
                                viewPoint.y,
                                pressure,
                                timestamp,
                            )
                            ACTION_MOVE -> callback.onStrokeMove(
                                viewPoint.x,
                                viewPoint.y,
                                pressure,
                                timestamp,
                            )
                            ACTION_UP, ACTION_LEAVE -> callback.onStrokeEnd(
                                viewPoint.x,
                                viewPoint.y,
                                pressure,
                                timestamp,
                            )
                        }
                    }
                    // HandwrittenInputEventReceiver is created with the
                    // Looper used by connect(), which is the main looper on
                    // this firmware. Calling directly avoids posting hundreds
                    // of already-main-thread MOVE callbacks behind later UP /
                    // DOWN events. Keep the post fallback for other variants.
                    dispatchToHost(hostCallback)
                }
                return 0
            }
            return when (method.name) {
                "toString" -> "LegacyXrzBridge.InputProxy"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> args?.getOrNull(0) === proxy
                else -> null
            }
        }

        private fun dispatchToHost(callback: Runnable) {
            if (Looper.myLooper() == mainHandler.looper) {
                callback.run()
            } else {
                mainHandler.post(callback)
            }
        }

        private fun flush(timestamp: Long) {
            if (!dirty.isEmpty) {
                invalidate(Rect(dirty), MODE_HANDWRITE)
                dirty.setEmpty()
            }
            lastCommitMs = timestamp
        }
    }

    private data class Geometry(
        val rotationDegrees: Int,
        val viewWidth: Int,
        val viewHeight: Int,
        val viewLayout: Rect,
        val physicalLayout: Rect,
        val canvasWidth: Int,
        val canvasHeight: Int,
    ) {
        fun rawToCanvas(x: Int, y: Int): PointF = PointF(
            (x - physicalLayout.left).toFloat(),
            (y - physicalLayout.top).toFloat(),
        )

        fun rawToView(x: Int, y: Int): PointF {
            val dx = (x - physicalLayout.left).toFloat()
            val dy = (y - physicalLayout.top).toFloat()
            return when (rotationDegrees) {
                90 -> PointF(dy, viewHeight - dx)
                180 -> PointF(viewWidth - dx, viewHeight - dy)
                270 -> PointF(viewWidth - dy, dx)
                else -> PointF(dx, dy)
            }
        }

        fun containsCanvas(point: PointF): Boolean =
            point.x >= 0f && point.y >= 0f &&
                point.x < canvasWidth && point.y < canvasHeight

        fun hostToCanvas(point: PointF): PointF {
            val points = floatArrayOf(point.x, point.y)
            hostToCanvasMatrix().mapPoints(points)
            return PointF(points[0], points[1])
        }

        fun hostToCanvas(rect: Rect): Rect {
            val mapped = RectF(rect)
            hostToCanvasMatrix().mapRect(mapped)
            return Rect().also { mapped.roundOut(it) }.apply {
                intersect(0, 0, canvasWidth, canvasHeight)
            }
        }

        fun canvasToPhysical(rect: Rect): Rect = Rect(rect).apply {
            offset(physicalLayout.left, physicalLayout.top)
        }

        fun hostToCanvasMatrix(): Matrix = Matrix().apply {
            val values = when (rotationDegrees) {
                90 -> floatArrayOf(
                    0f, -1f, viewHeight.toFloat(),
                    1f, 0f, 0f,
                    0f, 0f, 1f,
                )
                180 -> floatArrayOf(
                    -1f, 0f, viewWidth.toFloat(),
                    0f, -1f, viewHeight.toFloat(),
                    0f, 0f, 1f,
                )
                270 -> floatArrayOf(
                    0f, 1f, 0f,
                    -1f, 0f, viewWidth.toFloat(),
                    0f, 0f, 1f,
                )
                else -> floatArrayOf(
                    1f, 0f, 0f,
                    0f, 1f, 0f,
                    0f, 0f, 1f,
                )
            }
            setValues(values)
        }

        companion object {
            fun from(view: SurfaceView, canvasWidth: Int, canvasHeight: Int): Geometry {
                val display = view.display
                val metrics = DisplayMetrics()
                if (display != null) {
                    @Suppress("DEPRECATION")
                    display.getRealMetrics(metrics)
                } else {
                    metrics.setTo(view.resources.displayMetrics)
                }
                val panelRotation = readPanelRotation()
                val viewRotation = ((display?.rotation ?: 0) * 90) % 360
                val rotation = (viewRotation + panelRotation) % 360

                var screenWidth = metrics.widthPixels
                var screenHeight = metrics.heightPixels
                if (rotation == 90 || rotation == 270) {
                    val oldWidth = screenWidth
                    screenWidth = screenHeight
                    screenHeight = oldWidth
                }

                val location = IntArray(2)
                view.getLocationOnScreen(location)
                val layout = Rect(
                    location[0],
                    location[1],
                    location[0] + view.width,
                    location[1] + view.height,
                )
                val physical = when (rotation) {
                    90 -> Rect(
                        screenWidth - layout.bottom,
                        layout.left,
                        screenWidth - layout.top,
                        layout.right,
                    )
                    180 -> Rect(
                        screenWidth - layout.right,
                        screenHeight - layout.bottom,
                        screenWidth - layout.left,
                        screenHeight - layout.top,
                    )
                    270 -> Rect(
                        layout.top,
                        screenHeight - layout.right,
                        layout.bottom,
                        screenHeight - layout.left,
                    )
                    else -> Rect(layout)
                }
                return Geometry(
                    rotationDegrees = rotation,
                    viewWidth = view.width,
                    viewHeight = view.height,
                    viewLayout = layout,
                    physicalLayout = physical,
                    canvasWidth = canvasWidth,
                    canvasHeight = canvasHeight,
                )
            }

            private fun readPanelRotation(): Int = runCatching {
                val systemProperties = Class.forName("android.os.SystemProperties")
                val value = systemProperties.getDeclaredMethod("get", String::class.java)
                    .invoke(null, "ro.surface_flinger.primary_display_orientation") as String
                value.substringAfterLast('_').toIntOrNull()
                    ?: value.toIntOrNull()
                    ?: 0
            }.getOrDefault(0).let { if (it in setOf(0, 90, 180, 270)) it else 0 }
        }
    }

    companion object {
        private const val TAG = "BigmeInkController"
        private const val LEGACY_HANDWRITTEN = "com.xrz.Handwritten"
        private const val LEGACY_INPUT_LISTENER = "com.xrz.Handwritten\$InputListener"
        private const val COMMIT_INTERVAL_MS = 16L

        private const val ACTION_DOWN = 1
        private const val ACTION_MOVE = 2
        private const val ACTION_UP = 3
        private const val ACTION_LEAVE = 4
        private const val TOOL_FINGER = 2
        private const val MODE_HANDWRITE = 1029
        private const val MODE_GU16 = 1156
    }
}
