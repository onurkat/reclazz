# Reclazz Gradle plugin

The plugin attaches the Reclazz Java agent to a project's run and test JVMs, so you
do not hand-write a `-javaagent` flag. Apply it and `bootRun` and the test
tasks start with it already attached, watching all main compiled-class output directories.
The standard `application` plugin's `run` task is also supported by explicit opt-in.

The plugin id is `com.onurkat.reclazz`.

## What it does

- Adds `-javaagent:<reclazz-agent.jar>=platform=spring,watchDirs=<main outputs>`
  to the `bootRun` task when the Spring Boot plugin is applied.
- Adds the same flag to `Test` tasks, so tests run against reloaded classes.
- With `applyToRun=true`, attaches to the standard `application` plugin's `run`
  task. Plain Java applications do not receive a forced Spring platform argument.
- Resolves the Java agent jar from the coordinate
  `com.onurkat.reclazz:reclazz-agent:<version>`, or from an explicit path you set.

## Apply it

> **Maven Central:** 1.16.1 is on GitHub, the Gradle Plugin Portal and JetBrains Marketplace, but not yet on Maven Central, which has 1.16.0 until early January 2027. With Gradle, Maven or the Spring Boot starter, use 1.16.0 until then (the Gradle plugin downloads the agent from Maven Central), or point `agentJar` at the `reclazz-agent-1.16.1.jar` from the GitHub release.

These examples use source version **1.16.1**. For Gradle, choose a version available in both the Gradle Plugin Portal (plugin) and Maven Central (Java agent), or use matching local builds.

Apply the plugin to your existing Spring Boot project:

```kotlin
plugins {
    java
    id("org.springframework.boot") version "3.3.0"
    id("com.onurkat.reclazz") version "1.16.1"
}
```

Then run your app the way you already do:

```
./gradlew bootRun
```

The plugin resolves `com.onurkat.reclazz:reclazz-agent` at the version you
applied and attaches it. No `reclazz` block is needed for the common case.

When Spring Boot DevTools restart is enabled, it can restart the application after a class edit that Reclazz has applied. To keep the running context, pass `-Dspring.devtools.restart.enabled=false` to the application JVM. For a Gradle Groovy build, use `tasks.named('bootRun') { jvmArgs '-Dspring.devtools.restart.enabled=false' }`.

While an attached Gradle application runs, the plugin runs the project's own `processResources` task in continuous mode. Source edits use the project's filters and renames. Reclazz reloads the resulting runtime properties and templates when their output files change. For an IDE or Maven launch, build the resources to update the running application.

### Plain Java application run (opt-in)

This option is available in published plugin versions since 1.4.0. Keep the project's existing `application` setup and main class, then add:

```kotlin
reclazz {
    applyToRun.set(true) // default false
}
```

Launch with `./gradlew run`; compile edits with `./gradlew classes` in another
terminal. The same Java agent resolution, `agentJar`, watched-output and argument
options below apply. Existing application JVM arguments are retained. Without
the Spring Boot plugin or an explicit platform override, the plugin leaves
platform selection to the Java agent. `enabled=false` or `applyToRun=false` prevents
attachment and Java agent resolution for this task.

