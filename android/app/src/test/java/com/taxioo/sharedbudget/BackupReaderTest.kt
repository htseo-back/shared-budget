package com.taxioo.sharedbudget

import com.taxioo.sharedbudget.core.ImportFile
import com.taxioo.sharedbudget.core.InputError
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class BackupReaderTest {
    @Test fun acceptsUtf8WithOrWithoutBomAndRejectsBrokenText() {
        for (prefix in listOf("", "\uFEFF")) {
            assertEquals("테스트 카드", readBackup((prefix + "테스트 카드").byteInputStream()))
        }
        val invalid = byteArrayOf(0xc3.toByte(), 0x28)
        assertTrue(runCatching { readBackup(ByteArrayInputStream(invalid)) }.exceptionOrNull() is InputError)
    }

    @Test fun limitsBytesEvenWhenTheProviderDoesNotReportSize() {
        val data = ByteArray(ImportFile.MAX_BYTES + 1) { ' '.code.toByte() }
        assertEquals(ImportFile.MAX_BYTES, readBackup(ByteArrayInputStream(data, 0, ImportFile.MAX_BYTES)).length)
        val failure = runCatching { readBackup(ByteArrayInputStream(data)) }.exceptionOrNull()
        assertTrue(failure is InputError)
        assertTrue(failure!!.message!!.contains("10MB"))
    }
}
