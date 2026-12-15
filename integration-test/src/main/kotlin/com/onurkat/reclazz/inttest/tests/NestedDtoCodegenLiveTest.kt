package com.onurkat.reclazz.inttest.tests

import com.onurkat.reclazz.inttest.http.HttpVerifier
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit

/** Serialized, opt-in test of the real converter and the generated types it consumes. */
class NestedDtoCodegenLiveTest(private val home: Path, private val extension: Path, private val http: HttpVerifier) {
    private val beans = "resources/reclazztest-beans.xml"
    private val populator = "src/com/onurkat/reclazztest/batch/ProbePopulator.java"
    private val mapping = "resources/occ/v2/reclazztestocc/web/spring/reclazztestocc-web-spring.xml"
    private val types = mapOf(
        "com.onurkat.reclazztest.data.ReclazzProbeData" to "com.onurkat.reclazztest.data.ReclazzNestedStudyData",
        "com.onurkat.reclazztest.dto.ReclazzProbeWsDTO" to "com.onurkat.reclazztest.dto.ReclazzNestedStudyWsDTO"
    )
    private val baseline = listOf(beans, populator, mapping).associateWith { relative ->
        requireNotNull(javaClass.getResourceAsStream("/templates/batch/$relative")).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
    private val route = "/occ/v2/reclazz-fixture/reclazzpopulator"
    private val scalar = batchJson.readTree("""{"code":"populator-v1","label":"stable-label"}""")
    private val basic = batchJson.readTree("""{"code":"populator-v1"}""")
    private val rich = batchJson.readTree("""{"code":"populator-v1","label":"stable-label","studyDetail":{"marker":"solo"},"studyEntries":[{"marker":"first"},{"marker":"second"}]}""")

    private fun edits(): Map<String, String> {
        var xml = baseline.getValue(beans)
        for ((parent, child) in types) {
            val tag = """<bean class="$parent">"""
            xml = replaceOnce(xml, tag, """$tag
        <property name="studyDetail" type="$child"/>
        <property name="studyEntries" type="java.util.List&lt;$child&gt;"/>""")
            xml = replaceOnce(xml, "</beans>", """    <bean class="$child">
        <property name="marker" type="String"/>
    </bean>
</beans>""")
        }
        val child = types.values.first()
        val java = replaceOnce(baseline.getValue(populator), "target.setLabel(source);", """target.setLabel(source);
        var single = new $child();
        single.setMarker("solo");
        var first = new $child();
        first.setMarker("first");
        var second = new $child();
        second.setMarker("second");
        target.setStudyDetail(single);
        target.setStudyEntries(java.util.List.of(first, second));""")
        val levels = replaceOnce(baseline.getValue(mapping), """key="FULL" value="code,label"""",
            """key="FULL" value="code,label,studyDetail(marker),studyEntries(marker)"""")
        return linkedMapOf(beans to xml, populator to java, mapping to levels)
    }

    private fun verifyViews(added: Boolean) {
        val expected = if (added) rich else scalar
        val full = mapOf("fields" to "FULL")
        http.poll(120_000, "FULL after fixture change", { http.get(route, full, it) }) {
            it.statusCode == 200 && json(it) == expected
        }
        fun exact(fields: String?, expectedView: com.fasterxml.jackson.databind.JsonNode) {
            val query = if (fields == null) emptyMap() else mapOf("fields" to fields)
            val actual = json(http.get(route, query))
            check(actual == expectedView) { "fields=$fields added=$added expected=$expectedView actual=$actual" }
        }
        repeat(2) { exact("FULL", expected) }
        exact("BASIC", basic)
        exact("DEFAULT", scalar)
        exact(null, scalar)
    }

    private fun jvmStart(): Long {
        val proof = json(http.get("/occ/v2/reclazz-fixture/reclazzdate",
            mapOf("timestamp" to "2026-11-12T00:34:05Z", "token" to "nested-dto")))
        return proof.path("jvmStart").asLong().also { check(it > 0) { "Missing serving JVM start" } }
    }

    private fun artifactsMatch(added: Boolean): Boolean {
        val root = home.resolve("bin/platform/bootstrap")
        fun compiled(type: String): String? {
            val relative = type.replace('.', '/') + ".class"
            val file = listOf("modelclasses", "classes").map { root.resolve(it).resolve(relative) }
                .firstOrNull(Files::isRegularFile) ?: return null
            return Files.readAllBytes(file).toString(Charsets.ISO_8859_1)
        }
        return types.all { (parent, child) ->
            val source = root.resolve("gensrc/" + parent.replace('.', '/') + ".java")
            val bytes = compiled(parent) ?: return@all false
            val signature = "Ljava/util/List<L" + child.replace('.', '/') + ";>;"
            val text = Files.readString(source)
            listOf("setStudyEntries", "setStudyDetail").all { (it in text) == added && (it in bytes) == added } &&
                (signature in bytes) == added && (!added || compiled(child)?.contains("setMarker") == true)
        }
    }

    private fun consoleOffsets(): MutableMap<Path, Long> =
        Files.newDirectoryStream(home.resolve("log/tomcat"), "console-*.log").use { files ->
            files.associateWith { Files.size(it) }.toMutableMap()
        }

    // A generated class can reach disk before the running agent finishes admitting it.
    private fun awaitCodegen(offsets: MutableMap<Path, Long>, restoring: Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        while (System.nanoTime() < deadline) {
            Files.newDirectoryStream(home.resolve("log/tomcat"), "console-*.log").use { files ->
                for (file in files) RandomAccessFile(file.toFile(), "r").use { log ->
                    val offset = offsets.getOrDefault(file, 0L)
                    check(log.length() >= offset) { "Codegen console truncated during test" }
                    log.seek(offset)
                    while (log.filePointer < log.length()) {
                        val start = log.filePointer
                        val line = log.readLine() ?: break
                        // Retain a partial line until the writer appends its newline.
                        val next = log.filePointer
                        log.seek(next - 1)
                        if (log.read() != 10) {
                            offsets[file] = start
                            break
                        }
                        offsets[file] = next
                        if (line.contains("[Reclazz]")) {
                            val completion = "Codegen regen+compile done for reclazztest"
                            if (line.contains("$completion, DTOs ready (") ||
                                (restoring && line.contains("$completion. Removed DTO types: "))) return
                        }
                    }
                }
            }
            Thread.sleep(200)
        }
        error("Missing codegen completion in the current save window")
    }

    private fun awaitArtifacts(added: Boolean) {
        val end = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        while (!artifactsMatch(added)) {
            check(System.nanoTime() < end) { "Generated DTO accessors or generic signatures did not converge (added=$added)" }
            Thread.sleep(200)
        }
    }

    fun nestedAndListDtoSingleSaveToOcc() {
        check(Files.isSameFile(home.resolve("bin/custom/reclazztest"), extension))
        val gates = json(http.get("/reclazztest/v2/test/batch/gates"))
        val reason = profileGateReason(gates, mapOf("agentArgsFound" to true, "agentOptionsMatchConfig" to true,
            "resetStatics" to false, "autoSolrReindex" to false, "impexAllowRemove" to false, "autoCompile" to true,
            "autoUpdateRunningSystem" to false, "codegenExtensionLoaded" to true, "codegenGeneratedRoots" to true))
        check(reason == null) { reason.orEmpty() }
        baseline.forEach { (file, text) -> check(Files.readString(extension.resolve(file)) == text) { "Dirty fixture: $file" } }
        val started = jvmStart()
        verifyViews(false)
        check(artifactsMatch(false)) { "Generated parents already differ from baseline" }
        val changes = edits()
        val pending = mutableMapOf<String, Path>()
        val saved = mutableSetOf<String>()
        fun restore(file: String) {
            if (file in saved) {
                val path = extension.resolve(file)
                check(Files.readString(path) == changes.getValue(file)) { "Unexpected concurrent edit to $file" }
                writeChanged(path, baseline.getValue(file).toByteArray())
            }
        }
        val saveCursor = consoleOffsets()
        check(saveCursor.isNotEmpty()) { "Missing SAP console logs" }
        withRestore({
            for ((file, text) in changes) {
                val temp = Files.createTempFile(extension.resolve(file).parent, ".nested-", ".pending")
                pending[file] = temp
                Files.writeString(temp, text)
            }
            for ((file, temp) in pending) {
                Files.move(temp, extension.resolve(file), ATOMIC_MOVE, REPLACE_EXISTING)
                saved.add(file)
            }
            awaitCodegen(saveCursor, restoring = false)
            verifyViews(true)
            awaitArtifacts(true)
            check(jvmStart() == started) { "Serving JVM restarted after save" }
            println("Three FULL reads matched the nested object and ordered list. BASIC and DEFAULT matched baseline.")
        }) {
            restoreAll({ restore(populator) }, { restore(mapping) }, { verifyViews(false) }, {
                    if (beans in saved) {
                        val restoreCursor = consoleOffsets()
                        restore(beans)
                        awaitCodegen(restoreCursor, restoring = true)
                    }
                },
                { awaitArtifacts(false) }, { verifyViews(false) }, { check(jvmStart() == started) },
                { baseline.forEach { (file, text) -> check(Files.readString(extension.resolve(file)) == text) } },
                { pending.values.forEach { Files.deleteIfExists(it) } })
        }
    }
}

fun main() {
    fun required(key: String) = requireNotNull(System.getenv(key)) { "Missing $key" }
    val test = NestedDtoCodegenLiveTest(Path.of(required("RECLAZZ_TEST_HYBRIS_HOME")),
        Path.of(required("RECLAZZ_TEST_EXT_PATH")), HttpVerifier(required("RECLAZZ_TEST_BASE_URL"), 10_000))
    test.nestedAndListDtoSingleSaveToOcc()
    println("PASS nestedAndListDtoSingleSaveToOcc: restored all sources, generated parents and OCC responses on the same JVM")
}
