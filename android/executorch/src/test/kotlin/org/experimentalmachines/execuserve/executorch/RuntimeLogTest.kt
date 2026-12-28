package org.experimentalmachines.execuserve.executorch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RuntimeLogTest {
    @Test
    fun aLogLineKeepsItsTimeLevelAndText() {
        assertEquals(
            LogLine(1_798_466_749_453, error = true, "Check failed (a): start pos: 15985"),
            LogLine.parse("         1798466749.453  7863  7932 E ExecuTorch: Check failed (a): start pos: 15985"),
        )
        assertEquals(false, LogLine.parse("1798466749.453  7863  7932 I ExecuTorch: Resetting threadpool to 3 threads.")?.error)
        assertNull(LogLine.parse("--------- beginning of main"))
    }

    @Test
    fun onlyAnExecuTorchProgramIsOne() {
        fun file(vararg bytes: Byte) = File.createTempFile("model", ".pte").apply {
            deleteOnExit()
            writeBytes(bytes)
        }
        assertTrue(isProgram(file(0x40, 0, 0, 0, *"ET12eh00".toByteArray())))
        assertFalse("a download that was never written", isProgram(file(*ByteArray(64))))
        assertFalse("cut short", isProgram(file(0x40, 0)))
        assertFalse("not there", isProgram(File("/nowhere/model.pte")))
    }
}
