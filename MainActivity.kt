package com.example.callrecorder

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.callrecorder.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {

    private enum class Pending { MONITOR, BLUETOOTH }

    private lateinit var binding: ActivityMainBinding
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private var player: MediaPlayer? = null
    private var pendingAction: Pending? = null

    private val adapter = RecordingsAdapter(
        onPlay = { togglePlayback(it) },
        onShare = { shareRecording(it) },
        onDelete = { confirmDelete(it) }
    )

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onPermissionResult()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.recordingsList.layoutManager = LinearLayoutManager(this)
        binding.recordingsList.adapter = adapter

        binding.btnMonitor.setOnClickListener {
            when (RecordingState.state.value) {
                RecState.MONITORING, RecState.RECORDING_CALL -> sendToService(CallRecordingService.ACTION_STOP)
                RecState.RECORDING_BLUETOOTH -> Unit
                else -> requestStart(Pending.MONITOR)
            }
        }
        binding.btnBluetooth.setOnClickListener {
            when (RecordingState.state.value) {
                RecState.RECORDING_BLUETOOTH -> sendToService(CallRecordingService.ACTION_STOP)
                RecState.MONITORING, RecState.RECORDING_CALL -> Unit
                else -> requestStart(Pending.BLUETOOTH)
            }
        }

        RecordingState.state.observe(this) { state ->
            render(state ?: RecState.IDLE)
            if (state == RecState.IDLE || state == RecState.MONITORING) loadRecordings()
        }
        RecordingState.message.observe(this) { message ->
            if (!message.isNullOrEmpty()) {
                Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
                RecordingState.consumeMessage()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadRecordings()
    }

    override fun onStop() {
        stopPlayback()
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ الواجهة

    private fun render(state: RecState) {
        val monitorActive = state == RecState.MONITORING || state == RecState.RECORDING_CALL
        val btActive = state == RecState.RECORDING_BLUETOOTH

        binding.btnMonitor.setText(if (monitorActive) R.string.btn_stop_monitoring else R.string.btn_start_monitoring)
        binding.btnMonitor.isEnabled = !btActive
        binding.btnBluetooth.setText(if (btActive) R.string.btn_stop_bt else R.string.btn_start_bt)
        binding.btnBluetooth.isEnabled = !monitorActive

        val (textRes, colorRes) = when (state) {
            RecState.IDLE -> R.string.status_idle to R.color.status_idle
            RecState.MONITORING -> R.string.status_monitoring to R.color.status_monitoring
            RecState.RECORDING_CALL -> R.string.status_recording_call to R.color.status_recording
            RecState.RECORDING_BLUETOOTH -> R.string.status_recording_bt to R.color.status_recording
        }
        binding.statusText.setText(textRes)
        binding.statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun showMessage(resId: Int) {
        Snackbar.make(binding.root, resId, Snackbar.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------ الموافقة والصلاحيات

    private fun requestStart(action: Pending) {
        ensureConsent { ensurePermissionsThenStart(action) }
    }

    private fun ensureConsent(onAccepted: () -> Unit) {
        val prefs = getSharedPreferences(CallRecordingService.PREFS, MODE_PRIVATE)
        if (prefs.getBoolean("consent_accepted", false)) {
            onAccepted()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.consent_title)
            .setMessage(R.string.consent_message)
            .setCancelable(false)
            .setPositiveButton(R.string.consent_accept) { _, _ ->
                prefs.edit().putBoolean("consent_accepted", true).apply()
                onAccepted()
            }
            .setNegativeButton(R.string.consent_decline, null)
            .show()
    }

    private fun requiredPermissions(action: Pending): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (action == Pending.MONITOR) add(Manifest.permission.READ_PHONE_STATE)
        if (action == Pending.BLUETOOTH && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun ensurePermissionsThenStart(action: Pending) {
        val missing = requiredPermissions(action).filter { !isGranted(it) }
        if (missing.isEmpty()) {
            startService(action)
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun onPermissionResult() {
        val action = pendingAction ?: return
        pendingAction = null
        // الإشعارات اختيارية: الخدمة تعمل حتى لو رُفضت
        val essentialMissing = requiredPermissions(action)
            .filter { it != Manifest.permission.POST_NOTIFICATIONS }
            .any { !isGranted(it) }
        if (essentialMissing) showPermissionDenied() else startService(action)
    }

    private fun showPermissionDenied() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.perm_denied_title)
            .setMessage(R.string.perm_denied_message)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                try {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                    )
                } catch (_: ActivityNotFoundException) {
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startService(action: Pending) {
        sendToService(
            if (action == Pending.MONITOR) CallRecordingService.ACTION_START_MONITOR
            else CallRecordingService.ACTION_START_BLUETOOTH
        )
    }

    private fun sendToService(action: String) {
        try {
            CallRecordingService.send(this, action)
        } catch (e: Exception) {
            showMessage(R.string.msg_start_failed)
        }
    }

    // ------------------------------------------------------------ قائمة التسجيلات

    private fun loadRecordings() {
        try {
            io.execute {
                val items = RecordingStorage.list(this).map { RecordingItem(it, durationOf(it)) }
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    adapter.submit(items)
                    binding.emptyText.visibility = if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun durationOf(file: File): Long {
        if (file.extension.equals("wav", ignoreCase = true)) {
            val dataBytes = (file.length() - BluetoothAudioRecorder.WAV_HEADER_SIZE).coerceAtLeast(0)
            return dataBytes * 1000 / (BluetoothAudioRecorder.SAMPLE_RATE * 2L)
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------ تشغيل / مشاركة / حذف

    private fun togglePlayback(item: RecordingItem) {
        val path = item.file.absolutePath
        val wasPlayingThis = player != null && adapter.isPlaying(path)
        stopPlayback()
        if (wasPlayingThis) return

        try {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            mp.setDataSource(path)
            mp.setOnCompletionListener { stopPlayback() }
            mp.setOnErrorListener { _, _, _ ->
                stopPlayback()
                showMessage(R.string.msg_play_failed)
                true
            }
            mp.prepare()
            mp.start()
            adapter.setPlaying(path)
        } catch (e: Exception) {
            stopPlayback()
            showMessage(R.string.msg_play_failed)
        }
    }

    private fun stopPlayback() {
        player?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            try {
                it.release()
            } catch (_: Exception) {
            }
        }
        player = null
        adapter.setPlaying(null)
    }

    private fun shareRecording(item: RecordingItem) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", item.file)
            val mime = if (item.file.extension.equals("wav", true)) "audio/x-wav" else "audio/mp4"
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.share_chooser)))
        } catch (e: Exception) {
            showMessage(R.string.msg_share_failed)
        }
    }

    private fun confirmDelete(item: RecordingItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(R.string.delete_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                if (adapter.isPlaying(item.file.absolutePath)) stopPlayback()
                if (item.file.delete()) loadRecordings() else showMessage(R.string.msg_delete_failed)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
