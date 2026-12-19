package io.github.nanomuse.hands

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityNodeInfo
import com.openminis.app.R
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.offload.ShizukuManager
import io.github.nanomuse.guard.RiskDecision
import io.github.nanomuse.guard.RiskGate
import io.github.nanomuse.guard.RiskRequest
import io.github.nanomuse.guard.SafetyLevel
import io.github.nanomuse.guard.SafetyLevels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify

class HandsInputStopTest {
    private val context = mock(Context::class.java)
    private val op = HandsOperator(context)
    private val svc = mock(MinisAccessibilityService::class.java)
    private val node = mock(AccessibilityNodeInfo::class.java)
    private val action = HandsAction.InputText("hello", "search")

    private fun focusedField() {
        `when`(svc.rootInActiveWindow).thenReturn(node)
        `when`(node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(node)
    }

    private val originalIme = "com.example.keyboard/.Ime"

    private fun withKeyboard(allowSetText: Boolean = false, test: (List<List<String>>) -> Unit) {
        val packages = mock(PackageManager::class.java)
        `when`(context.packageName).thenReturn("io.github.nanomuse.app")
        `when`(context.packageManager).thenReturn(packages)
        @Suppress("DEPRECATION")
        `when`(packages.getPackageInfo(AdbKeyboardHelper.ADB_KEYBOARD_PACKAGE, 0)).thenReturn(PackageInfo())
        val previousRunner = AdbKeyboardHelper.processRunner
        val previousReady = AdbKeyboardHelper.isPrivilegedReady
        val previousSleep = AdbKeyboardHelper.sleepRunner
        val commands = mutableListOf<List<String>>()
        try {
            AdbKeyboardHelper.isPrivilegedReady = { true }
            var selected = originalIme
            var probes = 0
            `when`(node.packageName).thenReturn("example.editor")
            AdbKeyboardHelper.processRunner = { argv ->
                commands += argv.toList()
                if (argv.first() == "ime" && argv[1] == "set") selected = argv[2]
                val output = when (argv.first()) {
                    "settings" -> selected
                    "sh" -> if (++probes == 1) "mInputStarted=false" else "mInputStarted=true\nmStartedInputConnection=active\npackageName=example.editor"
                    else -> ""
                }
                ShizukuManager.ProcessResult(0, output, "")
            }
            AdbKeyboardHelper.sleepRunner = {}
            test(commands)
            if (!allowSetText) verify(svc, never()).setNodeText(node, action.text)
            verify(node, never()).performAction(anyInt())
            verify(context, never()).getSystemService(Context.CLIPBOARD_SERVICE)
        } finally {
            AdbKeyboardHelper.processRunner = previousRunner
            AdbKeyboardHelper.isPrivilegedReady = previousReady
            AdbKeyboardHelper.sleepRunner = previousSleep
            Thread.interrupted()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test(timeout = 10_000)
    fun `approval scopes match across runs and distinguish tap labels and Enter fields`() {
        `when`(context.packageName).thenReturn("io.github.nanomuse.app")
        `when`(context.getString(R.string.nm_hands_this_phone)).thenReturn("This phone")
        `when`(context.getString(R.string.nm_hands_approval_here, "Send")).thenReturn("Allow Send?")
        `when`(context.getString(R.string.nm_hands_approval_here, "Enter")).thenReturn("Allow Enter?")
        `when`(context.getString(R.string.nm_hands_status_working)).thenReturn("Working")
        `when`(context.getString(R.string.nm_hands_fx_enter)).thenReturn("Enter")
        `when`(svc.foregroundPackage()).thenReturn(null to null)
        val requests = mutableListOf<RiskRequest>()
        val previous = RiskGate.backgroundNotifier
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            RiskGate.backgroundNotifier = { request ->
                requests += request
                RiskGate.decide(request.id, RiskDecision.DENY)
                false
            }
            fun tap(label: String): String {
                val target = MainDisplayTarget(context, svc, 100, 100)
                HandsOperator(context).approveTap(svc, "chat", label, "Send", target, "tap", 10, 20)
                return checkNotNull(requests.last().declineScope)
            }
            fun enter(hint: String): String {
                `when`(node.hintText).thenReturn(hint)
                op.approveEnter(svc, "chat", MainDisplayTarget(context, svc, 100, 100), node)
                return checkNotNull(requests.last().declineScope)
            }
            val send = tap("Send")
            assertEquals(send, tap("Send"))
            assertTrue(send != tap("Submit"))
            val reply = enter("Reply")
            assertEquals(reply, enter("Reply"))
            assertTrue(reply != enter("Write a message"))
            assertTrue(reply != send)
            assertEquals(6, requests.size)
        } finally {
            RiskGate.backgroundNotifier = previous
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `no focused field leaves the global keyboard alone`() = withKeyboard { commands ->
        assertTrue(checkNotNull(op.typeText(svc, action)).feedback.contains("no text field"))
        assertTrue(commands.isEmpty())
    }

    @Test
    fun `a late focused node still uses ADB keyboard and waits for the input to appear`() = withKeyboard { commands ->
        `when`(svc.rootInActiveWindow).thenReturn(node)
        `when`(node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(null, node)
        `when`(node.refresh()).thenReturn(true)
        var reads = 0
        `when`(node.text).thenAnswer {
            if (commands.any { it.contains(AdbKeyboardHelper.ACTION_INPUT_B64) } && ++reads >= 3) action.text else ""
        }
        val result = checkNotNull(op.typeText(svc, action)).feedback
        assertTrue(result, result.contains("ADB Keyboard"))
        assertTrue(result, !result.contains(action.text))
        assertEquals(3, reads)
        assertEquals(1, commands.count { it.contains(AdbKeyboardHelper.ACTION_INPUT_B64) })
    }

    @Test
    fun `a successful broadcast that leaves the field empty falls back to replacement once`() = withKeyboard(allowSetText = true) { commands ->
        focusedField()
        `when`(node.refresh()).thenReturn(true)
        var value = ""
        `when`(node.text).thenAnswer { value }
        `when`(svc.setNodeText(node, action.text)).thenAnswer { value = action.text; true }
        val result = checkNotNull(op.typeText(svc, action)).feedback
        assertEquals("Text entered via ACTION_SET_TEXT.", result)
        assertEquals(1, commands.count { it.contains(AdbKeyboardHelper.ACTION_INPUT_B64) })
        verify(svc).setNodeText(node, action.text)
    }

    @Test
    fun `unreadable input does not confirm stale text or send a duplicate`() = withKeyboard { commands ->
        focusedField()
        `when`(node.refresh()).thenReturn(false)
        `when`(node.text).thenReturn(action.text)
        val result = checkNotNull(op.typeText(svc, action))
        assertTrue(!result.confirmed)
        assertTrue(result.feedback, result.feedback.contains("unverified"))
        assertTrue(result.feedback, !result.feedback.contains(action.text))
        assertEquals(1, commands.count { it.contains(AdbKeyboardHelper.ACTION_INPUT_B64) })
    }

    @Test
    fun `transient loss of the original field while binding still uses the keyboard`() = withKeyboard { commands ->
        focusedField()
        var missed = false
        `when`(node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenAnswer {
            if (!missed && commands.any { it.first() == "sh" }) { missed = true; null } else node
        }
        `when`(node.refresh()).thenReturn(true)
        `when`(node.text).thenAnswer { if (commands.any { it.contains("ADB_INPUT_B64") }) action.text else "" }
        assertEquals(HandsOperator.TextEntry("Text entered via ADB Keyboard.", true), op.typeText(svc, action))
        assertTrue(missed)
        assertEquals(1, commands.count { it.contains("ADB_INPUT_B64") })
    }

    @Test
    fun `a different focused node cancels without replacing its contents`() = withKeyboard { commands ->
        focusedField()
        val other = mock(AccessibilityNodeInfo::class.java)
        `when`(other.packageName).thenReturn("example.editor")
        `when`(node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenAnswer {
            if (commands.any { it.first() == "sh" }) other else node
        }
        assertTrue(checkNotNull(op.typeText(svc, action)).feedback.contains("focused field changed"))
        assertTrue(commands.none { it.first() == "am" })
        verify(svc, never()).setNodeText(other, action.text)
    }

    @Test
    fun `partial text never triggers replacement or paste`() = withKeyboard { commands ->
        focusedField()
        `when`(node.refresh()).thenReturn(true)
        `when`(node.text).thenAnswer { if (commands.any { it.contains("ADB_INPUT_B64") }) "hel" else "" }
        assertTrue(checkNotNull(op.typeText(svc, action)).feedback.contains("unverified"))
        assertEquals(1, commands.count { it.contains("ADB_INPUT_B64") })
    }

    @Test
    fun `the original IME can expose a late write during restoration`() = withKeyboard { commands ->
        focusedField()
        `when`(node.refresh()).thenReturn(true)
        `when`(node.text).thenAnswer { if (commands.any { it.contains(originalIme) }) action.text else "" }
        assertEquals(HandsOperator.TextEntry("Text entered via ADB Keyboard.", true), op.typeText(svc, action))
        assertEquals(1, commands.count { it.contains("ADB_INPUT_B64") })
    }

    @Test
    fun `unavailable Shizuku uses accessibility without a keyboard command`() = withKeyboard(allowSetText = true) { commands ->
        focusedField()
        AdbKeyboardHelper.isPrivilegedReady = { false }
        `when`(svc.setNodeText(node, action.text)).thenReturn(true)
        `when`(node.refresh()).thenReturn(true)
        `when`(node.text).thenReturn("", action.text)
        assertEquals(HandsOperator.TextEntry("Text entered via ACTION_SET_TEXT.", true), op.typeText(svc, action))
        verify(svc).setNodeText(node, action.text)
        assertTrue(commands.isEmpty())
    }

    @Test
    fun `password and payment fields never use the keyboard without approval`() = withKeyboard { commands ->
        focusedField()
        `when`(node.isPassword).thenReturn(true)
        assertNull(op.typeText(svc, action))
        `when`(node.isPassword).thenReturn(false)
        `when`(node.hintText).thenReturn("Card number")
        assertNull(op.typeText(svc, action))
        assertTrue(commands.isEmpty())
    }

    @Test
    fun `a field becoming a password during the switch cancels both broadcasts`() = withKeyboard { commands ->
        focusedField()
        `when`(node.isPassword).thenAnswer { commands.any { it.first() == "sh" } }
        assertTrue(checkNotNull(op.typeText(svc, action)).feedback.contains("focused field changed"))
        assertTrue(commands.none { it.first() == "am" })
        assertEquals(listOf("ime", "set", originalIme), commands.last())
    }

    @Test
    fun `stop after the text broadcast restores the IME and prevents fallback`() = withKeyboard { commands ->
        focusedField()
        val runner = AdbKeyboardHelper.processRunner
        AdbKeyboardHelper.processRunner = { argv ->
            runner(argv).also { if ("ADB_INPUT_B64" in argv) op.requestStop() }
        }
        assertThrows(InterruptedException::class.java) { op.typeText(svc, action) }
        assertEquals(1, commands.count { it.contains("ADB_INPUT_B64") })
        assertEquals(listOf("ime", "set", originalIme), commands.last())
    }

    @Test
    fun `unattended protected input stops before switching the keyboard`() = withKeyboard { commands ->
        focusedField()
        `when`(node.packageName).thenReturn("com.android.settings")
        @Suppress("UNCHECKED_CAST")
        val level = SafetyLevels::class.java.getDeclaredField("selected").apply { isAccessible = true }
            .get(SafetyLevels) as MutableStateFlow<SafetyLevel>
        val previous = level.value
        try {
            level.value = SafetyLevel.UNATTENDED
            val error = assertThrows(HandsOperator.ManualStep::class.java) { op.typeText(svc, action) }
            assertEquals(SafetyLevels.NEEDS_PERMISSION, error.instruction)
            assertTrue(commands.isEmpty())
        } finally {
            level.value = previous
        }
    }

    @Test
    fun `losing focus during the IME switch prevents clear and type and restores IME`() = withKeyboard { commands ->
        focusedField()
        AdbKeyboardHelper.sleepRunner = { `when`(node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(null) }
        assertTrue(checkNotNull(op.typeText(svc, action)).feedback.contains("focused field changed"))
        assertTrue(commands.none { it.first() == "am" })
        assertEquals(listOf("ime", "set", originalIme), commands.last())
    }

    @Test
    fun `ADB keyboard cancellation restores IME and prevents accessibility fallback`() = withKeyboard { commands ->
        focusedField()
        AdbKeyboardHelper.sleepRunner = {
            op.requestStop()
            throw InterruptedException("cancelled while switching IME")
        }
        assertThrows(InterruptedException::class.java) { op.typeText(svc, action) }
        assertEquals(listOf("ime", "set", originalIme), commands.last())
    }

    @Test
    fun `losing focus after clear prevents typing in a different field`() = withKeyboard { commands ->
        focusedField()
        `when`(node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenAnswer {
            if (commands.any { it.contains(AdbKeyboardHelper.ACTION_CLEAR_TEXT) }) null else node
        }
        assertTrue(checkNotNull(op.typeText(svc, action)).feedback.contains("focused field changed"))
        assertTrue(commands.any { it.contains(AdbKeyboardHelper.ACTION_CLEAR_TEXT) })
        assertTrue(commands.none { it.contains(AdbKeyboardHelper.ACTION_INPUT_B64) })
        assertEquals(listOf("ime", "set", originalIme), commands.last())
    }

    @Test
    fun `Enter never submits a field that gained focus during approval`() {
        focusedField()
        val previous = mock(AccessibilityNodeInfo::class.java)
        val target = MainDisplayTarget(context, svc, 100, 100)
        assertTrue(op.pressEnter(svc, target, previous).contains("focused field changed"))
        verify(node, never()).performAction(anyInt())
        verify(previous, never()).performAction(anyInt())
    }

    @Test
    fun `set text cancellation prevents clipboard fallback`() {
        focusedField()
        `when`(svc.setNodeText(node, action.text)).thenAnswer { op.requestStop(); false }

        assertThrows(InterruptedException::class.java) { op.typeText(svc, action) }

        verify(node, never()).performAction(anyInt())
        verify(context, never()).getSystemService(Context.CLIPBOARD_SERVICE)
    }

    @Test
    fun `an interrupted worker does not begin text input`() {
        focusedField()
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedException::class.java) { op.typeText(svc, action) }

            verify(svc, never()).setNodeText(node, action.text)
        } finally {
            Thread.interrupted()
        }
    }
}
