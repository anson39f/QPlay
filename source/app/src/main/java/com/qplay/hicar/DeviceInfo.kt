package com.qplay.hicar

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate

/** 从系统读车机的蓝牙地址属性和屏幕参数。 */
internal object DeviceInfo {

    /**
     * 读车机蓝牙地址，依次尝试：
     * 1. 系统设置里的 [BluetoothAddressPolicy.SECURE_SETTING_KEY]（部分车机/ROM 把真实地址存在这里，普通应用可读）；
     * 2. 系统属性 [BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS]（德赛西威等车机写在 persist.* 里）。
     * 都读不到返回 null，由调用方退回手填地址。系统属性的读取接口没有公开，只能反射；安卓 9 起受限，但这类调用属于
     * 允许调用、系统只记一行警告的一类，将来被拦也只影响这里。
     */
    @SuppressLint("PrivateApi")
    fun systemBluetoothAddress(context: Context? = null): String? {
        val fromSettings = context?.let {
            try {
                Settings.Secure.getString(it.contentResolver, BluetoothAddressPolicy.SECURE_SETTING_KEY)
            } catch (e: RuntimeException) {
                null
            } catch (e: SecurityException) {
                null
            }
        }
        val fromProperties = try {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS.map { get.invoke(null, it) as? String }
        } catch (e: ReflectiveOperationException) {
            emptyList()
        } catch (e: RuntimeException) {
            emptyList()
        }
        val resolved = BluetoothAddressPolicy.firstValid(listOf(fromSettings) + fromProperties)
        android.util.Log.i(
            "OpenHC-DeviceInfo",
            "蓝牙地址：Secure=${fromSettings ?: "null"} 属性=${fromProperties.joinToString(",") { it ?: "null" }} → ${resolved ?: "null"}",
        )
        return resolved
    }

    /** 默认屏幕（车机主屏）的实际像素、DPI 和按刷新率算出的帧率。 */
    fun screen(context: Context): ScreenSpec {
        val display = if (android.os.Build.VERSION.SDK_INT >= 17) {
            (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        } else {
            // DisplayManager 是 API 17 才有的类；Android 4.1 上从 WindowManager 取默认屏
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)?.defaultDisplay
        }
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 在安卓 12 被标为过时（新接口要界面 Context），但仍然返回整块屏幕的实际像素，
            // 应用 Context 上也能用。
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = context.resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, DisplayRefreshRate.declaredFps(context))
    }
}
