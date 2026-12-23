package com.github.kr328.clash.service

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.github.kr328.clash.common.Global

class StatusProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            METHOD_CURRENT_PROFILE -> {
                return if (serviceRunning)
                    Bundle().apply {
                        putString("name", currentProfile)
                    }
                else
                    null
            }
            METHOD_SERVICE_RUNNING -> Bundle().apply {
                putBoolean("running", serviceRunning)
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw IllegalArgumentException("Stub!")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        throw IllegalArgumentException("Stub!")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        throw IllegalArgumentException("Stub!")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw IllegalArgumentException("Stub!")
    }

    override fun getType(uri: Uri): String? {
        throw IllegalArgumentException("Stub!")
    }

    override fun onCreate(): Boolean {
        return true
    }

    companion object {
        const val METHOD_CURRENT_PROFILE = "currentProfile"
        const val METHOD_SERVICE_RUNNING = "serviceRunning"

        private const val CLASH_SERVICE_RUNNING_FILE = "service_running.lock"
        private const val VPN_INTENDED_FILE = "vpn_intended.lock"

        /**
         * Persisted user intent: the VPN should be running. Set when
         * the service is started, cleared only by an explicit stop
         * (app UI/tile/external stop, or system onRevoke). Unlike
         * [shouldStartClashOnBoot] it is NOT cleared by onDestroy, so
         * a LOW_MEMORY kill or a runtime failure leaves it set and
         * the recovery watchdog (app module) knows to restart.
         */
        var vpnIntended: Boolean
            get() = Global.application.filesDir.resolve(VPN_INTENDED_FILE).exists()
            set(value) {
                Global.application.filesDir.resolve(VPN_INTENDED_FILE).apply {
                    if (value)
                        createNewFile()
                    else
                        delete()
                }
            }

        var serviceRunning: Boolean = false
            set(value) {
                field = value

                shouldStartClashOnBoot = value
            }
        var shouldStartClashOnBoot: Boolean
            get() = Global.application.filesDir.resolve(CLASH_SERVICE_RUNNING_FILE).exists()
            set(value) {
                Global.application.filesDir.resolve(CLASH_SERVICE_RUNNING_FILE).apply {
                    if (value)
                        createNewFile()
                    else
                        delete()
                }
            }
        var currentProfile: String? = null
    }
}