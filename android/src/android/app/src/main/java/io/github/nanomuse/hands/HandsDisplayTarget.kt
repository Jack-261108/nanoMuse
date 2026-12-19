package io.github.nanomuse.hands

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.view.Display
import com.openminis.app.accessibility.MinisAccessibilityService

/**
 * The screen the hands operate: the phone's main display, through the accessibility service.
 */
interface HandsDisplayTarget {
    val displayId: Int
    val width: Int
    val height: Int

    fun openApp(packageName: String): Int
    fun restartApp(packageName: String): Int = openApp(packageName)
    fun pressBack(): Boolean
    fun pressHome(): Boolean
    fun foregroundPackage(svc: MinisAccessibilityService): String?
}

/**
 * 主屏操作目标，依赖 MinisAccessibilityService。
 */
class MainDisplayTarget(
    private val context: Context,
    private val svc: MinisAccessibilityService,
    override val width: Int,
    override val height: Int,
) : HandsDisplayTarget {
    override val displayId: Int = Display.DEFAULT_DISPLAY

    override fun openApp(packageName: String): Int {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return 2
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching {
            context.startActivity(intent)
            0
        }.getOrDefault(3)
    }

    override fun pressBack(): Boolean =
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    override fun pressHome(): Boolean =
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    override fun foregroundPackage(svc: MinisAccessibilityService): String? =
        svc.foregroundPackage().first
            ?: ScreenWords.rootsOn(svc, Display.DEFAULT_DISPLAY).firstNotNullOfOrNull { it.packageName?.toString() }
}
