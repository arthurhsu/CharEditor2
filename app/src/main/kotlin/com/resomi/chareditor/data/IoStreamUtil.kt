package com.resomi.chareditor.data

import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.coroutines.CoroutineContext

/**
 * Shared bounded UTF-8 reader used across network clients and SAF imports to prevent OOM
 * and respect cooperative coroutine cancellation.
 */
object IoStreamUtil {
    fun readBoundedUtf8(
        input: InputStream,
        maxBytes: Int,
        coroutineContext: CoroutineContext? = null,
    ): String {
        val buffer = ByteArray(8 * 1024)
        val output = ByteArrayOutputStream()
        var total = 0
        while (true) {
            coroutineContext?.ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            require(total <= maxBytes) { "Response exceeds ${maxBytes / 1024} KB limit" }
            output.write(buffer, 0, read)
        }
        return output.toString(Charsets.UTF_8.name())
    }
}
