package com.onurkat.reclazz.inttest.tests

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

internal fun saveAndAwaitProbeReload(console: Path, file: Path, bytes: ByteArray, owner: String) {
    val offsets = Files.newDirectoryStream(console, "console-*.log").use { logs ->
        logs.associateWith { Files.size(it) }.toMutableMap()
    }
    if (!writeChanged(file, bytes)) return
    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60)
    while (System.nanoTime() < deadline) {
        Files.newDirectoryStream(console, "console-*.log").use { logs ->
            for (log in logs) RandomAccessFile(log.toFile(), "r").use { reader ->
                val offset = offsets.getOrDefault(log, 0L)
                check(reader.length() >= offset) { "Console truncated during probe save" }
                reader.seek(offset)
                while (reader.filePointer < reader.length()) {
                    val line = reader.readLine() ?: break
                    val end = reader.filePointer
                    reader.seek(end - 1)
                    if (reader.read() != 10) break
                    offsets[log] = end
                    if ("[Reclazz]" in line && "[SWAP] Reloaded $owner (" in line) return
                }
            }
        }
        Thread.sleep(200)
    }
    error("Missing reload of $owner after source save")
}
