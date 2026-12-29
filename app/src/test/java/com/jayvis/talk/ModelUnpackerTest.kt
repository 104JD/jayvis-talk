package com.jayvis.talk

import com.jayvis.talk.data.ModelUnpacker
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class ModelUnpackerTest {
    private fun verify(name: String, expected: String, count: Int) {
        val dir = Files.createTempDirectory("jayvis-model").toFile()
        try {
            File("src/main/assets/" + name + ".xz").inputStream().use {
                ModelUnpacker.unpack(it, name, dir)
            }
            val files = dir.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(dir).invariantSeparatorsPath }.toList()
            assertEquals(count, files.size)
            val digest = MessageDigest.getInstance("SHA-256")
            for (f in files) {
                digest.update(f.relativeTo(dir).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
                digest.update(f.readBytes())
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(expected, actual)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun indianEnglishModelMatchesOriginal() =
        verify("vosk-model-small-en-in-0.4", "717be361c6d8a558850871d2923f96288521b75fbfd68e2789b77b236a2bd24e", 14)

    @Test fun hindiModelMatchesOriginal() =
        verify("vosk-model-small-hi-0.22", "66a9c88c3d9a4ed478ba899b43312ac472d22b4e8326826ca592b074bd182643", 14)
}
