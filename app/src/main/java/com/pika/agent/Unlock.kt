package com.pika.agent

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import kotlinx.coroutines.delay

class UnlockActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    Log.d(TAG, "Keyguard dismissed")
                    finish()
                }

                override fun onDismissCancelled() {
                    Log.d(TAG, "Keyguard dismiss cancelled")
                    finish()
                }

                override fun onDismissError() {
                    Log.e(TAG, "Keyguard dismiss error")
                    finish()
                }
            })
        } else {
            finish()
        }
    }

    companion object {
        private const val TAG = "UnlockActivity"
    }
}

object UnlockManager {
    private const val TAG = "UnlockManager"

    fun wakeScreen(context: Context) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "pika:unlock_wakelock"
        )
        wakeLock.acquire(5000L)
    }

    fun verifyPassphrase(storage: PikaStorage, spokenText: String): Boolean {
        val expected = storage.unlockPassphrase.trim().lowercase()
        if (expected.isEmpty()) return true
        return spokenText.trim().lowercase().contains(expected)
    }

    suspend fun attemptUnlock(
        context: Context,
        storage: PikaStorage,
        spokenPassphrase: String?
    ): String {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        wakeScreen(context)

        if (!km.isKeyguardLocked) {
            return "Screen is already unlocked."
        }

        if (storage.unlockPassphrase.isNotBlank()) {
            if (spokenPassphrase.isNullOrBlank() || !verifyPassphrase(storage, spokenPassphrase)) {
                storage.logAction("UNLOCK", "Passphrase check failed", blocked = true)
                return "Passphrase did not match. Unlock cancelled."
            }
        }

        val intent = Intent(context, UnlockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        context.startActivity(intent)
        delay(600L)

        if (!km.isKeyguardLocked) {
            storage.logAction("UNLOCK", "Keyguard dismissed via Activity")
            return "Unlocked."
        }

        // Fallback: accessibility swipe-up gesture
        val a11y = AgentAccessibilityService.instance
        if (a11y == null) {
            storage.logAction("UNLOCK", "Accessibility unavailable for swipe fallback", blocked = true)
            return "Please enable Pika Screen Control accessibility to unlock."
        }

        a11y.swipeUpUnlock()
        delay(500L)

        // PIN is read from EncryptedSharedPreferences and typed locally ONLY.
        val pin = storage.unlockPin
        if (km.isKeyguardLocked && pin.isNotEmpty()) {
            a11y.typeText(pin, sensitive = true)
            delay(400L)
        }

        storage.logAction("UNLOCK", "Unlock sequence completed (locked=${km.isKeyguardLocked})")
        return if (!km.isKeyguardLocked) "Unlocked." else "Tried to unlock; please check your lock screen."
    }
}
