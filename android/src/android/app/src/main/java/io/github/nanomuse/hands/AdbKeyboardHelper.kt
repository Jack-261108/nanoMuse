package io.github.nanomuse.hands

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.ShizukuManager
import java.util.Base64

/**
 * 通过 Shizuku 临时切换到 ADB Keyboard。确认输入连接后发送定向广播，
 * 等待调用方核对写入结果，最后在用户没有另选键盘时恢复原输入法。
 */
object AdbKeyboardHelper {
    private const val TAG = "AdbKeyboardHelper"

    const val ADB_KEYBOARD_PACKAGE = "com.android.adbkeyboard"
    const val ADB_KEYBOARD_IME = "com.android.adbkeyboard/.AdbIME"
    const val DOWNLOAD_URL = "https://github.com/senzhk/ADBKeyBoard/releases"

    const val ACTION_CLEAR_TEXT = "ADB_CLEAR_TEXT"
    const val ACTION_INPUT_B64 = "ADB_INPUT_B64"
    const val EXTRA_B64_MSG = "msg"

    /**
     * Injectable shell process runner for unit tests. Defaults to ShizukuManager.runProcess.
     */
    var processRunner: (Array<String>) -> ShizukuManager.ProcessResult = { argv ->
        ShizukuManager.runProcess(argv)
    }

    /**
     * Injectable readiness check for unit tests. Defaults to ShizukuManager.isReady.
     */
    var isPrivilegedReady: () -> Boolean = {
        ShizukuManager.isReady()
    }

    /**
     * Injectable sleep runner for unit tests. Defaults to Thread.sleep.
     */
    var sleepRunner: (Long) -> Unit = { ms ->
        Thread.sleep(ms)
    }

