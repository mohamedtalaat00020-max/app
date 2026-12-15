package com.example.callrecorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * خدمة أمامية (Foreground) تدعم وضعين:
 *  1) مراقبة المكالمات: تبدأ التسجيل عند رفع السماعة وتتوقف عند انتهاء المكالمة.
 *  2) التسجيل عبر سماعة بلوتوث (WAV).
 * يظهر إشعار دائم للمستخدم طوال عمل الخدمة.
 */
class CallRecordingService : Service() {

    companion object {
        const val ACTION_START_MONITOR = "com.example.callrecorder.action.START_MONITOR"
        const val ACTION_START_BLUETOOTH = "com.example.callrecorder.action.START_BLUETOOTH"
        const val ACTION_STOP = "com.example.callrecorder.action.STOP"

        private const val CHANNEL_ID = "call_record_channel"
        private const val NOTIFICATION_ID = 1
        private const val MIN_VALID_M4A_BYTES = 1024L

        const val PREFS = "recorder_prefs"
        const val KEY_MONITORING = "monitoring_enabled"

        fun send(context: Context, action: String) {
            val intent = Intent(context, CallRecordingService::class.java).setAction(action)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private lateinit var telephonyManager: TelephonyManager
    private lateinit var notificationManager: NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()

    // وضع المكالمات
    private var monitoring = false
    private var telephonyCallback: Any? = null
    private var legacyListener: PhoneStateListener? = null
    private var mediaRecorder: MediaRecorder? = null
    private var callFile: File? = null

    // وضع البلوتوث
    @Volatile
    private var btRecorder: BluetoothAudioRecorder? = null
    @Volatile
    private var btFile: File? = null

    override fun onCreate() {
        super.onCreate()
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // يجب استدعاء startForeground خلال 5 ثوانٍ من startForegroundService مهما كان الأمر
        if (!enterForeground()) {
            RecordingState.setState(RecState.IDLE)
            finishService()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_START_MONITOR -> startMonitoring()
            ACTION_START_BLUETOOTH -> startBluetooth()
            ACTION_STOP -> stopAll()
            null -> {
                // إعادة تشغيل تلقائية من النظام بعد إنهاء العملية
                val wasMonitoring = getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getBoolean(KEY_MONITORING, false)
                if (wasMonitoring) startMonitoring() else finishService()
            }
            else -> if (!monitoring && btRecorder == null) finishService()
        }
        return if (monitoring) START_STICKY else START_NOT_STICKY
    }

    // ------------------------------------------------------------ مراقبة المكالمات

    private fun startMonitoring() {
        if (btRecorder != null) {
            RecordingState.postMessage(getString(R.string.err_busy_bt))
            return
        }
        if (monitoring) {
            updateNotification()
            return
        }
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            RecordingState.postMessage(getString(R.string.err_no_phone_permission))
            finishService()
            return
        }
        try {
            registerCallStateListener()
        } catch (e: Exception) {
            RecordingState.postMessage(getString(R.string.err_listener_failed))
            finishService()
            return
        }
        monitoring = true
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_MONITORING, true).apply()
        RecordingState.setState(RecState.MONITORING)
        updateNotification()
    }

