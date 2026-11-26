/* BiBi app identities, in connection preference order. */
package com.kingzcheung.xime.bibi

import android.content.Context
import android.widget.Toast
import com.kingzcheung.xime.R

internal enum class BiBiHost(val packageName: String) {
    PRO("com.brycewg.asrkb.pro"),
    OSS("com.brycewg.asrkb");

    val bridgePermission: String get() = "$packageName.permission.IME_BRIDGE"

    companion object {
        fun openApp(context: Context) {
            val launch = entries.firstNotNullOfOrNull { context.packageManager.getLaunchIntentForPackage(it.packageName) }
            if (launch == null) {
                Toast.makeText(context, R.string.bibi_not_installed, Toast.LENGTH_SHORT).show()
                return
            }
            context.startActivity(launch)
        }
    }
}
