package com.trulysuite.phone

import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askForRole(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        askForRole(intent)
    }

    /**
     * Opened by Truly Suite Voicemail to become the default phone app (the
     * user asked, 2026-10-21: Voicemail recommends it, one tap): an app may
     * only ask for its own role, so Voicemail opens the Phone with
     * "truly.requestRole" = "dialer" and the Phone shows Android's own
     * question.
     */
    private fun askForRole(intent: Intent?) {
        if (intent?.getStringExtra(REQUEST_ROLE) != "dialer") return
        intent.removeExtra(REQUEST_ROLE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = getSystemService(RoleManager::class.java) ?: return
            if (roles.isRoleAvailable(RoleManager.ROLE_DIALER) && !roles.isRoleHeld(RoleManager.ROLE_DIALER)) {
                @Suppress("DEPRECATION")
                startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_DIALER), 7302)
            }
        } else {
            startActivity(
                Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName),
            )
        }
    }

    companion object {
        const val REQUEST_ROLE = "truly.requestRole"
    }
}
