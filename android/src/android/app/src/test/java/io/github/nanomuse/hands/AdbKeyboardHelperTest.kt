package io.github.nanomuse.hands

import com.openminis.app.offload.ShizukuManager.ProcessResult
import io.github.nanomuse.hands.AdbKeyboardHelper.ADB_KEYBOARD_IME
import io.github.nanomuse.hands.AdbKeyboardHelper.ADB_KEYBOARD_PACKAGE
import io.github.nanomuse.hands.AdbKeyboardHelper.Result
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

class AdbKeyboardHelperTest {
    private val originalRunner = AdbKeyboardHelper.processRunner
    private val originalReady = AdbKeyboardHelper.isPrivilegedReady
    private val originalSleep = AdbKeyboardHelper.sleepRunner
    private val originalIme = "example.keyboard/.Ime"
    private val editor = "example.editor"
    private val commands = mutableListOf<List<String>>()
    private val broadcasts get() = commands.filter { it.first() == "am" }
    private var selected = originalIme
    private var binding = "  mStartedInputConnection=active\n  mInputStarted=true mInputViewStarted=true\n    packageName=$editor fieldId=12"
    private var fail = ""

    @Before
    fun setUp() {
        AdbKeyboardHelper.isPrivilegedReady = { true }
        AdbKeyboardHelper.sleepRunner = {}
        AdbKeyboardHelper.processRunner = { argv ->
            commands += argv.toList()
            val failed = fail.isNotEmpty() && fail in argv
            if (!failed && argv.first() == "ime" && argv[1] == "set") selected = argv[2]
            val output = when (argv.first()) {
                "settings" -> selected
                "sh" -> binding
                else -> ""
            }
            ProcessResult(if (failed) 1 else 0, output, "")
        }
    }

    @After
    fun tearDown() {
        AdbKeyboardHelper.processRunner = originalRunner
        AdbKeyboardHelper.isPrivilegedReady = originalReady
        AdbKeyboardHelper.sleepRunner = originalSleep
    }

    private fun type(text: String = "test", readBack: () -> Result = { Result.CONFIRMED }) =
        AdbKeyboardHelper.typeText(text, editor, { true }, readBack)

    @Test
    fun `switches IME, targets both broadcasts, confirms text before restoring the IME`() {
        val text = "北京到上海"
        val result = type(text) {
            assertEquals(ADB_KEYBOARD_IME, selected)
            assertEquals(2, broadcasts.size)
            Result.CONFIRMED
        }
        assertEquals(Result.CONFIRMED, result)
        assertEquals(listOf("ime", "enable", ADB_KEYBOARD_IME), commands[1])
        assertEquals(listOf("ime", "set", ADB_KEYBOARD_IME), commands[2])
        assertEquals(listOf("ADB_CLEAR_TEXT", "ADB_INPUT_B64"), broadcasts.map { it[3] })
        for (command in broadcasts) assertEquals(listOf("-p", ADB_KEYBOARD_PACKAGE), command.takeLast(2))
        assertEquals(Base64.getEncoder().encodeToString(text.toByteArray()), broadcasts.last()[6])
        assertEquals(listOf("ime", "set", originalIme), commands.last())
    }

    @Test
    fun `waits for a connected editor of the expected app before clearing text`() {
        val ready = binding
        binding = "mInputStarted=false"
        var polls = 0
        AdbKeyboardHelper.sleepRunner = {
            if (it == 100L) {
                assertTrue(broadcasts.isEmpty())
                binding = when (++polls) {
                    1 -> ready.replace(editor, "example.other")
                    2 -> ready.replace("active", "null")
                    else -> ready
                }
            }
        }
        assertEquals(Result.CONFIRMED, type())
        assertEquals(3, polls)
        assertEquals(originalIme, selected)
    }

    @Test
    fun `the bound connection is usable when Android has no separate started connection`() {
        binding = "mInputConnection=active\nmStartedInputConnection=null\nmInputStarted=true\npackageName=$editor"
        assertEquals(Result.CONFIRMED, type())
        assertEquals(2, broadcasts.size)
    }

    @Test
    fun `another editor cannot receive text even if the keyboard is ready`() {
        binding = binding.replace(editor, "example.other")
        assertEquals(Result.NOT_SENT, type())
        assertTrue(broadcasts.isEmpty())
        assertEquals(originalIme, selected)
    }

    @Test
    fun `an IME that has not bound never receives a clear or input broadcast`() {
        binding = "mInputStarted=false"
        assertEquals(Result.NOT_SENT, type())
        assertTrue(broadcasts.isEmpty())
        assertEquals(originalIme, selected)
        assertTrue(commands.count { it.first() == "sh" } in 1..10)
    }

    @Test
    fun `no usable original IME never switches or broadcasts`() {
        for (value in listOf("", "null", "unreadable")) {
            selected = value
            assertEquals(Result.NOT_SENT, type())
        }
        assertTrue(commands.all { it.first() == "settings" })
    }

    @Test
    fun `read enable and switch failures stop before any broadcast`() {
        for (stage in listOf("settings", "enable", "set")) {
            fail = stage
            assertEquals(Result.NOT_SENT, type())
            assertEquals(originalIme, selected)
        }
        assertTrue(broadcasts.isEmpty())
    }

    @Test
    fun `a failed clear does not append text and restores the original IME`() {
        fail = "ADB_CLEAR_TEXT"
        assertEquals(Result.NOT_SENT, type())
        assertEquals("ADB_CLEAR_TEXT", broadcasts.single()[3])
        assertEquals(originalIme, selected)
    }

    @Test
    fun `an ambiguous input failure is never replayed`() {
        fail = "ADB_INPUT_B64"
        assertEquals(Result.UNVERIFIED, type { Result.UNCHANGED })
        assertEquals(1, broadcasts.count { it.contains("ADB_INPUT_B64") })
        assertEquals(originalIme, selected)
    }

    @Test
    fun `does not switch away from a keyboard the user selected during input`() {
        type { selected = "example.new/.Ime"; Result.CONFIRMED }
        assertEquals("example.new/.Ime", selected)
    }

    @Test
    fun `switching keyboards after clear cancels the text broadcast`() {
        val run = AdbKeyboardHelper.processRunner
        AdbKeyboardHelper.processRunner = { argv ->
            run(argv).also { if ("ADB_CLEAR_TEXT" in argv) selected = "example.new/.Ime" }
        }
        assertEquals(Result.UNVERIFIED, type())
        assertEquals("example.new/.Ime", selected)
        assertEquals("ADB_CLEAR_TEXT", broadcasts.single()[3])
    }

    @Test
    fun `an interruption during readback propagates after restoring the IME`() {
        assertThrows(InterruptedException::class.java) { type { throw InterruptedException() } }
        assertEquals(originalIme, selected)
    }

    @Test
    fun `already active short and long component names need no switch`() {
        for (name in listOf(ADB_KEYBOARD_IME, "$ADB_KEYBOARD_PACKAGE/$ADB_KEYBOARD_PACKAGE.AdbIME")) {
            selected = name
            assertEquals(Result.CONFIRMED, type())
        }
        assertTrue(commands.none { it.first() == "ime" })
    }

    @Test
    fun `privileged runner unavailable sends nothing`() {
        AdbKeyboardHelper.isPrivilegedReady = { false }
        assertEquals(Result.NOT_SENT, type())
        assertTrue(commands.isEmpty())
    }
}
