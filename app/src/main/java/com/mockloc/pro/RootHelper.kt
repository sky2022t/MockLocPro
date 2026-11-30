package com.mockloc.pro

import java.io.DataOutputStream

object RootHelper {
    fun grantAllPermissions(packageName: String): Boolean {
        val cmds = listOf(
            "pm grant $packageName android.permission.ACCESS_FINE_LOCATION",
            "pm grant $packageName android.permission.ACCESS_COARSE_LOCATION",
            "pm grant $packageName android.permission.POST_NOTIFICATIONS",
            "appops set $packageName android:mock_location allow"
        )
        return runSuCommands(cmds)
    }

    fun revokeMockLocation(packageName: String): Boolean {
        return runSuCommands(listOf("appops set $packageName android:mock_location default"))
    }

    private fun runSuCommands(commands: List<String>): Boolean {
        return try {
            val process = Runtime.getRuntime().exec("su")
            DataOutputStream(process.outputStream).use { os ->
                for (cmd in commands) {
                    os.writeBytes("$cmd\n")
                }
                os.writeBytes("exit\n")
                os.flush()
            }
            process.waitFor() == 0
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
