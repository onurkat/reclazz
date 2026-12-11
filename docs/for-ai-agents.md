# For AI assistants

This page is for an AI assistant (Claude Code, Cursor, Copilot, Windsurf, Aider
and the like) working on a Spring Boot or SAP Commerce project. It tells you how
to run that project with Reclazz so your code edits take effect in the running
JVM without a restart, and how to confirm that they did.

## What Reclazz gives your edit-run loop

Reclazz is a `-javaagent` that watches compiled class files and hot-swaps them
into the running JVM in place. Supported edits keep the JVM running; object
state depends on the reload route, and Spring may recreate affected beans.
See [reload support](reload-support.md) and the
[SAP Commerce scenarios tested live](sap-commerce-live-tests.md) for the proven scope.
It is free, open source, sends no telemetry, and needs no
IDE: everything below is a shell command or a build-file edit, the two things
an AI assistant already does.

## Turn it on

Pick the build you are in. Each path attaches the Java agent to the dev run and the
test JVM, so a plain `bootRun` / `mvn test` runs against reloaded classes.

### Gradle (plugin)

```kotlin
plugins {
    id("org.springframework.boot") version "3.3.0"
    id("com.onurkat.reclazz") version "1.16.0"
}
```

The plugin resolves `com.onurkat.reclazz:reclazz-agent` from Maven Central and
wires the flag into `bootRun` and `Test`. Use a version that is on both the Gradle
Plugin Portal and Maven Central; until early January 2027 that is 1.16.0, which the
form above uses as-is. Details and options: [gradle-plugin.md](gradle-plugin.md).

### Maven

No plugin is needed. Let the dependency plugin resolve the Java agent into a property
and reference it from Surefire and `spring-boot:run`; a `prepare-agent` plugin
is available too. Both are in [maven.md](maven.md).

### Any JVM (works everywhere today)

The Java agent is on Maven Central as `com.onurkat.reclazz:reclazz-agent`. Resolve or
download the jar, then attach it at startup:

```bash
java -javaagent:/path/to/reclazz-agent.jar=platform=spring,watchDirs=build/classes/java/main -jar app.jar
```

The flag must be present when the JVM starts; the Java agent only reloads classes it
transformed at load time. Every argument is in [usage.md](usage.md).

## Confirm it attached and verify a reload

