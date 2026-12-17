package com.example.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Monitors incoming & active phone calls (while explicitly ignoring incoming messages/SMS).
 * Uses TelephonyCallback/PhoneStateListener when READ_PHONE_STATE is granted, plus AudioManager
 * mode polling (MODE_RINGTONE / MODE_IN_CALL) as a zero-permission fallback.
 */
class CallAndInterruptMonitor(
    context: Context,
    private val onCallStarted: () -> Unit,
    private val onCallEnded: () -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val telephonyManager = appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _isCallActive = MutableStateFlow(false)
    val isCallActive: StateFlow<Boolean> = _isCallActive.asStateFlow()

    private var registeredTelephony = false
    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null
    private var audioPollJob: Job? = null

    fun start() {
        registerTelephonyIfPermitted()
        startAudioModeFallbackWatcher()
    }

    fun refreshPermissions() {
        if (!registeredTelephony) {
            registerTelephonyIfPermitted()
        }
    }

    private fun registerTelephonyIfPermitted() {
        val tm = telephonyManager ?: return
        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm || registeredTelephony) return

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleTelephonyState(state)
                    }
                }
                tm.registerTelephonyCallback(appContext.mainExecutor, cb)
                telephonyCallback = cb
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleTelephonyState(state)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyPhoneListener = listener
            }
            registeredTelephony = true
        }
    }

    private fun startAudioModeFallbackWatcher() {
        audioPollJob?.cancel()
        audioPollJob = scope.launch {
            while (isActive) {
                if (!registeredTelephony) {
                    val mode = audioManager.mode
                    val callBusy = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL
                    updateCallState(callBusy)
                }
                delay(450L)
            }
        }
    }

    private fun handleTelephonyState(state: Int) {
        val busy = state == TelephonyManager.CALL_STATE_RINGING ||
            state == TelephonyManager.CALL_STATE_OFFHOOK
        updateCallState(busy)
    }

    private fun updateCallState(callBusy: Boolean) {
        val wasBusy = _isCallActive.value
        if (callBusy == wasBusy) return
        _isCallActive.value = callBusy
        if (callBusy) {
            onCallStarted()
        } else {
            onCallEnded()
        }
    }

    fun stop() {
        audioPollJob?.cancel()
        audioPollJob = null
        val tm = telephonyManager
        if (tm != null && registeredTelephony) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (telephonyCallback as? TelephonyCallback)?.let { tm.unregisterTelephonyCallback(it) }
                } else {
                    @Suppress("DEPRECATION")
                    legacyPhoneListener?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
                }
            }
        }
        registeredTelephony = false
        scope.cancel()
    }
}
