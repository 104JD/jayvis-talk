package com.jayvis.talk.data

import org.tukaani.xz.XZInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream

internal object ModelUnpacker {
    fun unpack(inputStream: InputStream, name: String, staging: File) {
        DataInputStream(XZInputStream(inputStream).buffered()).use { data ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val filename = data.readUTF()
                if (filename.isEmpty()) break
                val prefix = name + "/"
                if (!filename.startsWith(prefix)) throw IllegalStateException("Invalid speech model file")
                val file = File(staging, filename.removePrefix(prefix))
                if (!file.canonicalPath.startsWith(staging.canonicalPath + File.separator)) {
                    throw IllegalStateException("Invalid speech model file")
                }
                var remaining = data.readLong()
                if (remaining < 0) throw IllegalStateException("Invalid speech model size")
                file.parentFile?.mkdirs()
                file.outputStream().use { output ->
                    while (remaining > 0) {
                        val n = data.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (n < 0) throw java.io.EOFException("Incomplete speech model")
                        output.write(buffer, 0, n)
                        remaining -= n
                    }
                }
            }
            // Read through the end so the decompressor verifies the whole archive.
            if (data.read() != -1) throw IllegalStateException("Unexpected speech model data")
        }
    }
}