Only the standard `application` plugin's `run` task is selected. A custom JavaExec
named `run` without that plugin, other JavaExec tasks, `applicationDefaultJvmArgs`
and generated Unix/Windows distribution launch scripts are unchanged. Test-task
and `bootRun` attachment keep their own options. The run integration is exercised
with explicitly selected Gradle 8.10.2 and 9.9.1 consumers; other versions require separate acceptance. See Gradle's
[application plugin](https://docs.gradle.org/8.10.2/userguide/application_plugin.html).

### Offline, or pinned to a local jar

To use a jar you already have rather than resolving one, set `agentJar`. It
wins over the coordinate, so nothing is downloaded:

```kotlin
reclazz {
    // e.g. the jar from https://github.com/onurkat/reclazz/releases
    agentJar.set(file("libs/reclazz-agent-1.16.1.jar"))
}
```

## Options

```kotlin
reclazz {
    enabled.set(true)                       // turn the agent on or off
    agentJar.set(file("libs/agent.jar"))    // explicit jar; wins over agentVersion
    agentVersion.set("1.16.1")               // coordinate version when no agentJar
    platform.set("spring")                  // defaults to spring under the Boot plugin
    watchDirs.set(listOf("build/classes/java/main"))  // overrides automatic main outputs
    arguments.put("debounceMs", "300")      // extra agent args as key=value
    arguments.put("verbose", "true")
    applyToBootRun.set(true)
    applyToTest.set(true)
    applyToRun.set(false)                   // opt in for application.run only
}
```

When `watchDirs` is empty, the plugin uses every directory in
`sourceSets.main.output.classesDirs`, as normalized absolute paths, deduplicated
and sorted by path, joined with semicolons. Outputs need not exist when the
arguments are computed; compilation can create them before the application starts.
Resource directories, test outputs and other projects are not added by this default.
If there is no main source set or it has no class outputs, the plugin supplies no
automatic `watchDirs` argument, leaving discovery to the Java agent.

A nonempty explicit `watchDirs` list replaces the automatic outputs and retains
its supplied order. Anything in `arguments` is appended as `key=value` and overrides the computed
`platform` and `watchDirs`, so you can express any Java agent argument the flag
accepts. For SAP Commerce, set `platform` and the Hybris arguments explicitly,
for example `arguments.put("hybrisHome", "/opt/hybris")`.

## Checking status

The plugin adds a `reclazzStatus` task that prints, as one JSON line, whether
the Java agent is attached to a running app and how it is doing. It is meant for a
person or an AI assistant to check the inner loop:

```
./gradlew reclazzStatus
```

```json
{"attached":true,"agent":"1.16.1","protocol":2,"port":54123,"health":["Reloads: 3, failures: 0, median 12ms"]}
```

When nothing is attached it prints `{"attached":false,"reason":"..."}`. It reads
the Java agent's loopback status socket and asks nothing of it beyond its own
state. Use `--port-file` for current agents. A numeric `--port` alone connects only to a legacy protocol 1 agent. Other options include `--hybris-home` and `--timeout-ms`.

## Notes

- The Java agent only reloads classes it transformed at load time, so the flag must
  be present at JVM startup. The plugin adds it to task startup for you.
- `reclazzStatus` lives in the plugin, not the Java agent jar, because that jar's
  tests forbid it from opening a client socket; the status
  client that must open one to loopback belongs beside the build.

## Opt-in whole-build safety

The `reclazzSafeBuild` task (published plugin versions since 1.4.0) can protect a
**separate, finite child Gradle invocation** against partial compilation. Ordinary `build`,
`compileJava`, `bootRun` and `test` are unchanged. Apply the plugin at the root,
download the standalone MCP jar (`reclazz-mcp-<version>.jar`, a
[GitHub release](https://github.com/onurkat/reclazz/releases) asset), and
configure the root task:

```kotlin
tasks.named<com.onurkat.reclazz.gradle.ReclazzSafeBuildTask>("reclazzSafeBuild") {
    mcpJar.set(file("tools/reclazz-mcp-1.16.1.jar"))
    portFile.set(layout.projectDirectory.file(".reclazz/agent.port"))
    owner.set("builder-alice") // retain for recovery; do not share with concurrent builders
    timeoutMs.set(5000) // acknowledgement timeout, not a build duration limit
    buildArguments.set(listOf("--offline", ":service:classes", ":web:classes"))
    // gradleExecutable defaults to the current Gradle installation.
    // buildDirectory defaults to this root project.
}
```

Invoke **only** `./gradlew reclazzSafeBuild --no-configuration-cache`. Do not add
other tasks, dependencies or finalizers: the outer task graph is checked before
any task runs. Continuous mode and outer configuration cache are rejected. The
child uses the configured argument list, a fresh temporary project cache and
`--no-daemon` (so it cannot deadlock on the parent's project-cache lock). Specify
child properties/settings explicitly; outer CLI options are not automatically
forwarded. The safety task has no up-to-date/cache shortcut, even when every child
compile task is up-to-date. Nested safe builds are refused.

The standalone wrapper acquires a named BUILD hold and waits for its correlated
acknowledgement **before launching the child**. It sends `ok` only after the
whole child exits zero; compilation failure sends `failed` and preserves the
hold. A missing Java agent, rejected ownership or missing acknowledgement fails the
task. The MCP jar is an explicit local file, not a plugin dependency or a
download made by the task.

After a failed build, fix the sources and repeat the complete build with the
**same owner**. A different owner cannot release or compile through that hold.
Keep the owner private to one builder; do not run concurrent builds with the same
owner. A failed/disconnected run is not permission to send `BUILD ok` manually.
After recovery, use exact-byte `VERIFY`/`reclazz_verify_batch` receipts and check
application behavior: successful compilation alone confirms no reload.

Protection covers only outputs written synchronously by the selected child build
to the selected Java agent's watched directories. Configuration-time writes by the
outer build, external writers, asynchronously spawned work, unselected modules
and other Java agents are outside that boundary. It is not an atomic reload or rollback.
Gradle 8.10.2 and 9.9.1 are explicitly exercised consumer versions; other versions need separate acceptance.
