package com.forklift.controller

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        private const val PREFS_NAME = "forklift_prefs"
        private const val KEY_HOST = "ws_host"
        private const val KEY_INV_TILT_PITCH = "inv_tilt_pitch"
        private const val KEY_INV_TILT_ROLL = "inv_tilt_roll"

        private const val DEFAULT_HOST = "192.168.4.1"
        private const val WS_PORT = 81
        private const val HEARTBEAT_MS = 100L
        private const val RX_WATCHDOG_MS = 1500L
        private const val RECONNECT_MS = 1500L

        private const val TILT_DEADBAND_DEG = 5.0f
        private const val TILT_MAX_DEG = 30.0f
        private const val TILT_SMOOTH_ALPHA = 0.28f
    }

    // UI References
    private lateinit var connDot: View
    private lateinit var tvConnStatus: TextView
    private lateinit var tvStateBadge: TextView
    private lateinit var btnModeJoy: Button
    private lateinit var btnModeTilt: Button
    private lateinit var btnSettings: Button
    private lateinit var tvDriveHeader: TextView
    private lateinit var tvDriveCmd: TextView
    private lateinit var joystickView: JoystickView
    private lateinit var tiltContainer: LinearLayout
    private lateinit var tiltHorizonView: TiltHorizonView
    private lateinit var btnHoldDrive: Button
    private lateinit var btnZeroTilt: Button
    private lateinit var seekDriveSpeed: SeekBar
    private lateinit var tvDriveSpeedVal: TextView
    private lateinit var tvMotorLeft: TextView
    private lateinit var tvMotorRight: TextView
    private lateinit var tvMotorLift: TextView
    private lateinit var barLeft: ProgressBar
    private lateinit var barRight: ProgressBar
    private lateinit var barLift: ProgressBar
    private lateinit var tvPhoneImu: TextView
    private lateinit var tvBotImu: TextView
    private lateinit var botImuActions: LinearLayout
    private lateinit var btnGyroAssist: Button
    private lateinit var btnZeroBotImu: Button
    private lateinit var btnReconnect: Button
    private lateinit var tvLiftState: TextView
    private lateinit var btnRaise: Button
    private lateinit var btnLower: Button
    private lateinit var seekLiftSpeed: SeekBar
    private lateinit var tvLiftSpeedVal: TextView
    private lateinit var btnEstop: Button
    private lateinit var btnReset: Button

    // Network & WebSocket
    private val mainHandler = Handler(Looper.getMainLooper())
    private var connectivityManager: ConnectivityManager? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var okHttpClient: OkHttpClient? = null
    private var webSocket: WebSocket? = null
    private var isConnected = false
    private var lastRxTimeMs = 0L

    // Settings
    private var hostIp = DEFAULT_HOST
    private var invertTiltPitch = false
    private var invertTiltRoll = false

    // Control State
    private var isTiltMode = false
    private var isHoldDrivePressed = false
    private var normThrottle = 0f
    private var normSteer = 0f
    private var liftDir = 0
    private var driveCapPercent = 65
    private var liftCapPercent = 70
    private var estopActive = false
    private var tiltTripped = false
    private var botAssistOn = false

    // Native Android Hardware Sensors (Accelerometer + Gyroscope)
    private lateinit var sensorManager: SensorManager
    private var accelSensor: Sensor? = null
    private var gyroSensor: Sensor? = null
    private var tiltZeroSet = false
    private var zeroPitchDeg = 0f
    private var zeroRollDeg = 0f
    private var rawPitchDeg = 0f
    private var rawRollDeg = 0f
    private var filtPitchDeg = 0f
    private var filtRollDeg = 0f
    private var phoneGyroZDegS = 0f
    private var phoneAccelG = 1.0f

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (isConnected) {
                sendControlCommand()
                if (System.currentTimeMillis() - lastRxTimeMs > RX_WATCHDOG_MS) {
                    disconnectWebSocket()
                    scheduleReconnect()
                }
            }
            mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    private val reconnectRunnable = Runnable {
        connectWebSocket()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        loadPrefs()
        bindViews()
        setupListeners()
        initSensors()
        bindWifiProcessNetwork()
    }

    override fun onResume() {
        super.onResume()
        registerSensors()
        connectWebSocket()
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.post(heartbeatRunnable)
    }

    override fun onPause() {
        super.onPause()
        // Immediate fail-safe stop when phone locks or app goes to background
        zeroAllControls()
        sendRaw("CMD,0,0,0,0")
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.removeCallbacks(reconnectRunnable)
        unregisterSensors()
        disconnectWebSocket()
    }

    override fun onDestroy() {
        super.onDestroy()
        unbindWifiProcessNetwork()
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        hostIp = prefs.getString(KEY_HOST, DEFAULT_HOST) ?: DEFAULT_HOST
        invertTiltPitch = prefs.getBoolean(KEY_INV_TILT_PITCH, false)
        invertTiltRoll = prefs.getBoolean(KEY_INV_TILT_ROLL, false)
    }

    private fun savePrefs() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_HOST, hostIp)
            .putBoolean(KEY_INV_TILT_PITCH, invertTiltPitch)
            .putBoolean(KEY_INV_TILT_ROLL, invertTiltRoll)
            .apply()
    }

    private fun bindViews() {
        connDot = findViewById(R.id.connDot)
        tvConnStatus = findViewById(R.id.tvConnStatus)
        tvStateBadge = findViewById(R.id.tvStateBadge)
        btnModeJoy = findViewById(R.id.btnModeJoy)
        btnModeTilt = findViewById(R.id.btnModeTilt)
        btnSettings = findViewById(R.id.btnSettings)
        tvDriveHeader = findViewById(R.id.tvDriveHeader)
        tvDriveCmd = findViewById(R.id.tvDriveCmd)
        joystickView = findViewById(R.id.joystickView)
        tiltContainer = findViewById(R.id.tiltContainer)
        tiltHorizonView = findViewById(R.id.tiltHorizonView)
        btnHoldDrive = findViewById(R.id.btnHoldDrive)
        btnZeroTilt = findViewById(R.id.btnZeroTilt)
        seekDriveSpeed = findViewById(R.id.seekDriveSpeed)
        tvDriveSpeedVal = findViewById(R.id.tvDriveSpeedVal)
        tvMotorLeft = findViewById(R.id.tvMotorLeft)
        tvMotorRight = findViewById(R.id.tvMotorRight)
        tvMotorLift = findViewById(R.id.tvMotorLift)
        barLeft = findViewById(R.id.barLeft)
        barRight = findViewById(R.id.barRight)
        barLift = findViewById(R.id.barLift)
        tvPhoneImu = findViewById(R.id.tvPhoneImu)
        tvBotImu = findViewById(R.id.tvBotImu)
        botImuActions = findViewById(R.id.botImuActions)
        btnGyroAssist = findViewById(R.id.btnGyroAssist)
        btnZeroBotImu = findViewById(R.id.btnZeroBotImu)
        btnReconnect = findViewById(R.id.btnReconnect)
        tvLiftState = findViewById(R.id.tvLiftState)
        btnRaise = findViewById(R.id.btnRaise)
        btnLower = findViewById(R.id.btnLower)
        seekLiftSpeed = findViewById(R.id.seekLiftSpeed)
        tvLiftSpeedVal = findViewById(R.id.tvLiftSpeedVal)
        btnEstop = findViewById(R.id.btnEstop)
        btnReset = findViewById(R.id.btnReset)
    }

    @Suppress("ClickableViewAccessibility")
    private fun setupListeners() {
        btnModeJoy.setOnClickListener { setControlMode(false) }
        btnModeTilt.setOnClickListener { setControlMode(true) }
        btnSettings.setOnClickListener { showSettingsDialog() }

        joystickView.onMoveListener = { throttle, steer ->
            if (!isTiltMode) {
                normThrottle = throttle
                normSteer = steer
                updateCmdLabel()
                sendControlCommand()
            }
        }

        btnZeroTilt.setOnClickListener {
            zeroPitchDeg = rawPitchDeg
            zeroRollDeg = rawRollDeg
            filtPitchDeg = 0f
            filtRollDeg = 0f
            tiltZeroSet = true
            hapticTick(25)
        }

        btnHoldDrive.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isHoldDrivePressed = true
                    btnHoldDrive.setBackgroundResource(R.drawable.btn_hold_active)
                    hapticTick(20)
                    updateTiltControlOutput()
                    sendControlCommand()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isHoldDrivePressed = false
                    btnHoldDrive.setBackgroundResource(R.drawable.btn_hold_idle)
                    normThrottle = 0f
                    normSteer = 0f
                    updateCmdLabel()
                    sendControlCommand()
                    true
                }
                else -> false
            }
        }

        btnRaise.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    liftDir = 1
                    btnRaise.setBackgroundResource(R.drawable.btn_lift_active)
                    btnRaise.setTextColor(Color.BLACK)
                    btnLower.setBackgroundResource(R.drawable.btn_lift_idle)
                    btnLower.setTextColor(Color.WHITE)
                    tvLiftState.text = "RAISING"
                    hapticTick(20)
                    sendControlCommand()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (liftDir == 1) liftDir = 0
                    btnRaise.setBackgroundResource(R.drawable.btn_lift_idle)
                    btnRaise.setTextColor(Color.WHITE)
                    tvLiftState.text = "IDLE"
                    sendControlCommand()
                    true
                }
                else -> false
            }
        }

        btnLower.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    liftDir = -1
                    btnLower.setBackgroundResource(R.drawable.btn_lift_active)
                    btnLower.setTextColor(Color.BLACK)
                    btnRaise.setBackgroundResource(R.drawable.btn_lift_idle)
                    btnRaise.setTextColor(Color.WHITE)
                    tvLiftState.text = "LOWERING"
                    hapticTick(20)
                    sendControlCommand()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (liftDir == -1) liftDir = 0
                    btnLower.setBackgroundResource(R.drawable.btn_lift_idle)
                    btnLower.setTextColor(Color.WHITE)
                    tvLiftState.text = "IDLE"
                    sendControlCommand()
                    true
                }
                else -> false
            }
        }

        seekDriveSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                driveCapPercent = 30 + progress
                tvDriveSpeedVal.text = "$driveCapPercent%"
                updateCmdLabel()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekLiftSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                liftCapPercent = 40 + progress
                tvLiftSpeedVal.text = "$liftCapPercent%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnEstop.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                estopActive = true
                zeroAllControls()
                btnReset.visibility = View.VISIBLE
                setBadge("E-STOP LATCHED", "#EF4444")
                hapticTick(120)
                sendRaw("ESTOP")
                true
            } else {
                false
            }
        }

        btnReset.setOnClickListener {
            estopActive = false
            tiltTripped = false
            zeroAllControls()
            btnReset.visibility = View.GONE
            hapticTick(30)
            sendRaw("RESET")
        }

        btnGyroAssist.setOnClickListener {
            sendRaw(if (botAssistOn) "ASSIST,0" else "ASSIST,1")
        }

        btnZeroBotImu.setOnClickListener {
            sendRaw("CAL_IMU")
            hapticTick(30)
        }

        btnReconnect.setOnClickListener {
            disconnectWebSocket()
            connectWebSocket()
        }
    }

    private fun setControlMode(tilt: Boolean) {
        zeroAllControls()
        sendControlCommand()
        isTiltMode = tilt
        if (tilt) {
            tiltZeroSet = false
            btnModeTilt.setBackgroundResource(R.drawable.btn_mode_active)
            btnModeTilt.setTextColor(Color.WHITE)
            btnModeJoy.setBackgroundResource(R.drawable.btn_mode_inactive)
            btnModeJoy.setTextColor(Color.parseColor("#94A3B8"))
            joystickView.visibility = View.GONE
            tiltContainer.visibility = View.VISIBLE
            tvDriveHeader.text = "DRIVE & STEER (GYRO TILT)"
        } else {
            btnModeJoy.setBackgroundResource(R.drawable.btn_mode_active)
            btnModeJoy.setTextColor(Color.WHITE)
            btnModeTilt.setBackgroundResource(R.drawable.btn_mode_inactive)
            btnModeTilt.setTextColor(Color.parseColor("#94A3B8"))
            tiltContainer.visibility = View.GONE
            joystickView.visibility = View.VISIBLE
            tvDriveHeader.text = "DRIVE & STEER (JOYSTICK)"
        }
    }

    // =========================================================================
    // NATIVE ANDROID HARDWARE SENSORS (NO HTTP/HTTPS RESTRICTIONS!)
    // =========================================================================
    private fun initSensors() {
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    }

    private fun registerSensors() {
        accelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun unregisterSensors() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                phoneAccelG = sqrt(ax * ax + ay * ay + az * az) / 9.81f

                // Landscape orientation mapping:
                // Tilt top away -> pitch increases (+ = forward)
                // Tilt right side down -> roll increases (+ = steer right)
                rawPitchDeg = Math.toDegrees(atan2((-ax).toDouble(), az.toDouble())).toFloat()
                rawRollDeg = Math.toDegrees(
                    atan2(ay.toDouble(), sqrt((ax * ax + az * az).toDouble()))
                ).toFloat()

                if (!tiltZeroSet) {
                    zeroPitchDeg = rawPitchDeg
                    zeroRollDeg = rawRollDeg
                    filtPitchDeg = 0f
                    filtRollDeg = 0f
                    tiltZeroSet = true
                }

                var dPitch = rawPitchDeg - zeroPitchDeg
                var dRoll = rawRollDeg - zeroRollDeg
                if (invertTiltPitch) dPitch = -dPitch
                if (invertTiltRoll) dRoll = -dRoll

                filtPitchDeg += TILT_SMOOTH_ALPHA * (dPitch - filtPitchDeg)
                filtRollDeg += TILT_SMOOTH_ALPHA * (dRoll - filtRollDeg)

                tiltHorizonView.updateTilt(
                    filtPitchDeg / TILT_MAX_DEG,
                    filtRollDeg / TILT_MAX_DEG,
                    isHoldDrivePressed
                )

                tvPhoneImu.text = String.format(
                    "PHONE IMU\nP:%5.1f°  R:%5.1f°\nG:%4.0f°/s A:%4.2fg",
                    filtPitchDeg, filtRollDeg, phoneGyroZDegS, phoneAccelG
                )

                if (isTiltMode && isHoldDrivePressed && !estopActive && !tiltTripped) {
                    updateTiltControlOutput()
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                phoneGyroZDegS = Math.toDegrees(event.values[2].toDouble()).toFloat()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun mapTiltAxis(deg: Float): Float {
        val a = abs(deg)
        if (a <= TILT_DEADBAND_DEG) return 0f
        val clamped = a.coerceAtMost(TILT_MAX_DEG)
        val norm = (clamped - TILT_DEADBAND_DEG) / (TILT_MAX_DEG - TILT_DEADBAND_DEG)
        return if (deg >= 0f) norm else -norm
    }

    private fun updateTiltControlOutput() {
        normThrottle = mapTiltAxis(filtPitchDeg)
        normSteer = mapTiltAxis(filtRollDeg)
        updateCmdLabel()
    }

    // =========================================================================
    // WI-FI BINDING (ALLOWS CONNECTING TO 192.168.4.1 EVEN WITH MOBILE DATA ON)
    // =========================================================================
    private fun bindWifiProcessNetwork() {
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
                mainHandler.post {
                    if (!isConnected) connectWebSocket()
                }
            }

            override fun onLost(network: Network) {
                cm.bindProcessToNetwork(null)
            }
        }
        wifiCallback = callback
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: Exception) {
        }
    }

    private fun unbindWifiProcessNetwork() {
        val cm = connectivityManager ?: return
        wifiCallback?.let {
            try {
                cm.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        cm.bindProcessToNetwork(null)
    }

    // =========================================================================
    // WEBSOCKET CLIENT
    // =========================================================================
    private fun connectWebSocket() {
        mainHandler.removeCallbacks(reconnectRunnable)
        disconnectWebSocket()

        setConnIndicator("#F59E0B", "CONNECTING...")
        setBadge("LINKING $hostIp", "#F59E0B")

        val client = OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        okHttpClient = client

        val request = Request.Builder()
            .url("ws://$hostIp:$WS_PORT")
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                mainHandler.post {
                    isConnected = true
                    lastRxTimeMs = System.currentTimeMillis()
                    setConnIndicator("#22C55E", "CONNECTED")
                    sendControlCommand()
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                mainHandler.post {
                    lastRxTimeMs = System.currentTimeMillis()
                    handleServerMessage(text.trim())
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                mainHandler.post { handleDisconnect() }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                mainHandler.post { handleDisconnect() }
            }
        })
    }

    private fun disconnectWebSocket() {
        isConnected = false
        try {
            webSocket?.close(1000, "Client closing")
        } catch (_: Exception) {
        }
        webSocket = null
    }

    private fun handleDisconnect() {
        isConnected = false
        zeroAllControls()
        setConnIndicator("#EF4444", "DISCONNECTED")
        setBadge("FAIL-SAFE ACTIVE", "#EF4444")
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, RECONNECT_MS)
    }

    private fun sendRaw(msg: String) {
        if (isConnected) {
            webSocket?.send(msg)
        }
    }

    private fun sendControlCommand() {
        if (estopActive || tiltTripped) {
            sendRaw("CMD,0,0,0,1")
            return
        }
        val dCap = driveCapPercent / 100f
        val lCap = liftCapPercent / 100f
        val throttle = (normThrottle * 255f * dCap).roundToInt()
        val steer = (normSteer * 255f * dCap).roundToInt()
        val lift = (liftDir * 255f * lCap).roundToInt()
        sendRaw("CMD,$throttle,$steer,$lift,0")
    }

    private fun handleServerMessage(data: String) {
        if (data == "BUSY") {
            setConnIndicator("#EF4444", "BUSY")
            setBadge("ANOTHER PHONE CONNECTED", "#EF4444")
            return
        }

        if (data.startsWith("STAT,")) {
            val p = data.split(",")
            if (p.size == 13) {
                estopActive = (p[1] == "1")
                val failsafe = (p[2] == "1")
                tiltTripped = (p[3] == "1")
                val leftPwm = p[4].toIntOrNull() ?: 0
                val rightPwm = p[5].toIntOrNull() ?: 0
                val liftPwm = p[6].toIntOrNull() ?: 0
                val imuOk = (p[7] == "1")
                val botPitch = p[8]
                val botRoll = p[9]
                val botYaw = p[10]
                val botAcc = p[11]
                botAssistOn = (p[12] == "1")

                btnReset.visibility = if (estopActive || tiltTripped) View.VISIBLE else View.GONE

                tvMotorLeft.text = String.format("LEFT WHEEL   : %4d", leftPwm)
                tvMotorRight.text = String.format("RIGHT WHEEL  : %4d", rightPwm)
                tvMotorLift.text = String.format("FORK LIFT    : %4d", liftPwm)
                barLeft.progress = abs(leftPwm).coerceIn(0, 255)
                barRight.progress = abs(rightPwm).coerceIn(0, 255)
                barLift.progress = abs(liftPwm).coerceIn(0, 255)

                if (imuOk) {
                    tvBotImu.text = "FORKLIFT IMU\nP:${botPitch}° R:${botRoll}°\nY:${botYaw}°/s A:${botAcc}g"
                    tvBotImu.setTextColor(Color.parseColor("#86EFAC"))
                    botImuActions.visibility = View.VISIBLE
                    btnGyroAssist.text = if (botAssistOn) "ASSIST: ON" else "ASSIST: OFF"
                    btnGyroAssist.setBackgroundResource(
                        if (botAssistOn) R.drawable.btn_mode_active else R.drawable.btn_secondary
                    )
                } else {
                    tvBotImu.text = "FORKLIFT IMU: Not wired\n(Phone Gyro works natively)"
                    tvBotImu.setTextColor(Color.parseColor("#94A3B8"))
                    botImuActions.visibility = View.GONE
                }

                when {
                    estopActive -> setBadge("E-STOP LATCHED", "#EF4444")
                    tiltTripped -> setBadge("TILT SAFETY STOP", "#EF4444")
                    failsafe -> setBadge("FAIL-SAFE STOP", "#F59E0B")
                    else -> setBadge("READY", "#22C55E")
                }
            }
        }
    }

    private fun zeroAllControls() {
        normThrottle = 0f
        normSteer = 0f
        liftDir = 0
        isHoldDrivePressed = false
        joystickView.resetCenter()
        btnHoldDrive.setBackgroundResource(R.drawable.btn_hold_idle)
        btnRaise.setBackgroundResource(R.drawable.btn_lift_idle)
        btnRaise.setTextColor(Color.WHITE)
        btnLower.setBackgroundResource(R.drawable.btn_lift_idle)
        btnLower.setTextColor(Color.WHITE)
        tvLiftState.text = "IDLE"
        updateCmdLabel()
    }

    private fun updateCmdLabel() {
        val dCap = driveCapPercent / 100f
        val t = (normThrottle * 255f * dCap).roundToInt()
        val s = (normSteer * 255f * dCap).roundToInt()
        tvDriveCmd.text = "T: $t | S: $s"
    }

    private fun setConnIndicator(hexColor: String, text: String) {
        val bg = connDot.background.mutate() as? GradientDrawable
        bg?.setColor(Color.parseColor(hexColor))
        tvConnStatus.text = text
    }

    private fun setBadge(text: String, hexColor: String) {
        tvStateBadge.text = text
        tvStateBadge.setTextColor(Color.parseColor(hexColor))
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val etHost = EditText(this).apply {
            hint = "Forklift IP (default 192.168.4.1)"
            setText(hostIp)
        }
        val cbInvPitch = CheckBox(this).apply {
            text = "Invert Phone Tilt Forward/Reverse"
            isChecked = invertTiltPitch
        }
        val cbInvRoll = CheckBox(this).apply {
            text = "Invert Phone Tilt Left/Right"
            isChecked = invertTiltRoll
        }

        layout.addView(etHost)
        layout.addView(cbInvPitch)
        layout.addView(cbInvRoll)

        AlertDialog.Builder(this)
            .setTitle("Controller Setup")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                hostIp = etHost.text.toString().trim().ifEmpty { DEFAULT_HOST }
                invertTiltPitch = cbInvPitch.isChecked
                invertTiltRoll = cbInvRoll.isChecked
                savePrefs()
                connectWebSocket()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hapticTick(durationMs: Long) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(
                    VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(durationMs)
                }
            }
        } catch (_: Exception) {
        }
    }
}