    /**
     * Checks if ADBKeyBoard is installed on the device.
     */
    fun isInstalled(context: Context): Boolean {
        val listed = runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.inputMethodList?.any { it.packageName == ADB_KEYBOARD_PACKAGE }
        }.getOrNull()
        if (listed == true) return true
        return runCatching {
            context.packageManager.getPackageInfo(ADB_KEYBOARD_PACKAGE, 0)
        }.isSuccess
    }

    /**
     * True when privileged execution is ready and ADBKeyBoard is installed.
     */
    fun isAvailable(context: Context): Boolean =
        isPrivilegedReady() && isInstalled(context)

    /**
     * Guides the user on what is missing:
     * - Shizuku not ready: guide to Shizuku app / install page.
     * - ADBKeyBoard not installed: open download page.
     * - Installed: open IME settings.
     */
    fun guideSetup(context: Context) {
        if (!isPrivilegedReady()) {
            when (ShizukuManager.snapshot.value.state) {
                ShizukuManager.State.NOT_INSTALLED -> ShizukuManager.openInstallPage(context)
                ShizukuManager.State.NOT_RUNNING -> ShizukuManager.openShizukuApp(context)
                ShizukuManager.State.NEED_PERMISSION -> {
                    if (!ShizukuManager.requestPermission()) {
                        ShizukuManager.openShizukuApp(context)
                    }
                }
                ShizukuManager.State.READY -> Unit
            }
            return
        }
        if (!isInstalled(context)) {
            openDownloadPage(context)
            return
        }
        openInputMethodSettings(context)
    }

    fun openDownloadPage(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { AppLogger.warning(TAG, "Failed to open ADBKeyBoard download URL: ${it.message}") }
    }

    fun openInputMethodSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { AppLogger.warning(TAG, "Failed to open input method settings: ${it.message}") }
    }

    internal enum class Result { NOT_SENT, CONFIRMED, UNCHANGED, MASKED, UNVERIFIED }

    private fun currentIme(): String? {
        val result = processRunner(arrayOf("settings", "--user", "current", "get", "secure", "default_input_method"))
        return result.stdout.trim().takeIf { result.exitCode == 0 && it.indexOf('/') in 1 until it.lastIndex }
    }

    private fun isAdbIme(id: String?) = id == ADB_KEYBOARD_IME || id == "$ADB_KEYBOARD_PACKAGE/$ADB_KEYBOARD_PACKAGE.AdbIME"

    // 仅向本机输入法服务查询连接状态和编辑器所属应用，过滤掉提示文字等无关内容。
    private const val BINDING_QUERY = "dumpsys -t 1 activity service $ADB_KEYBOARD_IME | " +
        "grep -oE '^[[:space:]]*(mInputStarted|mStartedInputConnection|mInputConnection|packageName)=[^[:space:]]+'"

    private fun awaitBinding(expectedPackage: String, stillFocused: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + 1_500_000_000L
        repeat(10) { attempt ->
            if (attempt > 0) sleepRunner(100L)
            if (!stillFocused() || System.nanoTime() >= deadline) return false
            val state = processRunner(arrayOf("sh", "-c", BINDING_QUERY))
            if (state.exitCode != 0) return@repeat
            val fields = state.stdout.lineSequence().map { it.trim().substringBefore(' ') }.toList()
            if (fields.singleOrNull { it.startsWith("packageName=") } != "packageName=$expectedPackage") return@repeat
            // 与 InputMethodService.getCurrentInputConnection() 一致，系统也可能沿用绑定时的连接。
            val connected = fields.any {
                (it.startsWith("mStartedInputConnection=") || it.startsWith("mInputConnection=")) &&
                    it.substringAfter('=').let { value -> value.isNotEmpty() && value != "null" }
            }
            if ("mInputStarted=true" !in fields || !connected) return@repeat
            if (isAdbIme(currentIme())) return true
        }
        return false
    }

    private fun restoreIme(original: String) {
        val interrupted = Thread.interrupted()
        try {
            // 用户主动切换了键盘时保留其选择。查询失败时仍尝试恢复。
            val selected = runCatching { currentIme() }.getOrNull()
            if (selected != null && !isAdbIme(selected)) return
            if (processRunner(arrayOf("ime", "set", original)).exitCode != 0) {
                AppLogger.warning(TAG, "Failed to restore previous IME")
            }
        } catch (e: Exception) {
            AppLogger.warning(TAG, "IME restore failed (${e.javaClass.simpleName})")
            if (e is InterruptedException) Thread.currentThread().interrupt()
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** 广播退出码只表示命令执行情况。恢复输入法前，由调用方核对原输入框。 */
    internal fun typeText(
        text: String,
        expectedPackage: String?,
        stillFocused: () -> Boolean,
        readBack: () -> Result,
    ): Result {
        fun skip(reason: String): Result {
            AppLogger.info(TAG, "ADB Keyboard skipped ($reason)")
            return Result.NOT_SENT
        }
        if (!isPrivilegedReady()) return skip("Shizuku unavailable")
        if (expectedPackage.isNullOrBlank()) return skip("unknown editor app")
        var restore: String? = null
        var dispatched = false
        try {
            val original = currentIme() ?: return skip("unknown original IME")
            if (!isAdbIme(original)) {
                if (!stillFocused()) return skip("focus lost")
                if (processRunner(arrayOf("ime", "enable", ADB_KEYBOARD_IME)).exitCode != 0) return skip("enable failed")
                if (!stillFocused()) return skip("focus lost")
                restore = original
                if (processRunner(arrayOf("ime", "set", ADB_KEYBOARD_IME)).exitCode != 0) return skip("switch failed")
            }
            if (!awaitBinding(expectedPackage, stillFocused)) return skip("input connection unavailable")
            if (!stillFocused()) return skip("focus lost")
            val clear = processRunner(arrayOf("am", "broadcast", "-a", ACTION_CLEAR_TEXT, "--user", "current", "-p", ADB_KEYBOARD_PACKAGE))
            if (clear.exitCode != 0) return skip("clear failed")
            val b64 = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
            if (!isAdbIme(currentIme())) {
                AppLogger.info(TAG, "ADB Keyboard stopped (keyboard changed)")
                return Result.UNVERIFIED
            }
            if (!stillFocused()) return skip("focus lost")
            dispatched = true
            val input = processRunner(arrayOf(
                "am", "broadcast", "-a", ACTION_INPUT_B64, "--es", EXTRA_B64_MSG, b64,
                "--user", "current", "-p", ADB_KEYBOARD_PACKAGE,
            ))
            if (input.exitCode != 0) AppLogger.warning(TAG, "ADB Keyboard broadcast exit=${input.exitCode}")
            val result = readBack()
            return if (input.exitCode != 0 && result != Result.CONFIRMED) Result.UNVERIFIED else result
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            AppLogger.warning(TAG, "ADB Keyboard failed (${e.javaClass.simpleName})")
            return if (dispatched) Result.UNVERIFIED else Result.NOT_SENT
        } finally {
            restore?.let(::restoreIme)
        }
    }
}
