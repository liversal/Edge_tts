package com.liversal.edgettsmp3

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.R

/**
 * Assistant de configuration des permissions totalement transparent (sans UI visible).
 * Vérifie dans l'ordre les trois autorisations manquantes :
 * 1. Notifications (POST_NOTIFICATIONS sur Android 13+)
 * 2. Accès à tous les fichiers (MANAGE_EXTERNAL_STORAGE sur Android 11+ ou WRITE_EXTERNAL_STORAGE sur Android 8-10)
 * 3. Exclusion de l'optimisation de batterie (ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
 *
 * Ouvre uniquement les boîtes de dialogue système nécessaires, affiche un bref Toast
 * de confirmation puis appelle immédiatement finish().
 */
class PermissionsActivity : Activity() {

    private var currentStep = STEP_NOTIFICATIONS
    private var waitingForSystemResult = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            currentStep = savedInstanceState.getInt(STATE_STEP, STEP_NOTIFICATIONS)
            waitingForSystemResult = savedInstanceState.getBoolean(STATE_WAITING, false)
        }
        if (!waitingForSystemResult) {
            proceedToNextStep()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_STEP, currentStep)
        outState.putBoolean(STATE_WAITING, waitingForSystemResult)
    }

    private fun proceedToNextStep() {
        while (currentStep < STEP_DONE) {
            when (currentStep) {
                STEP_NOTIFICATIONS -> {
                    if (isNotificationsGranted()) {
                        currentStep = STEP_STORAGE
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        waitingForSystemResult = true
                        requestPermissions(
                            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                            REQ_NOTIFICATIONS
                        )
                        return
                    } else {
                        currentStep = STEP_STORAGE
                    }
                }

                STEP_STORAGE -> {
                    if (isStorageGranted()) {
                        currentStep = STEP_BATTERY
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        waitingForSystemResult = true
                        launchAllFilesAccessSettings()
                        return
                    } else {
                        waitingForSystemResult = true
                        requestPermissions(
                            arrayOf(
                                Manifest.permission.WRITE_EXTERNAL_STORAGE,
                                Manifest.permission.READ_EXTERNAL_STORAGE
                            ),
                            REQ_LEGACY_STORAGE
                        )
                        return
                    }
                }

                STEP_BATTERY -> {
                    if (isBatteryOptimizationIgnored()) {
                        currentStep = STEP_DONE
                    } else {
                        waitingForSystemResult = true
                        launchBatteryOptimizationRequest()
                        return
                    }
                }
            }
        }

        completeAndFinish()
    }

    @Suppress("DEPRECATION")
    private fun launchAllFilesAccessSettings() {
        val packageUri = Uri.parse("package:$packageName")
        val appIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
        try {
            startActivityForResult(appIntent, REQ_MANAGE_STORAGE)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                    REQ_MANAGE_STORAGE
                )
            } catch (_: ActivityNotFoundException) {
                waitingForSystemResult = false
                currentStep = STEP_BATTERY
                proceedToNextStep()
            }
        }
    }

    @SuppressLint("BatteryLife")
    @Suppress("DEPRECATION")
    private fun launchBatteryOptimizationRequest() {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        try {
            startActivityForResult(intent, REQ_BATTERY_OPTIMIZATION)
        } catch (_: ActivityNotFoundException) {
            waitingForSystemResult = false
            currentStep = STEP_DONE
            completeAndFinish()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        waitingForSystemResult = false
        when (requestCode) {
            REQ_NOTIFICATIONS -> currentStep = STEP_STORAGE
            REQ_LEGACY_STORAGE -> currentStep = STEP_BATTERY
        }
        proceedToNextStep()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        waitingForSystemResult = false
        when (requestCode) {
            REQ_MANAGE_STORAGE -> currentStep = STEP_BATTERY
            REQ_BATTERY_OPTIMIZATION -> currentStep = STEP_DONE
        }
        proceedToNextStep()
    }

    private fun isNotificationsGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun isStorageGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isBatteryOptimizationIgnored(): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun completeAndFinish() {
        val missing = mutableListOf<String>()
        if (!isNotificationsGranted()) {
            missing.add(getString(R.string.perm_label_notifications))
        }
        if (!isStorageGranted()) {
            missing.add(getString(R.string.perm_label_storage))
        }
        if (!isBatteryOptimizationIgnored()) {
            missing.add(getString(R.string.perm_label_battery))
        }

        val message = if (missing.isEmpty()) {
            getString(R.string.toast_permissions_all_granted)
        } else {
            getString(R.string.toast_permissions_missing, missing.joinToString(", "))
        }
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val ACTION_SETUP = "com.liversal.edgettsmp3.ACTION_SETUP"

        private const val STEP_NOTIFICATIONS = 0
        private const val STEP_STORAGE = 1
        private const val STEP_BATTERY = 2
        private const val STEP_DONE = 3

        private const val REQ_NOTIFICATIONS = 101
        private const val REQ_LEGACY_STORAGE = 102
        private const val REQ_MANAGE_STORAGE = 103
        private const val REQ_BATTERY_OPTIMIZATION = 104

        private const val STATE_STEP = "state_step"
        private const val STATE_WAITING = "state_waiting"
    }
}
