package com.taxioo.sharedbudget

import com.taxioo.sharedbudget.core.ImportFile
import com.taxioo.sharedbudget.core.InputError
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.CharacterCodingException

internal fun readBackup(input: InputStream): String {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (bytes.size() + count > ImportFile.MAX_BYTES) throw InputError("백업 파일은 10MB까지 가져올 수 있어요.")
        bytes.write(buffer, 0, count)
    }
    return try {
        bytes.toByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        throw InputError("파일을 읽지 못했어요. UTF-8로 저장한 백업 파일을 골라 주세요.")
    }
}
