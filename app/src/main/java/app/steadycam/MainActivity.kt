package app.steadycam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SteadyCam: records video with the phone's own stabilisation switched off (by default) while logging
 * the gyroscope on the SAME clock as the camera frames (both use the elapsedRealtime nanosecond timebase
 * when the camera reports SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME).
 *
 * Output folder: Download/SteadyCam/<yyyyMMdd_HHmmss>/  ->  video.mp4, gyro.csv, frames.csv, meta.json
 */
class MainActivity : Activity(), SensorEventListener {

    private lateinit var tv: TextureView
    private lateinit var status: TextView
    private lateinit var recBtn: Button
    private lateinit var resBtn: Button
    private lateinit var codecBtn: Button
    private lateinit var eisBtn: Button
    private lateinit var oisBtn: Button

    private lateinit var camMgr: CameraManager
    private lateinit var sm: SensorManager
    private var gyro: Sensor? = null

    private var camId = ""
    private var chars: CameraCharacteristics? = null
    private var cam: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var recPfd: ParcelFileDescriptor? = null

    private val camThread = HandlerThread("steady-cam").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val sensorThread = HandlerThread("steady-gyro").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    private val lock = Any()
    private var gyroOut: BufferedWriter? = null
    private var framesOut: BufferedWriter? = null
    @Volatile private var gyroLogging = false
    @Volatile private var frameLogging = false
    private var frameIdx = 0L
    private var gyroCount = 0L
    private var recording = false
    private var recStartMs = 0L

    private var sizes: List<Size> = emptyList()
    private var sizeIdx = 0
    private var hevc = false
    private var eisOn = false   // phone's own video stabilisation (default OFF: raw footage matches raw gyro)
    private var oisOn = false   // optical stabilisation (default OFF for the same reason)
    private var sessionName = ""

