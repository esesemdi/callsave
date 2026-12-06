package com.esesemdi.callsave

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/**
 * Runs quietly in the background as an accessibility service (that's what lets
 * Android allow microphone recording while another app, the Phone app, is in a call).
 *
 * It does not draw anything, read the screen or handle calls. It only watches the
 * phone's call state:
 *   idle -> in call      : start recording
 *   in call -> idle      : stop, then label the file from the call log
 */
class CallRecorderService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: CallRecorderService? = null
            private set

        /** True while a call is being recorded, for the app's status line. */
        val recordingNow = MutableStateFlow(false)

        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1
    }

    private val handler = Handler(Looper.getMainLooper())

    private var telephony: TelephonyManager? = null
    private var callback: TelephonyCallback? = null
    private var lastState = TelephonyManager.CALL_STATE_IDLE
    private var incoming = false

    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var currentSource = -1
    private var startTime = 0L
    private var peak = -1
    private var inForeground = false

    private val amplitudePoll = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            try {
                val amp = r.maxAmplitude
                if (amp > peak) peak = amp
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        createChannel()
        ensureListening()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not used: callsave doesn't look at the screen.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        stopRecording()
        callback?.let { cb -> try { telephony?.unregisterTelephonyCallback(cb) } catch (_: Exception) {} }
        callback = null
        instance = null
        super.onDestroy()
    }

    /** Starts listening for call state changes. Safe to call repeatedly. */
    fun ensureListening() {
        if (callback != null) return
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        val tm = getSystemService(TelephonyManager::class.java) ?: return
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                handleCallState(state)
            }
        }
        try {
            tm.registerTelephonyCallback(mainExecutor, cb)
            telephony = tm
            callback = cb
        } catch (_: Exception) {
        }
    }

    private fun handleCallState(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                if (lastState == TelephonyManager.CALL_STATE_IDLE) incoming = true
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (lastState == TelephonyManager.CALL_STATE_IDLE) incoming = false
                startRecording()
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                stopRecording()
                incoming = false
            }
        }
        lastState = state
    }

    private fun startRecording() {
        if (recorder != null) return
        if (!Prefs.autoRecord(this)) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

        startTime = System.currentTimeMillis()
        val file = File(RecordingStore.dir(this), "call_$startTime.m4a")
        showNotification()

        val chosen = Prefs.audioSource(this)
        val fallbacks = listOf(chosen, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC).distinct()
        for (source in fallbacks) {
            val r = tryStart(source, file)
            if (r != null) {
                recorder = r
                currentFile = file
                currentSource = source
                peak = 0
                recordingNow.value = true
                handler.postDelayed(amplitudePoll, 500)
                return
            }
        }
        // Nothing worked.
        file.delete()
        hideNotification()
    }

    private fun tryStart(source: Int, file: File): MediaRecorder? {
        val r = MediaRecorder(this)
        return try {
            r.setAudioSource(source)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(96000)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            r
        } catch (_: Exception) {
            try { r.release() } catch (_: Exception) {}
            file.delete()
            null
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        handler.removeCallbacks(amplitudePoll)
        try {
            val amp = r.maxAmplitude
            if (amp > peak) peak = amp
        } catch (_: Exception) {
        }
        var ok = true
        try { r.stop() } catch (_: Exception) { ok = false }
        try { r.release() } catch (_: Exception) {}
        recordingNow.value = false
        hideNotification()

        val file = currentFile ?: return
        currentFile = null
        if (!ok || !file.exists() || file.length() == 0L) {
            file.delete()
            RecordingStore.notifyChanged()
            return
        }

        val start = startTime
        val end = System.currentTimeMillis()
        val rec = Recording(
            file = file,
            start = start,
            durationMs = end - start,
            number = null,
            name = null,
            incoming = incoming,
            source = currentSource,
            peak = peak,
        )
        RecordingStore.writeMeta(rec)
        RecordingStore.notifyChanged()

        // The call log entry is written a moment after the call ends.
        handler.postDelayed({ Thread { labelFromCallLog(rec) }.start() }, 2500)
    }

    private fun labelFromCallLog(rec: Recording) {
        var number: String? = null
        var name: String? = null
        var incomingCall = rec.incoming
        if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            try {
                contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE),
                    "${CallLog.Calls.DATE} >= ?",
                    arrayOf((rec.start - 120_000L).toString()),
                    "${CallLog.Calls.DATE} DESC",
                )?.use { c ->
                    if (c.moveToFirst()) {
                        number = c.getString(0)
                        name = c.getString(1)
                        when (c.getInt(2)) {
                            CallLog.Calls.INCOMING_TYPE, CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> incomingCall = true
                            CallLog.Calls.OUTGOING_TYPE -> incomingCall = false
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        val num = number
        if (name.isNullOrBlank() && !num.isNullOrBlank() &&
            checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num))
                contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) name = c.getString(0)
                }
            } catch (_: Exception) {
            }
        }
        if (!rec.file.exists()) return
        RecordingStore.writeMeta(rec.copy(number = number, name = name, incoming = incomingCall))
        RecordingStore.notifyChanged()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Call recording", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun showNotification() {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Recording call")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        inForeground = try {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            true
        } catch (_: Exception) {
            try { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, n) } catch (_: Exception) {}
            false
        }
    }

    private fun hideNotification() {
        if (inForeground) {
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            inForeground = false
        }
        try { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) } catch (_: Exception) {}
    }
}
