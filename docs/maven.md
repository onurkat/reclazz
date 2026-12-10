# Reclazz with Maven

For a Spring Boot development run, start with the opt-in profile below. It uses
`prepare-agent` to resolve the Java agent on the plugin's own classpath; it is
not an application dependency. The longer dependency-plugin alternative remains
below. Return to [installation](installation.md) for other launch methods.

> **Maven Central:** 1.16.2 is on GitHub, the Gradle Plugin Portal and JetBrains Marketplace, but not yet on Maven Central, which has 1.16.0 until early January 2027. With Gradle, Maven or the Spring Boot starter, use 1.16.0 until then (the Gradle plugin downloads the agent from Maven Central), or point `agentJar` at the `reclazz-agent-1.16.2.jar` from the GitHub release.

Examples use Reclazz source version **1.16.2**. Use matching artifacts available
in your chosen repository or [build them locally](#local-builds); the source
version alone does not certify Maven Central availability. This recipe targets
Maven 3.9.x / Java 17+ and the runnable fixture pins Boot 3.3.5. Keep your existing
application's Boot version and validate it separately.

## Minimal development profile

For an existing Spring Boot Maven project, merge these properties and profile
into your POM; keep its existing Boot parent/plugin and dependencies. Put your
other JVM arguments in `app.jvmArgs` rather than discarding them. The example
marker is optional for your app, but proves preservation in the runnable demo.
Do not predefine `reclazz.agentArgs`: `prepare-agent` supplies it before Boot's
run goal is configured.

```xml
<properties>
  <reclazz.version>1.16.2</reclazz.version>
  <app.jvmArgs>-Ddemo.marker=kept</app.jvmArgs>
</properties>
```

```xml
<profiles>
    <profile>
      <id>reclazz-dev</id>
      <build>
        <plugins>
          <plugin>
            <groupId>com.onurkat.reclazz</groupId>
            <artifactId>reclazz-maven-plugin</artifactId>
            <version>${reclazz.version}</version>
            <configuration>
              <propertyName>reclazz.agentArgs</propertyName>
              <platform>spring</platform>
            </configuration>
          </plugin>
          <plugin>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-maven-plugin</artifactId>
            <configuration>
              <jvmArguments>${reclazz.agentArgs} ${app.jvmArgs}</jvmArguments>
            </configuration>
          </plugin>
        </plugins>
      </build>
    </profile>
  </profiles>
```

Start from the application directory:

```sh
mvn -Preclazz-dev reclazz:prepare-agent spring-boot:run
```

The explicit `reclazz:prepare-agent` goal supplies `reclazz.agentArgs` before
Boot's run goal; `watchDirs` defaults to `${project.build.outputDirectory}`.
Do not omit that first goal: setting the property only inside Boot's forked
`initialize` lifecycle did not propagate it to `run` in the tested Maven/Boot
combination. The profile has no lifecycle execution, so the Java agent is prepared
once. Boot consumes that property plus `app.jvmArgs` in its application JVM.
The profile is inactive without `-Preclazz-dev`, and it does not add Reclazz to
the packaged application. Existing Surefire/Jacoco `argLine` wiring is untouched;
this profile is deliberately for the development app, not test-JVM attachment.
Do not also add a manual Reclazz `-javaagent` to `app.jvmArgs` or a second
`prepare-agent` execution.

Save a Java method body and check the running application. The plugin enables the agent compiler when it can reproduce the project's javac settings. Verified maven-compiler-plugin versions are 3.10.1, 3.11.0, 3.13.0, 3.14.0, 3.14.1 and 3.15.0. For 3.10.1 and 3.11.0, specify the version of each configured annotation processor path. It uses the compile classpath, source/target or release, encoding, debug and parameter metadata, supported lint flags and Lombok processing. With MapStruct or another processor that can generate dependent classes, or an unsupported compiler configuration, the goal prints the reason and uses external compilation. In that case run `mvn compile` after saving.

Set `<autoCompile>false</autoCompile>` inside the plugin's `<agentArgs>` to keep external compilation. An explicit `true` opts into source compilation. For MapStruct the agent also compiles the module's mapper sources, including after DTO-only changes, and stages generated output until javac succeeds. An unverified processor requires Maven. Dependency changes still use Maven. See [resource processing](#with-the-reclazz-maven-plugin) for automatic copies and edits that need a Maven goal.

Wait for the `Watching … directories` message before the first edit. The watcher starts when the application reports ready, with a 30-second fallback. The [complete runnable example](../examples/maven-spring-boot/README.md)
shows the response and JVM-identity check. Plain compilation is not the optional
[whole-build safety wrapper](#opt-in-whole-reactor-safety).

## Local builds

For unreleased source changes, from the Reclazz repository root:

```sh
./gradlew :agent:publishToMavenLocal
mvn -f maven-plugin/pom.xml install
```

On Windows use `gradlew.bat`. Both commands install locally; neither publishes
remotely. Then run the example with `reclazz.version` matching `pluginVersion`
in `gradle.properties`. The Java agent must be installed before the Maven plugin can
resolve its runtime dependency. If using an alternate Maven local repository,
both artifact installations and the consumer must use that same repository.

## Without the plugin (works today)

Let the dependency plugin resolve the Java agent jar into a property, then reference
that property from Surefire and from `spring-boot:run`. Keep the `app.jvmArgs`
property from the minimal example (or set it empty). Merge with your existing
Surefire arguments rather than replacing another Java agent's configuration. Unlike
the dev profile, this older alternative attaches to tests as well.

```xml
<build>
  <plugins>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-dependency-plugin</artifactId>
      <version>3.8.1</version>
      <executions>
        <execution>
          <goals><goal>properties</goal></goals>
        </execution>
      </executions>
    </plugin>

    <!-- Tests run against reloaded classes. -->
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-surefire-plugin</artifactId>
      <configuration>
        <argLine>"-javaagent:${com.onurkat.reclazz:reclazz-agent:jar}=platform=spring,watchDirs=${project.build.outputDirectory}" ${app.jvmArgs}</argLine>
      </configuration>
    </plugin>

    <!-- The app reloads in place while it runs. -->
    <plugin>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-maven-plugin</artifactId>
      <configuration>
        <jvmArguments>"-javaagent:${com.onurkat.reclazz:reclazz-agent:jar}=platform=spring,watchDirs=${project.build.outputDirectory}" ${app.jvmArgs}</jvmArguments>
        <excludes>
          <exclude>
            <groupId>com.onurkat.reclazz</groupId>
            <artifactId>reclazz-agent</artifactId>
          </exclude>
        </excludes>
      </configuration>
    </plugin>
  </plugins>
</build>

<dependencies>
  <dependency>
    <groupId>com.onurkat.reclazz</groupId>
    <artifactId>reclazz-agent</artifactId>
    <version>1.16.2</version>
    <scope>provided</scope>
  </dependency>
</dependencies>
```

The `provided` scope is enough for the dependency plugin to resolve the jar and
expose `${com.onurkat.reclazz:reclazz-agent:jar}`. The explicit Boot exclusion
keeps the Java agent out of a Boot-repackaged application; `provided` alone is not
that guarantee ([Boot packaging rules](https://docs.spring.io/spring-boot/3.3/maven-plugin/packaging.html)).
This alternative resolves the Java agent as a project dependency,
whereas the recommended dev profile keeps it on the Reclazz plugin classpath.

Resolve the property in the outer lifecycle before Boot forks its lifecycle:

```sh
mvn initialize spring-boot:run
```

Using only `mvn spring-boot:run` is not the tested setup. Recompile with
`mvn compile` in another terminal and check the response as above.

## With the Reclazz Maven plugin

The plugin removes the hardcoded property name: its `prepare-agent` goal finds
the Java agent on its own classpath and sets `argLine` (which Surefire reads) to the
`-javaagent` flag.

```xml
<plugin>
  <groupId>com.onurkat.reclazz</groupId>
  <artifactId>reclazz-maven-plugin</artifactId>
  <version>1.16.2</version>
  <executions>
    <execution>
      <goals><goal>prepare-agent</goal></goals>
    </execution>
  </executions>
  <configuration>
    <platform>spring</platform>
    <!-- watchDirs defaults to ${project.build.outputDirectory} -->
  </configuration>
</plugin>
```

`prepare-agent` binds to the `initialize` phase, so `mvn test` picks up the
Java agent through `argLine`. For `spring-boot:run`, use the explicit-goal development
profile above instead of relying on initialization inside Boot's forked lifecycle.
Configure the platform and any Java agent argument through the plugin's
`<configuration>` (`platform`, `watchDirs`, `agentArgs`).

For Spring Boot development launches, `prepare-agent` reads the effective Maven
resource configuration. With the standard Maven Resources Plugin 3.3.1 execution,
saving an unfiltered resource copies its bytes to the running application's output
directory when exactly one source maps to that destination. Maven includes, excludes,
default excludes, target paths and overwrite settings apply. Boot's
`addResources=true` continues to serve source directories directly.

Filtered resources, ambiguous destinations, externally modified output and unsupported
plugin configurations use Maven's own processing. Reclazz advises running
`mvn resources:resources` once per edited file. Maven retains output after its
source is deleted. A clean build removes the stale copy.

Repeated `prepare-agent` calls reuse one identical Reclazz argument already in
the selected property (`argLine` by default, or `propertyName`). Quote syntax is
decoded for comparison; the existing property text, other Java agents and JVM options
are preserved. A different jar path/version/options, multiple Reclazz flags or
unbalanced quotes fail the goal without overwriting the property. Remove the
manual Reclazz flag and let the goal supply it, or align its jar path and options
with the plugin configuration. `reclazz.skip=true` bypasses preparation as before.

Recognition covers the resolved jar path plus `reclazz-agent.jar` and
`reclazz-agent-<version>.jar` names (version starts with a digit, classifiers
allowed). It does not inspect renamed jars at other paths, environment variables,
`@argfiles` or unresolved property references. Option order and equivalent paths
are not normalized, and separate properties later combined by a launcher are
outside this check. Keep a single attachment source in those cases.

The plugin coordinate is `com.onurkat.reclazz:reclazz-maven-plugin`; select a
published version or use the local-build instructions above. Its sources are in
`maven-plugin/`; this repository builds with Gradle, so the Maven plugin is built
with Maven separately (`cd maven-plugin && mvn install`) and published on its
own. The no-plugin wiring above needs the Java agent artifact but not the Reclazz Maven plugin.

## Opt-in whole-reactor safety

The `safe-build` goal (published plugin versions since 1.4.0) can wrap a **complete
child Maven invocation** in an acknowledged named BUILD hold. This is a separate
entrypoint, not a lifecycle execution and not a change to `prepare-agent` or plain
`mvn compile`. Configure it on the reactor root (no `<executions>`):

```xml
<plugin>
  <groupId>com.onurkat.reclazz</groupId>
  <artifactId>reclazz-maven-plugin</artifactId>
  <version>1.16.2</version>
  <inherited>false</inherited>
  <configuration>
    <mcpJar>${project.basedir}/tools/reclazz-mcp-1.16.2.jar</mcpJar>
    <mavenExecutable>/absolute/path/to/mvn</mavenExecutable>
    <buildArguments>
      <argument>--offline</argument>
      <argument>verify</argument>
    </buildArguments>
  </configuration>
</plugin>
```

Set `RECLAZZ_VERSION` to the installed protocol 2 plugin version and invoke the goal alone from the reactor root:

```text
mvn com.onurkat.reclazz:reclazz-maven-plugin:"$RECLAZZ_VERSION":safe-build -Dreclazz.portFile=.reclazz/agent.port -Dreclazz.owner=builder-alice
```

Do not bind it to a phase, combine it with other outer goals/phases, invoke it
from a child module, or put `safe-build` in `buildArguments`. These uses are
rejected; earlier outer phases, if incorrectly combined, may already have run
before Maven reaches the rejection. The supported invocation above has no outer
compilation. This goal has no default lifecycle phase and runs as an aggregator.
The `mcpJar` is the standalone MCP jar (`reclazz-mcp-<version>.jar`), a
[GitHub release](https://github.com/onurkat/reclazz/releases) asset.

Configure `mcpJar`, `portFile`, `owner` and a nonempty `buildArguments` list. For a legacy protocol 1 agent you may supply its numeric `port`.
`reclazz.timeoutMs` defaults to 5000 and limits acknowledgements, not compilation.
`mavenExecutable` defaults to `mvn`; set it explicitly for a wrapper or another
installation. Arguments are separate argv entries, preserving spaces without a
shell. Include child settings, profiles, `-f`, properties and repository options
explicitly: outer CLI configuration is not automatically forwarded. The MCP jar
is a local standalone artifact, not a new Maven plugin runtime dependency.

The wrapper waits for an owned `started` acknowledgement before launching Maven,
and for `ok` only after the **entire selected reactor** exits zero. Any compiler
failure, including a later module failing after an earlier module wrote classes,
keeps the hold. Ownership rejection, offline Java agent or missing acknowledgement
fails the goal. Retain the owner printed by the wrapper and rerun the complete
repaired build with that same owner; never share it across concurrent builders.
Use `VERIFY`/`reclazz_verify_batch` afterwards: build success is not reload proof.

Only synchronous child build outputs on the selected Java agent are covered. Outer
configuration/extensions, external writers, unselected reactor modules and
asynchronous child work are not covered. There is no rollback or atomicity claim.
The API target is Maven 3.9.9; the real reactor acceptance is run with the installed
Maven version and recorded in the handoff. Windows acceptance is separate.