Start with the [complete installation verification recipe](../examples/maven-spring-boot/README.md#verify-the-installation):
record the intended JVM, inspect DOCTOR, compile a real change, verify its exact
class-file hash in the same session and check live behavior. The existing tools
below supply different evidence; an attachment check is not a reload receipt.

- Gradle task, one JSON line:

  ```
  ./gradlew reclazzStatus
  ```

  ```json
  {"attached":true,"agent":"1.16.3","protocol":2,"port":54123,"health":["Reloads: 3, failures: 0, median 12ms"]}
  ```

  `{"attached":false,"reason":"..."}` when nothing is running. See
  [gradle-plugin.md](gradle-plugin.md#checking-status).

- MCP server, if your client speaks MCP: use the matching packaged
  `reclazz-mcp-X.Y.Z.jar`. Call `reclazz_doctor` before the change, then
  `reclazz_verify` for the compiled class/hash; `reclazz_status`,
  `reclazz_pending` and `reclazz_diagnose` help inspect the running target.
  Setup and the tool table:
  [mcp-server.md](mcp-server.md).

To wait through MCP, call `reclazz_await_reload` with `action:checkpoint`
before saving, then `action:wait` with its session/subscription/cursor and
either the compiled binary `className`, or `filePath` plus exact
`ownerClassName`. Pass the expected compiled `sha256` when available. The tool
combines a received owner event with same-session byte verification; it reports
compile errors, reload refusal, restart-needed hierarchy changes, holds and
timeouts without treating them as success. `correlationScope:received_events`,
`sourcePathConfirmed:false` and `editRevisionConfirmed:false` are explicit:
this is not proof of a particular full source path or source revision. Check
the endpoint/test after `applied`. See the
[checkpoint and wait recipe](mcp-server.md#waiting-for-a-reload).

To inspect several edits, reuse that checkpoint with `reclazz_events`, passing
its cursor as `sinceCursor`, then each page's `nextCursor`. Exact level, owner
and filename filters apply to one event at a time; query file and owner views
separately from the same checkpoint. Event rows always have
`reloadConfirmed:false`, including rows typed `reload`. An evicted cursor is
unavailable and requires a new checkpoint, not a silent history reset. See
[event pagination and limits](mcp-server.md#inspecting-a-batch-of-events).

For failed-build protection, use the [terminal build wrapper or acknowledged
MCP build sequence](mcp-server.md#protecting-terminal-builds) with matching jars
that support build receipts. Plain compile commands do not provide that barrier.

The basic loop: edit code, recompile (`./gradlew classes` or `mvn
compile`), let the Java agent swap it, then hit the endpoint or run the test. If a
change did not take, call `reclazz_diagnose` with `className` and the same explicit
`portFile`, or inspect the logs. `reclazz_pending` lists what genuinely needs a restart (a changed superclass or a
new extension). Restart only for those. When a restart note names one web
application on a standalone Tomcat, such as a SAP Commerce storefront,
`reclazz_webapp_reload` can reload just that application instead; its sessions
end, and Reclazz never does this on save. See
[reload one web application](mcp-server.md#reload-one-web-application-instead-of-the-server).

## Drop-in AGENTS.md recipe

Paste this into the target project's `AGENTS.md` (or `CLAUDE.md`, `.cursorrules`,
whatever your setup reads) so the AI assistant that works on that project keeps using
the hot-reload loop instead of restarting on every change. Adjust the build
commands to the project.

```markdown
## Hot reload with Reclazz

This project runs with the Reclazz Java agent attached, so a running app picks up
compiled changes without a restart. Prefer this loop over restarting.

Run the app (the Java agent attaches automatically):
    ./gradlew bootRun          # Gradle, Reclazz plugin applied
    # or: mvn spring-boot:run  # Maven, see the project's POM

Apply a code change while it runs:
1. Edit the code.
2. Recompile with the configured Reclazz build wrapper around `./gradlew classes`
   or `mvn compile`. If using MCP, require acknowledged `reclazz_build started`
   before compilation, then send `ok` only on exit zero or `failed` otherwise.
   This requires a Java agent with build receipt support; stop if unconfirmed.
3. The Java agent hot-swaps the changed classes in place. Do not restart.
4. Verify each changed compiled class with `reclazz_verify`, passing className,
   its compiled file's lower-case SHA-256 as sha256, and the same Java agent address.
   Require status applied, matching hashes and the same sessionId. Poll with a
   bounded deadline; any other status is not proof of success. This requires
   matching Java agent and MCP jars with VERIFY support. Then exercise the endpoint or
   run the test. An attached status or rising reload count alone proves no edit.

Restart only when Reclazz reports the change as pending (for example a changed
superclass or a new extension). Check with `./gradlew reclazzStatus`, or the
`reclazz_pending` MCP tool if configured. If the note names one web application,
`reclazz_webapp_reload` with that path reloads only it (its sessions end;
Reclazz never does this on save). An empty pending list does not prove
an edit applied. Require the exact-byte receipt and the behavior check above;
consult the documented reload support and tested SAP Commerce scenarios for scope.
```

## Why an AI assistant can rely on this

- Zero config: the flag alone works, no config file required.
- No telemetry, open source: nothing phones home, so a safety layer around the
  Java agent or the AI assistant has nothing to block.
- Loopback only: MCP connects to the status socket on `127.0.0.1` and reaches
  nothing off the machine. Await retains bounded subscriptions to selected
  local targets. The shipped Java agent jar opens no
  client socket at all; its own tests enforce that.

## Reproducing the packaged consumer workflow

From a Reclazz source checkout with a JDK 17+ toolchain, run:

```sh
./gradlew :mcp-server:test --rerun --tests '*AgenticEndToEndTest'
```

This test builds the current Java agent and MCP distribution, then creates a clean
standalone Java consumer project in a temporary directory. It copies both jars
to an installation path containing spaces, compiles with the real JDK `javac`,
and attaches the Java agent at application startup. A separate `java -jar` MCP
process receives actual JSON-RPC stdio requests throughout the scenario.

The proof covers:

- Attached status, a successful source edit compiled through the packaged
  `BuildMain`, an exact-hash `reclazz_verify` receipt, and changed live behavior.
- An acknowledged MCP build hold across a two-stage compilation: the first
  `javac` writes a changed class, the second fails on invalid source. The partial
  output cannot change the running application during or after that failed build.
- A complete repaired build releasing the hold, with matching hash evidence and
  changed live behavior. A stale hash returns `mismatch`.
- The same application PID, startup identity, Java agent session and increasing
  counter on the existing service object across edits and recovery.

The test uses only local artifacts and JDK tools, without a running IDE or
registry download. It exercises the documented direct `-javaagent` route. It does
not establish end-to-end coverage of Gradle/Maven plugin resolution, Spring Boot
or a third-party MCP client's configuration. Those remain separate integration
surfaces. The application, compiler, wrapper and MCP subprocesses have bounded
waits and are cleaned up; their transcripts appear in the test report.