    // ------------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        camMgr = getSystemService(CAMERA_SERVICE) as CameraManager
        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        buildUi()
        pickCamera()
        refreshButtons()
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCameraIfReady()
        else toast("Izin kamera dibutuhkan")
    }

    override fun onResume() {
        super.onResume()
        openCameraIfReady()
    }

    override fun onPause() {
        if (recording) stopRecording()
        session?.close(); session = null
        cam?.close(); cam = null
        super.onPause()
    }

    override fun onDestroy() {
        camThread.quitSafely()
        sensorThread.quitSafely()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI
    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        tv = TextureView(this)
        val w = resources.displayMetrics.widthPixels
        root.addView(tv, FrameLayout.LayoutParams(w, w * 16 / 9, Gravity.TOP))
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openCameraIfReady()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                previewSurface?.release(); previewSurface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(24, 16, 24, 40)
        panel.setBackgroundColor(0xB3000000.toInt())
        status = TextView(this)
        status.setTextColor(Color.WHITE)
        status.textSize = 13f
        status.text = "Siap"
        panel.addView(status)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        resBtn = smallBtn { if (!recording && sizes.isNotEmpty()) { sizeIdx = (sizeIdx + 1) % sizes.size; refreshButtons() } }
        codecBtn = smallBtn { if (!recording) { hevc = !hevc; refreshButtons() } }
        eisBtn = smallBtn { if (!recording) { eisOn = !eisOn; refreshButtons() } }
        oisBtn = smallBtn { if (!recording) { oisOn = !oisOn; refreshButtons() } }
        for (b in listOf(resBtn, codecBtn, eisBtn, oisBtn)) {
            row.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        panel.addView(row)

        recBtn = Button(this)
        recBtn.text = "REKAM"
        recBtn.textSize = 18f
        recBtn.setOnClickListener { if (recording) stopRecording() else startRecording() }
        panel.addView(recBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 160))

        root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun smallBtn(onClick: () -> Unit): Button {
        val b = Button(this)
        b.textSize = 11f
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun refreshButtons() {
        val s = sizes.getOrNull(sizeIdx)
        resBtn.text = if (s != null) "${s.width}x${s.height}" else "-"
        codecBtn.text = if (hevc) "H.265" else "H.264"
        eisBtn.text = "EIS HP: " + if (eisOn) "ON" else "OFF"
        oisBtn.text = "OIS: " + if (oisOn) "ON" else "OFF"
    }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    private fun showStatus(msg: String) = runOnUiThread { status.text = msg }

    // ------------------------------------------------------------------ camera setup
    private fun pickCamera() {
        val ids = camMgr.cameraIdList.filter {
            camMgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        camId = if (ids.contains("0")) "0" else ids.firstOrNull() ?: return
        val c = camMgr.getCameraCharacteristics(camId)
        chars = c
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val all = map.getOutputSizes(MediaRecorder::class.java)?.toList() ?: emptyList()
        val wide = all.filter { it.width * 9 == it.height * 16 && it.width in listOf(1280, 1920, 3840) }
            .sortedBy { it.width }
        sizes = if (wide.isNotEmpty()) wide else all.filter { it.width <= 1920 }.sortedBy { it.width }.takeLast(1)
        sizeIdx = sizes.indexOfFirst { it.width == 1920 }.let { if (it >= 0) it else sizes.lastIndex }
    }

    private fun previewSize(): Size {
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val list = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        return list.firstOrNull { it.width == 1280 && it.height == 720 }
            ?: list.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }.maxByOrNull { it.width }
            ?: Size(1280, 720)
    }

    @SuppressLint("MissingPermission")
    private fun openCameraIfReady() {
        if (cam != null || camId.isEmpty() || !tv.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        camMgr.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(c: CameraDevice) { cam = c; startPreview() }
            override fun onDisconnected(c: CameraDevice) { c.close(); cam = null }
            override fun onError(c: CameraDevice, e: Int) { c.close(); cam = null; toast("Kamera error $e") }
        }, camHandler)
    }

    private fun ensurePreviewSurface(): Surface? {
        if (previewSurface == null) {
            val st = tv.surfaceTexture ?: return null
            val ps = previewSize()
            st.setDefaultBufferSize(ps.width, ps.height)
            previewSurface = Surface(st)
        }
        return previewSurface
    }

    @Suppress("DEPRECATION")
    private fun startPreview() {
        val c = cam ?: return
        val surf = ensurePreviewSurface() ?: return
        c.createCaptureSession(listOf(surf), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                val b = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(surf)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                s.setRepeatingRequest(b.build(), null, camHandler)
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { toast("Preview gagal dibuat") }
        }, camHandler)
    }

    // ------------------------------------------------------------------ files (MediaStore Downloads)
    private fun newFile(name: String, mime: String): Uri {
        val v = ContentValues()
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime)
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/SteadyCam/$sessionName")
        return contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
            ?: throw IllegalStateException("Gagal membuat file $name")
    }

    private fun textWriter(name: String, mime: String): BufferedWriter {
        val os = contentResolver.openOutputStream(newFile(name, mime))
            ?: throw IllegalStateException("Gagal membuka $name")
        return BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8), 1 shl 16)
    }

    // ------------------------------------------------------------------ recording
    @Suppress("DEPRECATION")
    private fun startRecording() {
        val c = cam ?: run { toast("Kamera belum siap"); return }
        val size = sizes.getOrNull(sizeIdx) ?: return
        val g = gyro ?: run { toast("HP ini tidak punya gyroscope"); return }
        try {
            sessionName = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val videoUri = newFile("video.mp4", "video/mp4")
            recPfd = contentResolver.openFileDescriptor(videoUri, "rw")
            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val bitrate = (if (size.width >= 3840) 100_000_000 else 40_000_000) * (if (hevc) 6 else 10) / 10

            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            val withAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (withAudio) r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(recPfd!!.fileDescriptor)
            r.setVideoEncodingBitRate(bitrate)
            r.setVideoFrameRate(30)
            r.setVideoSize(size.width, size.height)
            r.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            if (withAudio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(192_000)
                r.setAudioSamplingRate(48_000)
            }
            r.setOrientationHint(sensorOrientation)   // portrait-locked activity => hint == sensor orientation
            r.prepare()
            recorder = r

            synchronized(lock) {
                gyroOut = textWriter("gyro.csv", "text/csv")
                gyroOut!!.write("timestamp_ns,wx,wy,wz\n")
                framesOut = textWriter("frames.csv", "text/csv")
                framesOut!!.write("frame,timestamp_ns,exposure_ns,rolling_shutter_skew_ns,focal_mm\n")
            }
            frameIdx = 0; gyroCount = 0
            gyroLogging = true
            sm.registerListener(this, g, 5000, sensorHandler)   // 5000 us = 200 Hz

            val prev = ensurePreviewSurface() ?: run { toast("Preview belum siap"); stopRecording(); return }
            session?.close(); session = null
            c.createCaptureSession(listOf(prev, r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val b = c.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        b.addTarget(prev); b.addTarget(r.surface)
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        applyStabilisation(b)
                        pickFps()?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        s.setRepeatingRequest(b.build(), frameCb, camHandler)
                        r.start()
                        frameLogging = true
                        recording = true
                        recStartMs = System.currentTimeMillis()
                        runOnUiThread { recBtn.text = "STOP"; ticker() }
                    } catch (e: Exception) {
                        toast("Gagal mulai rekam: ${e.message}")
                        runOnUiThread { stopRecording() }
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    toast("Session rekam gagal (resolusi/codec tidak didukung?)")
                    runOnUiThread { stopRecording() }
                }
            }, camHandler)
        } catch (e: Exception) {
            toast("Error: ${e.message}")
            stopRecording()
        }
    }

    private fun applyStabilisation(b: CaptureRequest.Builder) {
        val c = chars ?: return
        val vs = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList() ?: emptyList()
        val want = if (eisOn) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        if (vs.contains(want)) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, want)
        val os = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList() ?: emptyList()
        val wantO = if (oisOn) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        if (os.contains(wantO)) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, wantO)
    }

    private fun pickFps(): Range<Int>? {
        val r = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return r.firstOrNull { it.lower == 30 && it.upper == 30 } ?: r.firstOrNull { it.upper == 30 }
    }

    private val frameCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, res: TotalCaptureResult) {
            if (!frameLogging) return
            val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val exp = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val skew = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
            val fl = res.get(CaptureResult.LENS_FOCAL_LENGTH) ?: 0f
            synchronized(lock) { framesOut?.write("${frameIdx++},$ts,$exp,$skew,$fl\n") }
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (!gyroLogging) return
        synchronized(lock) {
            gyroOut?.write("${e.timestamp},${e.values[0]},${e.values[1]},${e.values[2]}\n")
            gyroCount++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun ticker() {
        if (!recording) return
        val sec = (System.currentTimeMillis() - recStartMs) / 1000
        val gc = synchronized(lock) { gyroCount }
        status.text = "REC %d:%02d   frame %d   gyro %d".format(sec / 60, sec % 60, frameIdx, gc)
        status.postDelayed({ ticker() }, 500)
    }

    private fun stopRecording() {
        val wasRecording = recording
        recording = false
        frameLogging = false
        gyroLogging = false
        sm.unregisterListener(this)
        try { session?.stopRepeating(); session?.abortCaptures() } catch (_: Exception) {}
        try { if (wasRecording) recorder?.stop() } catch (e: RuntimeException) { toast("Video terlalu pendek / gagal disimpan") }
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        try { recPfd?.close() } catch (_: Exception) {}
        recPfd = null
        var frames = 0L; var gyros = 0L
        synchronized(lock) {
            frames = frameIdx; gyros = gyroCount
            try { gyroOut?.flush(); gyroOut?.close() } catch (_: Exception) {}
            try { framesOut?.flush(); framesOut?.close() } catch (_: Exception) {}
            gyroOut = null; framesOut = null
        }
        if (wasRecording) {
            try { writeMeta() } catch (e: Exception) { toast("meta.json gagal: ${e.message}") }
            showStatus("Tersimpan: Download/SteadyCam/$sessionName  ($frames frame, $gyros sampel gyro)")
        }
        runOnUiThread { recBtn.text = "REKAM" }
        session?.close(); session = null
        startPreview()
    }

    private fun writeMeta() {
        val c = chars ?: return
        val size = sizes.getOrNull(sizeIdx) ?: return
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        // approx. focal length in pixels of the recorded stream's long side (sensor horizontal axis)
        val focalPx = if (phys != null && phys.width > 0f) focal / phys.width * size.width else 0f
        val tsSrc = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val m = JSONObject()
        m.put("app", "SteadyCam 0.1")
        m.put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
        m.put("camera_id", camId)
        m.put("video_width", size.height)           // portrait file: long side is height
        m.put("video_height", size.width)
        m.put("stream_width", size.width)
        m.put("stream_height", size.height)
        m.put("fps", 30)
        m.put("codec", if (hevc) "hevc" else "h264")
        m.put("focal_mm", focal.toDouble())
        m.put("sensor_width_mm", phys?.width?.toDouble() ?: 0.0)
        m.put("sensor_height_mm", phys?.height?.toDouble() ?: 0.0)
        m.put("active_array", if (active != null) "${active.width()}x${active.height()}" else "")
        m.put("focal_px", focalPx.toDouble())
        m.put("sensor_orientation", c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
        m.put("timestamp_source", if (tsSrc == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "REALTIME" else "UNKNOWN")
        m.put("eis_phone", eisOn)
        m.put("ois", oisOn)
        val w = textWriter("meta.json", "application/json")
        w.write(m.toString(2)); w.flush(); w.close()
    }
}
