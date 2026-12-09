package com.mike.camara

import android.content.pm.PackageManager
import android.os.Process
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

object ShizukuHalBooster {

    data class BoostStatus(
        val connected: Boolean,
        val halUnlocked: Boolean,
        val message: String
    )

    fun isAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPermission(): Boolean {
        if (!isAvailable()) return false
        return try {
            if (Shizuku.isPreV11()) false
            else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPermission(requestCode: Int = 7400) {
        try {
            if (isAvailable() && !hasPermission()) {
                Shizuku.requestPermission(requestCode)
            }
        } catch (_: Throwable) {
        }
    }

    fun applyDimensity7400Boost(unlockLimits: Boolean): BoostStatus {
        if (!hasPermission()) {
            return BoostStatus(
                connected = isAvailable(),
                halUnlocked = false,
                message = "Camera2 API activo (Autoriza Shizuku para HAL Boost)"
            )
        }

        return try {
            val myPid = Process.myPid()
            val halPriorityCmd =
                "for p in \$(pidof camerahalserver) \$(pidof android.hardware.camera.provider@2.6-service-mediatek) \$(pidof vendor.mediatek.hardware.camera.isphal@1.0-service); do renice -n -14 -p \$p 2>/dev/null; done"
            val cmd = buildString {
                append("renice -n -16 -p ")
                append(myPid)
                append("; ")
                append(halPriorityCmd)
                if (unlockLimits) {
                    append("; setprop debug.camera.force_zsl 1 2>/dev/null")
                    append("; setprop vendor.camera.eis.enable 1 2>/dev/null")
                    append("; setprop vendor.camera.3dnr.enable 1 2>/dev/null")
                    append("; setprop vendor.camera.mfnr.enable 1 2>/dev/null")
                }
            }
            execShell(cmd)
            BoostStatus(
                connected = true,
                halUnlocked = unlockLimits,
                message = if (unlockLimits)
                    "Shizuku HAL+ • 3DNR & Cortex-A78"
                else
                    "Shizuku conectado • Modo Stock"
            )
        } catch (_: Throwable) {
            BoostStatus(
                connected = true,
                halUnlocked = false,
                message = "Shizuku activo (Modo seguro)"
            )
        }
    }

    private fun execShell(command: String): String {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        method.isAccessible = true
        val process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as java.lang.Process
        val reader = BufferedReader(InputStreamReader(process.inputStream))
        val output = reader.readText()
        process.waitFor()
        return output
    }
}