    @Suppress("DEPRECATION")
    private fun registerCallStateListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callback = MonitorCallback()
            telephonyManager.registerTelephonyCallback(mainExecutor, callback)
            telephonyCallback = callback
        } else {
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallState(state)
                }
            }
            telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            legacyListener = listener
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private inner class MonitorCallback : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            handleCallState(state)
        }
    }

    @Suppress("DEPRECATION")
    private fun unregisterCallStateListener() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (telephonyCallback as? TelephonyCallback)?.let {
                    telephonyManager.unregisterTelephonyCallback(it)
                }
            } else {
                legacyListener?.let { telephonyManager.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        } catch (_: Exception) {
        }
        telephonyCallback = null
        legacyListener = null
    }

    private fun handleCallState(state: Int) {
        if (!monitoring) return
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> if (mediaRecorder == null) startCallRecording()
            TelephonyManager.CALL_STATE_IDLE -> if (mediaRecorder != null) stopCallRecording()
        }
    }

    private fun createRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

    private fun startCallRecording() {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            RecordingState.postMessage(getString(R.string.err_no_audio_permission))
            return
        }
        if (!RecordingStorage.hasEnoughSpace(this)) {
            RecordingState.postMessage(getString(R.string.err_low_storage))
            return
        }
        val file = RecordingStorage.newFile(this, "Call", "m4a")

        // VOICE_RECOGNITION أولاً (وضوح أفضل)، ثم MIC كخيار احتياطي إن رفضه الجهاز
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (source in sources) {
            val recorder = createRecorder()
            try {
                recorder.apply {
                    setAudioSource(source)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioChannels(1)
                    setAudioSamplingRate(44100)
                    setAudioEncodingBitRate(96000)
                    setOutputFile(file.absolutePath)
                    prepare()
                    start()
                }
                mediaRecorder = recorder
                callFile = file
                RecordingStorage.activePath = file.absolutePath
                RecordingState.setState(RecState.RECORDING_CALL)
                updateNotification()
                return
            } catch (e: Exception) {
                releaseQuietly(recorder)
                file.delete()
            }
        }
        RecordingState.postMessage(getString(R.string.err_call_record_failed))
    }

    private fun stopCallRecording() {
        val recorder = mediaRecorder ?: return
        val file = callFile
        mediaRecorder = null
        callFile = null

        var stoppedCleanly = true
        try {
            recorder.stop()
        } catch (e: RuntimeException) {
            // يحدث إذا انتهت المكالمة قبل وصول أي بيانات صوتية
            stoppedCleanly = false
        }
        releaseQuietly(recorder)
        RecordingStorage.activePath = null

        if (file != null) {
            if (!stoppedCleanly || file.length() < MIN_VALID_M4A_BYTES) {
                file.delete()
                RecordingState.postMessage(getString(R.string.info_empty_discarded))
            } else {
                RecordingState.postMessage(getString(R.string.info_saved))
            }
        }
        if (monitoring) {
            RecordingState.setState(RecState.MONITORING)
            updateNotification()
        }
    }

    private fun releaseQuietly(recorder: MediaRecorder) {
        try {
            recorder.reset()
        } catch (_: Exception) {
        }
        try {
            recorder.release()
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ تسجيل البلوتوث

    private fun startBluetooth() {
        if (monitoring) {
            RecordingState.postMessage(getString(R.string.err_busy_monitor))
            return
        }
        if (btRecorder != null) {
            RecordingState.postMessage(getString(R.string.err_bt_already))
            return
        }
        if (!RecordingStorage.hasEnoughSpace(this)) {
            RecordingState.postMessage(getString(R.string.err_low_storage))
            finishService()
            return
        }

        val recorder = BluetoothAudioRecorder(this)
        val file = RecordingStorage.newFile(this, "BT", "wav")
        btRecorder = recorder
        btFile = file
        recorder.onError = { message ->
            RecordingState.postMessage(message)
            runOnWorker { finishBluetooth(recorder); mainHandler.post { finishService() } }
        }
        RecordingState.setState(RecState.RECORDING_BLUETOOTH)
        updateNotification()

        runOnWorker {
            try {
                recorder.start(file)
                RecordingStorage.activePath = file.absolutePath
            } catch (e: RecorderException) {
                failBluetoothStart(recorder, e.message)
            } catch (e: Exception) {
                failBluetoothStart(recorder, getString(R.string.err_bt_start_failed))
            }
        }
    }

    private fun failBluetoothStart(recorder: BluetoothAudioRecorder, message: String?) {
        btRecorder = null
        btFile?.delete()
        btFile = null
        RecordingStorage.activePath = null
        RecordingState.postMessage(message ?: getString(R.string.err_bt_start_failed))
        mainHandler.post { finishService() }
    }

    /** يوقف مسجّل البلوتوث ويُنهي الملف (يُستدعى من خيط العمل). */
    private fun finishBluetooth(recorder: BluetoothAudioRecorder) {
        recorder.onError = null
        try {
            recorder.stop()
        } catch (_: Exception) {
        }
        val file = btFile
        btRecorder = null
        btFile = null
        RecordingStorage.activePath = null
        if (file != null && file.exists()) {
            if (file.length() <= BluetoothAudioRecorder.WAV_HEADER_SIZE) {
                file.delete()
                RecordingState.postMessage(getString(R.string.info_empty_discarded))
            } else {
                RecordingState.postMessage(getString(R.string.info_saved))
            }
        }
    }

    private fun runOnWorker(block: () -> Unit) {
        try {
            worker.execute(block)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    // ------------------------------------------------------------ الإيقاف

    private fun stopAll() {
        monitoring = false
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_MONITORING, false).apply()
        unregisterCallStateListener()
        stopCallRecording()

        val bt = btRecorder
        if (bt != null) {
            // الإيقاف على خيط العمل كي لا يُحجَب الخيط الرئيسي إن كان البدء ما يزال جارياً
            runOnWorker {
                finishBluetooth(bt)
                mainHandler.post { finishService() }
            }
        } else {
            finishService()
        }
    }

    private fun finishService() {
        if (monitoring || mediaRecorder != null) return
        RecordingState.setState(RecState.IDLE)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        monitoring = false
        unregisterCallStateListener()
        stopCallRecording()
        btRecorder?.let { finishBluetooth(it) }
        RecordingStorage.activePath = null
        RecordingState.setState(RecState.IDLE)
        worker.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ الإشعار

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun enterForeground(): Boolean {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            RecordingState.postMessage(getString(R.string.err_no_audio_permission))
            return false
        }
        return try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            RecordingState.postMessage(getString(R.string.msg_start_failed))
            false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun currentText(): String = when {
        mediaRecorder != null -> getString(R.string.notif_text_recording_call)
        btRecorder != null -> getString(R.string.notif_text_recording_bt)
        monitoring -> getString(R.string.notif_text_monitoring)
        else -> getString(R.string.notif_text_starting)
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            flags
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, CallRecordingService::class.java).setAction(ACTION_STOP),
            flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(currentText())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification() {
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }
}
