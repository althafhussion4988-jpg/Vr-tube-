package com.example.vrtube

import android.app.Activity
import android.app.Presentation
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.opengl.*
import android.os.Bundle
import android.os.SystemClock
import android.view.*
import android.webkit.*
import android.widget.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.*

private const val W = 1280
private const val H = 720
private const val SW = 3.2f   // screen width in metres
private const val SH = 1.8f

class MainActivity : Activity(), SensorEventListener, GLSurfaceView.Renderer {
    private lateinit var gl: GLSurfaceView
    private var panel: Presentation? = null
    private var vd: VirtualDisplay? = null
    private var web: WebView? = null
    private lateinit var video: SurfaceTexture
    @Volatile private var radius = 3.2f
    @Volatile private var dist = 2.6f
    @Volatile private var recenter = true
    private var yaw = 0f
    @Volatile private var tracking = false
    private val head = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var gaze: Pair<Float, Float>? = null
    private var videoTex = 0; private var bgTex = 0
    private var videoProg = 0; private var bgProg = 0
    private var aspect = 1f; private var vw = 0; private var vh = 0
    private var startY = 0f; private var lastY = 0f; private var dragging = false
    private var downAt = 0L
    private var scrollFrom = 0f to 0f

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gl = GLSurfaceView(this)
        gl.setEGLContextClientVersion(2)
        gl.preserveEGLContextOnPause = true
        gl.setRenderer(this)
        setContentView(gl)
    }

    override fun onResume() {
        super.onResume(); gl.onResume(); web?.onResume()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val sm = getSystemService(SENSOR_SERVICE) as SensorManager
        sm.registerListener(this, sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR),
            SensorManager.SENSOR_DELAY_GAME)
    }

    override fun onPause() {
        (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        web?.onPause(); gl.onPause(); super.onPause()
    }

    override fun onDestroy() {
        panel?.dismiss(); web?.destroy(); vd?.release(); super.onDestroy()
    }

    override fun onSensorChanged(e: SensorEvent) {
        val raw = FloatArray(16); val map = FloatArray(16)
        SensorManager.getRotationMatrixFromVector(raw, e.values)
        SensorManager.remapCoordinateSystem(raw, SensorManager.AXIS_Y,
            SensorManager.AXIS_MINUS_X, map)
        Matrix.rotateM(map, 0, 90f, 1f, 0f, 0f)
        synchronized(head) { map.copyInto(head) }
        tracking = true
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun showPanel(surface: Surface) {
        panel?.dismiss(); web?.destroy(); vd?.release()
        val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val d = dm.createVirtualDisplay("yt", W, H, 240, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
        vd = d
        val p = Presentation(this, d.display)
        val w = WebView(p.context)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.webViewClient = WebViewClient()
        val root = LinearLayout(p.context).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(p.context)
        fun button(label: String, act: () -> Unit) = bar.addView(
            Button(p.context).apply { text = label; setOnClickListener { act() } },
            LinearLayout.LayoutParams(0, -2, 1f))
        button("Back") { if (w.canGoBack()) w.goBack() }
        button("More curve") { radius = max(2f, radius - 0.4f) }
        button("Less curve") { radius = min(12f, radius + 0.8f) }
        button("Near") { dist = max(1.8f, dist - 0.3f) }
        button("Far") { dist = min(5f, dist + 0.3f) }
        button("Recenter") { recenter = true }
        val full = FrameLayout(p.context)
        w.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(v: View, cb: WebChromeClient.CustomViewCallback) {
                full.addView(v); w.visibility = View.GONE
            }
            override fun onHideCustomView() {
                full.removeAllViews(); w.visibility = View.VISIBLE
            }
        }
        full.addView(w)
        root.addView(bar)
        root.addView(full, LinearLayout.LayoutParams(-1, 0, 1f))
        p.setContentView(root)
        p.show()
        w.loadUrl("https://m.youtube.com")
        panel = p; web = w
    }

    private fun send(action: Int, x: Float, y: Float) {
        val e = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
        panel?.window?.decorView?.dispatchTouchEvent(e)
        e.recycle()
    }

    // Tap = click where you look. Vertical swipe = scroll.
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startY = e.y; lastY = e.y; dragging = false }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(e.y - startY) > 30) {
                    dragging = true
                    scrollFrom = W / 2f to H / 2f
                    downAt = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, scrollFrom.first, scrollFrom.second)
                }
                if (dragging) send(MotionEvent.ACTION_MOVE, W / 2f, H / 2f + e.y - startY)
                lastY = e.y
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                send(MotionEvent.ACTION_UP, W / 2f, H / 2f + lastY - startY)
            } else gaze?.let { (x, y) ->
                downAt = SystemClock.uptimeMillis()
                send(MotionEvent.ACTION_DOWN, x, y); send(MotionEvent.ACTION_UP, x, y)
            }
        }
        return true
    }

    private fun program(oes: Boolean): Int {
        val v = "uniform mat4 m;uniform mat4 st;attribute vec3 p;attribute vec2 t;varying vec2 uv;" +
            "void main(){gl_Position=m*vec4(p,1.);uv=(st*vec4(t,0.,1.)).xy;}"
        val f = (if (oes) "#extension GL_OES_EGL_image_external : require\n" else "") +
            "precision mediump float;varying vec2 uv;uniform " +
            (if (oes) "samplerExternalOES" else "sampler2D") +
            " s;void main(){gl_FragColor=texture2D(s,uv);}"
        val id = GLES20.glCreateProgram()
        for ((type, src) in listOf(GLES20.GL_VERTEX_SHADER to v, GLES20.GL_FRAGMENT_SHADER to f)) {
            val sh = GLES20.glCreateShader(type)
            GLES20.glShaderSource(sh, src); GLES20.glCompileShader(sh)
            GLES20.glAttachShader(id, sh)
        }
        GLES20.glLinkProgram(id)
        return id
    }

    private fun texture(target: Int, wrap: Int): Int {
        val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(target, ids[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, wrap)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) {
        videoProg = program(true); bgProg = program(false)
        videoTex = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_CLAMP_TO_EDGE)
        video = SurfaceTexture(videoTex)
        video.setDefaultBufferSize(W, H)
        bgTex = texture(GLES20.GL_TEXTURE_2D, GLES20.GL_MIRRORED_REPEAT)
        val src = BitmapFactory.decodeResource(resources, R.drawable.scenery)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0,
            Bitmap.createScaledBitmap(src, 2048, 1024, true), 0)
        val surface = Surface(video)
        runOnUiThread { showPanel(surface) }
    }

    override fun onSurfaceChanged(g: GL10?, w: Int, h: Int) {
        vw = w; vh = h; aspect = (w / 2f) / h
    }

    // Curved strip: horizontal arc of 'arc' radians, radius r, centre of strip at distance d
    private fun mesh(r: Float, d: Float, arc: Float, y0: Float, y1: Float, reps: Float): FloatBuffer {
        val n = 96
        val b = ByteBuffer.allocateDirect((n + 1) * 40).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0..n) {
            val u = i / n.toFloat()
            val a = (u - 0.5f) * arc
            val x = r * sin(a); val z = -d + r * (1 - cos(a))
            b.put(floatArrayOf(x, y1, z, u * reps, 0f, x, y0, z, u * reps, 1f))
        }
        return b
    }

    private fun draw(prog: Int, mvp: FloatArray, st: FloatArray, b: FloatBuffer) {
        GLES20.glUseProgram(prog)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "m"), 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "st"), 1, false, st, 0)
        for ((name, size, offset) in listOf(Triple("p", 3, 0), Triple("t", 2, 3))) {
            val loc = GLES20.glGetAttribLocation(prog, name)
            b.position(offset)
            GLES20.glEnableVertexAttribArray(loc)
            GLES20.glVertexAttribPointer(loc, size, GLES20.GL_FLOAT, false, 20, b)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, b.capacity() / 5)
    }

    override fun onDrawFrame(g: GL10?) {
        video.updateTexImage()
        val view = synchronized(head) { head.clone() }
        if (recenter && tracking) {
            yaw = Math.toDegrees(atan2(-view[2], view[10]).toDouble()).toFloat()
            recenter = false
        }
        Matrix.rotateM(view, 0, -yaw, 0f, 1f, 0f)
        val r = radius; val d = dist; val arc = SW / r
        updateGaze(view, r, d, arc)

        val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        val st = FloatArray(16); video.getTransformMatrix(st)
        Matrix.translateM(st, 0, 0f, 1f, 0f); Matrix.scaleM(st, 0, 1f, -1f, 1f)
        val proj = FloatArray(16); Matrix.perspectiveM(proj, 0, 80f, aspect, 0.1f, 100f)
        val bg = mesh(20f, 20f, (2 * PI).toFloat(), -10f, 11f, 4f)
        val screen = mesh(r, d, arc, -SH / 2, SH / 2, 1f)

        GLES20.glClearColor(0.45f, 0.65f, 0.9f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        for (eye in 0..1) {
            GLES20.glViewport(eye * vw / 2, 0, vw / 2, vh)
            val mvp = FloatArray(16); Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTex)
            draw(bgProg, mvp, identity, bg)
            val eyeView = FloatArray(16)
            val shift = identity.clone()
            Matrix.translateM(shift, 0, if (eye == 0) 0.032f else -0.032f, 0f, 0f)
            Matrix.multiplyMM(eyeView, 0, shift, 0, view, 0)
            Matrix.multiplyMM(mvp, 0, proj, 0, eyeView, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTex)
            draw(videoProg, mvp, st, screen)
            // white gaze dot
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(eye * vw / 2 + vw / 4 - 4, vh / 2 - 4, 8, 8)
            GLES20.glClearColor(1f, 1f, 1f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        }
    }

    // Where the line of sight hits the curved screen, in page pixels
    private fun updateGaze(m: FloatArray, r: Float, d: Float, arc: Float) {
        val x = -m[2]; val y = -m[6]; val z = -m[10]
        val cz = r - d
        val a = x * x + z * z
        val disc = (z * cz).pow(2) - a * (cz * cz - r * r)
        var hit: Pair<Float, Float>? = null
        if (a > 0.001f && disc >= 0) {
            val t = (z * cz + sqrt(disc)) / a
            val u = atan2(t * x, cz - t * z) / arc + 0.5f
            val v = 0.5f - t * y / SH
            if (t > 0 && u in 0f..1f && v in 0f..1f) hit = u * W to v * H
        }
        gaze = hit
    }
}
