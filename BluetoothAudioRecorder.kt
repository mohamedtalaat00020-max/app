package com.example.callrecorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** خطأ برسالة جاهزة للعرض للمستخدم. */
class RecorderException(message: String) : Exception(message)

/**
 * يسجّل الصوت من سماعة بلوتوث (SCO / BLE) إلى ملف WAV صالح للتشغيل
 * (الكود الأصلي كان يحفظ PCM خام بلا ترويسة فلا يعمل في المشغلات).
 *
 * ملاحظة: [start] تنتظر اتصال SCO على الأجهزة القديمة، لذلك يجب استدعاؤها
 * من خيط خلفي وليس من الخيط الرئيسي.
 */
class BluetoothAudioRecorder(context: Context) {

    companion object {
        const val SAMPLE_RATE = 16000
        const val WAV_HEADER_SIZE = 44
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val SCO_WAIT_SECONDS = 5L
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    private var recording = false
    private var audioRecord: AudioRecord? = null
    private var writerThread: Thread? = null
    private var previousMode = AudioManager.MODE_NORMAL
    private var routed = false

    /** تُستدعى عند فشل القراءة/الكتابة أثناء التسجيل (من خيط الكتابة). */
    @Volatile
    var onError: ((String) -> Unit)? = null

    val isRecording: Boolean get() = recording

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(outputFile: File) {
        if (recording || audioRecord != null) {
            throw RecorderException(appContext.getString(R.string.err_bt_already))
        }
        checkPermissions()
        previousMode = audioManager.mode

        var record: AudioRecord? = null
        try {
            val inputDevice = routeToBluetooth()

            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
            if (minBuffer <= 0) throw RecorderException(appContext.getString(R.string.err_bt_init))
            val bufferSize = minBuffer * 2

            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw RecorderException(appContext.getString(R.string.err_bt_init))
            }
            if (inputDevice != null) record.setPreferredDevice(inputDevice)

            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw RecorderException(appContext.getString(R.string.err_bt_init))
            }

            audioRecord = record
            recording = true
            val activeRecord = record
            writerThread = Thread({ writeLoop(activeRecord, outputFile, bufferSize) }, "bt-wav-writer")
                .also { it.start() }
        } catch (e: RecorderException) {
            cleanupAfterFailure(record)
            throw e
        } catch (e: SecurityException) {
            cleanupAfterFailure(record)
            throw RecorderException(appContext.getString(R.string.err_no_bt_permission))
        } catch (e: Exception) {
            cleanupAfterFailure(record)
            throw RecorderException(appContext.getString(R.string.err_bt_start_failed))
        }
    }

    /** آمنة للاستدعاء أكثر من مرة. */
    @Synchronized
    fun stop() {
        recording = false
        try {
            writerThread?.join(3000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        writerThread = null

        audioRecord?.let { r ->
            try {
                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
            } catch (_: IllegalStateException) {
            }
            try {
                r.release()
            } catch (_: Exception) {
            }
        }
        audioRecord = null
        resetRouting()
    }

    // ---------------------------------------------------------------- كتابة WAV

    private fun writeLoop(record: AudioRecord, file: File, bufferSize: Int) {
        var failed = false
        try {
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0)
                raf.write(ByteArray(WAV_HEADER_SIZE))
                val buffer = ByteArray(bufferSize)
                var total = 0L
                try {
                    while (recording) {
                        val read = record.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            raf.write(buffer, 0, read)
                            total += read
                        } else if (read < 0) {
                            failed = true
                            break
                        }
                    }
                } finally {
                    // تحديث الترويسة بالحجم الفعلي حتى عند حدوث خطأ
                    raf.seek(0)
                    raf.write(buildWavHeader(total))
                }
            }
        } catch (_: Exception) {
            failed = true
        }
        if (failed && recording) {
            recording = false
            onError?.invoke(appContext.getString(R.string.err_bt_write))
        }
    }

    private fun buildWavHeader(dataLength: Long): ByteArray {
        val byteRate = SAMPLE_RATE * 2 // مونو، 16 بت
        return ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((dataLength + 36).toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort())              // PCM
            putShort(1.toShort())              // قناة واحدة
            putInt(SAMPLE_RATE)
            putInt(byteRate)
            putShort(2.toShort())              // block align
            putShort(16.toShort())             // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataLength.toInt())
        }.array()
    }

    // ---------------------------------------------------------------- توجيه الصوت

    private fun checkPermissions() {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw RecorderException(appContext.getString(R.string.err_no_audio_permission))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw RecorderException(appContext.getString(R.string.err_no_bt_permission))
        }
    }

    private fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun findBluetoothInput(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { isBluetoothType(it.type) }

    /** يوجّه الصوت إلى البلوتوث ويُرجع جهاز الإدخال إن وُجد. */
    private fun routeToBluetooth(): AudioDeviceInfo? {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        routed = true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) routeModern() else routeLegacy()
    }

    /** أندرويد 12+: setCommunicationDevice يتطلب جهازاً من قائمة availableCommunicationDevices. */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun routeModern(): AudioDeviceInfo? {
        val device = audioManager.availableCommunicationDevices.firstOrNull { isBluetoothType(it.type) }
            ?: throw RecorderException(appContext.getString(R.string.err_bt_no_device))
        if (!audioManager.setCommunicationDevice(device)) {
            throw RecorderException(appContext.getString(R.string.err_bt_no_device))
        }
        return findBluetoothInput()
    }

    /** الإصدارات الأقدم: تشغيل SCO وانتظار الاتصال فعلياً بدل افتراض جاهزيته. */
    @Suppress("DEPRECATION")
    private fun routeLegacy(): AudioDeviceInfo? {
        val connected = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) connected.countDown()
            }
        }
        val sticky = ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            if (sticky?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                AudioManager.SCO_AUDIO_STATE_CONNECTED
            ) {
                connected.countDown()
            }
            if (!audioManager.isBluetoothScoAvailableOffCall) {
                throw RecorderException(appContext.getString(R.string.err_bt_no_device))
            }
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
            connected.await(SCO_WAIT_SECONDS, TimeUnit.SECONDS)
        } finally {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
        val input = findBluetoothInput()
        if (connected.count > 0 && input == null) {
            throw RecorderException(appContext.getString(R.string.err_bt_no_device))
        }
        return input
    }

    @Suppress("DEPRECATION")
    private fun resetRouting() {
        if (!routed) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
        } catch (_: Exception) {
        }
        try {
            audioManager.mode = previousMode
        } catch (_: Exception) {
        }
        routed = false
    }

    private fun cleanupAfterFailure(record: AudioRecord?) {
        recording = false
        try {
            record?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        resetRouting()
    }
}
