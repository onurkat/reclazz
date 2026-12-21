# Reclazz on SAP Commerce

## Install from Marketplace

1. In IntelliJ IDEA, open **Settings → Plugins → Marketplace**, search **Reclazz** and choose **Install**. Restart IntelliJ if prompted.
2. Open your SAP Commerce project. The setup wizard opens on first use. Choose **Tools → Set Up Reclazz** to reopen it.
3. In the wizard, choose **Install Reclazz** to add the bundled Java agent. You can also enable the project and choose **Install Java Agent** under **Settings → Tools → Reclazz**.
4. Follow the setup check: if it reports different wrapper options, regenerate them with `ant server`, then restart the development server. To set it up without the wizard, follow the [manual setup](#enable-it-from-the-shell).
5. Choose **Check setup**. Once the Java agent connects, change an existing method, compile with your usual build, and repeat the same application action.

It worked when the running server returns your changed result without another restart. The check reports suggested fixes; it does not silently repair them.

[Install from Marketplace](https://plugins.jetbrains.com/plugin/33498-reclazz) · [Türkçe kurulum rehberi](https://reclazz.com/tr/sap-commerce-kurulum/)

## Manual setup without the wizard<a id="enable-it-from-the-shell"></a>

Use these steps when you prefer to edit the server's startup properties yourself,
or when the server is set up without IntelliJ IDEA (a terminal, a headless
machine, an AI assistant). They do by hand what **Install Java Agent** does.
`HYBRIS_HOME` below is the full path of your installation's `hybris` directory.
Reclazz is for development servers only; these lines stay on your machine.

**Why the properties, not wrapper.conf.** A SAP Commerce server starts through the
Tanuki wrapper, and `tomcat/conf/wrapper.conf` is generated: a `-javaagent` line
added there by hand disappears, with no error, the next time `ant` regenerates
it. The platform's own `tomcat.javaoptions` (normal start) and
`tomcat.debugjavaoptions` (debug start) are copied into the generated
configuration, so a Java agent written there survives every regeneration.

**Two commands.** The Java agent jar does steps 1 to 4 itself (Java 17 or newer
on the `PATH`): it copies itself to the fixed path, finds the properties file the
server reads last, appends itself to both properties with a backup, runs
`ant server` and checks the generated `wrapper.conf`.

```bash
curl -fL --create-dirs -o ~/.reclazz/agent/reclazz-agent.jar https://github.com/onurkat/reclazz/releases/latest/download/reclazz-agent.jar
java -jar ~/.reclazz/agent/reclazz-agent.jar install /path/to/hybris --auto-compile --ant
```

On Windows (Command Prompt):

```bat
curl -fL --create-dirs -o "%USERPROFILE%\.reclazz\agent\reclazz-agent.jar" https://github.com/onurkat/reclazz/releases/latest/download/reclazz-agent.jar
java -jar "%USERPROFILE%\.reclazz\agent\reclazz-agent.jar" install C:\path\to\hybris --auto-compile --ant
```

Then start the server (step 5). `check` in place of `install` reports what still
keeps the Java agent out of the next start, and `uninstall` removes it. Without
`--ant` it prints the `ant server` command instead of running it; `--dry-run`
shows what it would write. A `-javaagent` line you already wrote by hand stops
it; `--replace-manual` moves that line into the managed block and keeps its Java
agent options. It writes the same marked block as **Install Java Agent**, so
IntelliJ IDEA manages the result. The steps below do the same by hand.

### 1. Put the Java agent jar at a fixed path

The server reads the jar at every start, and a missing jar stops the JVM from
starting at all. Do not point the server at the IntelliJ plugin directory: its
name changes with every IntelliJ version. Use `~/.reclazz/agent/reclazz-agent.jar`
(Windows: `%USERPROFILE%\.reclazz\agent\reclazz-agent.jar`).

- **With the IntelliJ plugin installed**, copy its bundled jar there. The plugin
  keeps this copy up to date when the plugin is updated. The bundled jar is at
  `reclazz/agent/reclazz-agent.jar` inside the IDE's plugins directory:

  ```
  macOS    ~/Library/Application Support/JetBrains/IntelliJIdea<version>/plugins/reclazz/agent/reclazz-agent.jar
  Linux    ~/.local/share/JetBrains/IntelliJIdea<version>/plugins/reclazz/agent/reclazz-agent.jar
  Windows  %APPDATA%\JetBrains\IntelliJIdea<version>\plugins\reclazz\agent\reclazz-agent.jar
  ```

- **Without IntelliJ**, download the latest release jar to the same path. Each
  GitHub release carries the agent as `reclazz-agent.jar` too, so this link
  always gives the latest version under the name the server expects:

  ```bash
  mkdir -p ~/.reclazz/agent
  curl -fL -o ~/.reclazz/agent/reclazz-agent.jar \
    https://github.com/onurkat/reclazz/releases/latest/download/reclazz-agent.jar
  ```

  On Windows (Command Prompt):

  ```bat
  mkdir "%USERPROFILE%\.reclazz\agent"
  curl -fL -o "%USERPROFILE%\.reclazz\agent\reclazz-agent.jar" https://github.com/onurkat/reclazz/releases/latest/download/reclazz-agent.jar
  ```

  To update later, run the `curl` line again.

  The same jar is on Maven Central as `com.onurkat.reclazz:reclazz-agent` (1.16.0 there until early January 2027; 1.16.4 is on the GitHub release),
  and each GitHub release has a `.sha256` file to check it against. If you
  install the IntelliJ plugin later, it replaces this copy with its own matching version.

### 2. Find the properties file the server reads last

Open `HYBRIS_HOME/config/local.properties` and look for `hybris.optional.config.dir`
(the environment variable `HYBRIS_OPT_CONFIG_DIR` sets the same directory and takes precedence).

- **Not set:** edit `local.properties`.
- **Set:** files named with a two-digit number, such as `10-local.properties`, in that directory are read after
  `local.properties`, in name order, and a later file overrides an earlier one.
  Create `95-local.properties` there (the file the plugin uses) and edit that.
  Files with other names, such as `reclazz.properties`, are ignored.

Before editing, note the current values of `tomcat.javaoptions` and
`tomcat.debugjavaoptions`. The last file that sets a property decides its value;
when no file in `config` sets one, the platform default in
`HYBRIS_HOME/bin/platform/project.properties` applies.

### 3. Append the Java agent to both properties

Write both properties with their current value followed by the Java agent.
Append, do not replace: `tomcat.debugjavaoptions` carries the JDWP flags
(`-Xdebug`, `-Xrunjdwp:...`), and dropping them breaks debugging. Each line
gets exactly one `-javaagent:...reclazz-agent.jar`.

With the SAP Commerce 2211 defaults, `tomcat.javaoptions` is empty and the
result looks like this (use your own absolute path; `~` is not expanded here):

```properties
tomcat.javaoptions=-javaagent:/Users/you/.reclazz/agent/reclazz-agent.jar=autoCompile=true
tomcat.debugjavaoptions=-Djava.locale.providers=COMPAT,CLDR -Xdebug -Xnoagent -Xrunjdwp:transport=dt_socket,server=y,address=8000,suspend=n -javaagent:/Users/you/.reclazz/agent/reclazz-agent.jar=autoCompile=true
```

On Windows write the path with forward slashes, for example
`-javaagent:C:/Users/you/.reclazz/agent/reclazz-agent.jar=autoCompile=true`:
a backslash is an escape character in a properties file.

`autoCompile=true` makes the Java agent compile each Java file you save, so a Java
edit needs no `ant build`. Leave it out to keep compiling with `ant build`. Other
options are listed in [Java agent arguments](usage.md#agent-arguments).

`platform=hybris` and `hybrisHome=` are optional under `hybrisserver.sh`: the
Java agent detects SAP Commerce from its own `HYBRIS_BIN_DIR` startup property.
Set `hybrisHome=` for a JVM started another way or an intentional override;
a conflict warns but preserves that override. Reinstall omits it only from
the managed Tanuki line; direct IDE launch and attach keep it. Other options
remain startup defaults before an IDE connects and while it is absent.
On JetBrains Runtime or DCEVM add
`-XX:+AllowEnhancedClassRedefinition` after the flag for full structural
reloads; on JDK 24 and newer add `--sun-misc-unsafe-memory-access=allow` so
appending an enum constant keeps working (do not add it on a JDK older than
23: the launcher refuses to start).

The path in these lines is specific to your machine, so keep the change out of
version control (a per-developer config layer or an untracked `local.properties`).

### 4. Regenerate the wrapper configuration

A restart alone does not read the new properties; `ant server` copies them into
the wrapper configuration first:

```bash
cd ${HYBRIS_HOME}/bin/platform
. ./setantenv.sh
ant server
grep -c reclazz-agent tomcat/conf/wrapper.conf tomcat/conf/wrapper-debug.conf
```

Each file should report `1`. A `0` means the properties were written to a file the
server does not read (step 2). On Windows run `setantenv.bat` and `ant server` in
the same directory, and check the two files with `findstr reclazz-agent`.

### 5. Start the server and confirm the Java agent loaded

```bash
./hybrisserver.sh          # or ./hybrisserver.sh debug for tomcat.debugjavaoptions
```

On Windows use `hybrisserver.bat`. The console shows, with your own times:

```
[Reclazz] [10:42:01] [INFO] Agent loaded via -javaagent (premain)
[Reclazz] [10:42:09] [ OK ] Reclazz is active. Watching for changes...
```

Without the first line the Java agent was not loaded: repeat step 4. The second
line appears when file watching begins, usually within about 30 seconds of the
first by default. Edit only after it appears. The Java agent also writes its status port
to `HYBRIS_HOME/.reclazz/agent.port`; IntelliJ IDEA and the MCP server connect
through that file.

### 6. Make your first reload

1. Call an endpoint of a custom extension, an OCC controller for example, and
   note its response.
2. Change the text an existing method of that controller or its service returns.
3. With `autoCompile=true`, save the file and wait for `Compiled ...` and then
   `Reloaded ...` in the console. Without it, run `ant build` in
   `HYBRIS_HOME/bin/platform` and wait for `Reloaded ...`.
4. Call the endpoint again. It returns the new text and the server did not restart.

**IntelliJ IDEA with a manual setup.** Tick **Enable Reclazz in this project** in
**Settings → Tools → Reclazz**. The **SAP Commerce** section shows "Java agent
added by hand in local.properties" (or the file you edited). Once the server
runs, IntelliJ IDEA connects through `agent.port`, and **Test connection**
confirms it. To let the plugin manage the line from then on, choose **Let Reclazz
Manage It**: it removes your `-javaagent` option, keeps the other options on that
line, backs the file up first (`.reclazz-bak`, or `.reclazz-bak.N` when an older
backup is there) and writes the managed block. Run
`ant server` and restart afterwards.

**To remove it,** delete only the `-javaagent:...reclazz-agent.jar...` part from
both properties, leaving the other values, then run `ant server` and restart.

## Command-line setup for AI assistants



This is the SAP Commerce (Hybris) counterpart of
[for-ai-agents.md](for-ai-agents.md): how an AI assistant working on a Hybris
project enables Reclazz from the shell, verifies it, and keeps its edit-run loop
hot instead of restarting a server that takes minutes to come up. The setup itself
is the [manual setup](#enable-it-from-the-shell) above; every Java agent argument
is in [usage.md](usage.md#agent-arguments).

For application-level proof, see [what we test live on SAP Commerce](sap-commerce-live-tests.md):
the default suite, separate opt-in profiles, their repeatability and the
areas that still need live acceptance.

## Reload populator directive XML

An existing exact, eager `ModifyPopulatorList` can replay same-target `add`/`remove`
edits. Changing its `list` target still needs restart: SAP Commerce records no original
removal position, even when its remove-null operation removed a null element.
The old converter's list cannot be reconstructed exactly from that directive.

An exact, eager `ListMergeDirective` with literal local bean references can change its added bean and its
`beforeBeanNames`/`afterBeanNames` positions for one fixed `depends-on` target,
either an already-created List singleton or a converter's `populators` property. The existing addition
must be uniquely identifiable. On a list that other directives also target, Reclazz
rebuilds the list in the order the directives applied at startup, when it observed
all of them in one bean factory through one processor kind; otherwise the save
keeps the restart concern naming the other directive.
An already-present candidate or unsupported target
keeps the restart concern. Directives written with `parent="modifyPopulatorList"` or
`parent="listMergeDirective"` are handled like those declared with the class. Subclasses, lazy
directives, FactoryBean list products, target metadata changes, field/nested targets and
value/class-based positions remain restart-only. A newly added directive applies to an
already-created list unless another directive changes the same list.
Deleting a directive that only added a populator takes the populator back out of
its converter when no other directive changes that list and no converter extends
the target with `parent=`. See [the detailed limits](usage.md#sap-populator-and-list-merge-directives).

Changing the `class` of a populator that converters hold in their `populators` list
keeps each converter: the new populator takes the old one's place in the list, and
populators that directives added at startup stay, as after a restart. This applies when
a converter holds the populator only in that list, references it from a `<list>` in its
XML, and starts with SAP Commerce's own converter callbacks. A converter with its own
startup code, or one that also holds the populator in another field, is recreated or
keeps the restart concern as before. A converter list edit also keeps the restart when a
directive on one of its parent converters applies to it, or when another converter
inherits its list with `parent=`. Editing a `configurablePopulatorModification` or a
`mapMergeDirective`, or redirecting an alias one of them uses, keeps the restart: they
changed their target once, at startup. So does editing a configurable populator that a
`configurablePopulatorModification` changed.

## Check setup before troubleshooting

In IntelliJ, open **Settings → Tools → Reclazz → Check setup**. The read-only
check lists each result and its suggested fix: effective normal/debug Reclazz
options, generated wrapper arguments, preserved debug flags, Reclazz jar version,
server JDK and required flags, other Java agents and watched extension names. When the
Java agent is reachable it also shows the running version and a DOCTOR summary.
A stopped server is reported as skipped; it does not prevent the file checks.

After **Install Java Agent** or **Reinstall**, the success message appears immediately
and the same setup check runs automatically. A follow-up notification reports
its summary. A wrapper mismatch suggests `ant server`;
an unrelated properties-file edit alone does not require rebuilding. Apply the
suggested fixes and check again. The check does not install or repair anything.

## Reload one storefront instead of the server

A few storefront changes only take effect when the web application starts:
its `WEB-INF/web.xml` (a new filter or mapping), the Spring XML of its web
contexts under `WEB-INF` when a change there cannot be applied live, or a
class of the storefront web extension whose shape the running JVM cannot
change, such as a new superclass. Reclazz still says these need a restart. When the change belongs to
exactly one running web application, it also says which one, for example:

```text
Reloading only the web application /yacceleratorstorefront applies it in a few seconds without a restart (its sessions end): reclazz_webapp_reload /yacceleratorstorefront.
```

In IntelliJ IDEA, click **Reload only /yacceleratorstorefront now (its sessions end)** under that
line in the Reclazz Reload Log; the result appears on the next line. An AI
assistant can ask for it with the MCP tool `reclazz_webapp_reload` (`path`
`/yacceleratorstorefront`) or the `WEBAPP reload` command of the
[status protocol](protocol.md#reloading-one-web-application).

In one test on an isolated SAP Commerce 2211 installation, we changed the
superclass of an Electronics storefront class and called
`reclazz_webapp_reload` for `/yacceleratorstorefront`. The tool’s `millis`
field showed 1,949 ms (about 2 s) for that reload.

The JVM, the core Spring context and the other web
applications keep running. The storefront's sessions end, so logged-in users
and session carts are gone. HAC and Backoffice are never reloaded, and Reclazz
never does this on a save.

## Spring Security XML access rules

For a successfully observed local security XML file containing one `security:http`
group, saving only its `intercept-url` access expressions can replace the served
chain without restarting SAP Commerce. The candidate is built in a child context
with the owning live context as parent; authentication services retain their
existing identities. The servlet keeps its original `FilterChainProxy`, and only
the exact owned chain slot changes. Other files' chains retain their order and
identity. A failed candidate or proxy publication keeps the previous policy.

Ownership comes from native namespace component events, not generated bean-name
suffixes. Unobserved files, multiple http groups per file, matcher/route changes,
authentication changes and other XML changes require restart. The focused native
proof uses stateless HTTP Basic, an ant matcher and expression authorization;
this does not claim OAuth, external identity-provider or method-security reload.

Live Spring bean definitions and the native chain-list bean remain as booted.
Consequently, `getBean` of a generated chain name still returns the boot object
until restart. Reclazz separately records the parse currently served by the proxy
so unchanged saves and repeated A→B→A edits compare with the active policy. The
child stays open while served and is closed after replacement or owner shutdown.

## Adding an ordinary XML bean with initialization

Append a new ordinary singleton bean to a Spring XML file already loaded by its
owning context. Its class must already be visible there. Spring's native
`getBean` performs `InitializingBean.afterPropertiesSet` and an XML `init-method`;
Reclazz does not invoke those callbacks itself. An identical save retains the
same initialized object. If native creation fails, its singleton and definition
are removed so a corrected save can retry. This does not undo arbitrary external
side effects performed by application callbacks.

A new bean only asks for a restart when something running could have received it at
startup: a created bean that takes its type by injection (including lists, maps and
XML `autowire`), a registry that looked beans of its type up when it started, also
through an inherited startup method (the CMS restriction and Solr type registries and
OCC's field mappers do), an AOP advisor or `@Aspect`, a `mapMergeDirective`, a controller, an
`@EventListener` method, or a listener or post-processor. A new populator, converter,
service or facade wired by name, which is most of what projects add, applies with no
restart note. A single injection point that already chose among several beans by name
is not affected unless the new bean is `primary` or has that name.

A new OCC `FieldSetLevelMapping` bean applies as at startup: the standard
`DefaultFieldSetLevelHelper` of every context that sees it rebuilds its level table from
all mappings, in the order SAP Commerce collects them, and `fieldSetCache` is cleared.
A level the new mapping shares with an existing mapping for the same DTO is joined the way
SAP Commerce joins it. A custom helper, a mapping whose `levelMapping` is merged with a
parent or is not an inline map, or a missing `fieldSetCache` keeps the restart note.

BeanPostProcessor, BeanFactoryPostProcessor, FactoryBean, SmartLifecycle,
DisposableBean, destroy-method and non-plain construction remain unsupported for
this path. Event-listener initialization retains the separate restrictions below.
Existing lifecycle property edits retain their previous guards or recreation
path. This does not add delivery of new Java classes or expand the default live
suite. The focused SAP Commerce proof covers a precompiled InitializingBean and
an existing consumer's lookup in the captured master request context; init-method
is covered by focused Spring tests.

## Changing future XML definitions

An existing prototype recipe in an actually loaded local Spring XML resource can
change without destroying or re-injecting an existing singleton consumer. Old
prototype objects keep their values. Only a later native `getBean` constructs and
initializes from the new recipe; a later creation failure leaves that accepted
recipe in place until a corrected save. There is no atomic switch for in-flight
requests, and prototype cleanup remains the caller's responsibility.

For a singleton Spring records as uncreated, `depends-on` and `autowire` edits can
change its first native creation policy without creating it during reload. Once
created, these policy changes require restart and preserve the existing object
and dependency graph. Primary/candidate/lazy flag edits retain their guards.

Removing an unused, unreferenced singleton removes its definition on save, and
destroys it if it was created, when nothing still holds it: no bean depends on it,
none took it by type, no registry collected its type at startup and no
post-processor may have registered it somewhere. A new job, populator, DAO or
service removed again usually qualifies. Other removals retain their definitions
and restart guidance, for example a bean a registry collected (an OCC field-set
mapping), a list directive, a prototype, or a bean whose reference ownership is
unverified. Editing a warmed singleton FactoryBean's XML properties or compatible
implementation class refreshes its product and supported direct XML consumers;
other FactoryBean recipe changes still require restart.

The focused prototype and cold-policy SAP Commerce evidence uses Spring 6.2.12
in the real core context with synthetic precompiled fixtures. Isolated tests also
cover Spring 5.3.39, 6.1.14 and 7.0.10. These paths do not refresh the entire
context or expand the live suite.

## Updating a simple XML configuration placeholder

A SAP Commerce property-file save can update an already-created plain singleton
whose XML scalar property is exactly `${key}`. The setter receives the current
native Config value, with Spring's existing scalar conversion; the bean and its
raw definition remain in place. A second change to the key updates the same bean.
Only unchanged, successfully captured local XML and its actual owners are used.

This path does not recreate beans, initialize lazy singletons or replay lifecycle,
FactoryBean, infrastructure or listener registrations. Constructor/factory values,
composite/default/nested placeholders, SpEL, collections and key deletion are outside
this path. A setter failure names the key and bean in restart guidance; Config may
already hold the new value. Native configuration acceptance is independent. A later
save with no changed property values retries eligible placeholders from that file
using native values, without storing pending keys. Setter side effects cannot be
undone and setters should tolerate another invocation. No default-suite expansion
is implied by the focused master-context proof.

Changing an existing key in `local.properties` also updates singleton fields and
public JavaBean setters annotated with `@Value("${key}")`, or with
`@Value("${key:default}")` and a plain text default, when their factory uses
the standard SAP Commerce placeholder configurer. The factory converts the effective Config
value to the member’s scalar type. Check the receipt for the bean and member.
Save again to retry a failed assignment. Removed keys, defaults containing a
placeholder or an expression, nested expressions and constructor injection
require a restart. See [property reload scope](usage.md#property-changes-keep-the-last-working-values).

## Removing an interceptor mapping

Remove the mapping and its interceptor bean from the watched Spring XML. You can
delete the interceptor class in the same save. Reclazz unregisters the mapping
from the tenant’s interceptor registry. Save an affected model again to verify
that the interceptor no longer runs. If removal fails, Reclazz restores the mapping.

## Adding a plain XML event listener while running

A newly added public class directly extending SAP Commerce's
`AbstractEventListener` can be registered by saving a Spring XML file that was
successfully loaded by the owning context. The class must already be visible to
that context. Add a singleton bean with explicit `tenantService` and
`clusterService` references to those existing native services, or with
`parent="abstractEventListener"`, the platform template that sets them, as projects
usually write it. Spring performs
its ordinary context injection, inherited initialization and listener registration;
Reclazz does not add a second EventService registration. Saving the same XML
again retains the listener and delivers each fresh event once.

This path is limited to a class with an empty no-argument constructor and no
annotations; a static initializer such as a logger is fine. Fields, setters and helper methods are allowed, as only the
constructor and setters run when the listener is created. Extra properties must be
literal values or references to beans that already exist. Custom constructors and
field initializers, lifecycle overrides, annotated callbacks, init/destroy methods,
application advice, parents other than the platform template, factory construction
and edits to existing listener dependencies retain restart guidance. A
processor that returns a proxy is refused; failed creation removes the exact
object registered by Spring, even if a later processor throws before `getBean`
returns.

You can remove the XML bean and its class in the same save. For a listener added
this way, Spring stops delivering events to that singleton in its owning context.
Other registered listeners, including instances of the same class, keep receiving events. If
removing the definition fails, the original registration is restored and each
fresh event reaches it once. Removal requires the original definition, the
same live singleton, identity-based equality, and an active registration in
that context. On a running SAP Commerce tenant, deleting an eligible eager
listener created at startup also stops its callbacks. You can switch to another
eligible compiled listener class under the same bean ID. The next event reaches
only the replacement. Other consumers of the original singleton, a shared
registration, or a custom lifecycle require a restart.

The opt-in SDK regression uses the installed SDK without changing a running
installation:

```bash
python3 scripts/test-sap-events-xml-sdk.py "$HYBRIS_HOME" --agent /abs/path/reclazz-agent.jar
```

Its tenant and cluster service proxies are isolated mechanics controls; real
native delivery requires a live tenant. The native experiment uses genuine
services and EventService delivery, with a restart-needing control run without the Java agent and
an identical-second-save check. It does not add a default live-suite scenario.

## Persisted validation constraints after ImpEx

The ImpEx watcher compares the persisted count and latest modification time of
`AbstractConstraint` (including its subtypes) and `ConstraintGroup` before and
after a finished import without errors. When either changes, it reloads the
native validation engine once and reports why. Unrelated imports do not reload
it. This is part of the watcher behavior; there is no separate refresh flag.
The reload affects the service as a whole and is not atomic with concurrent
validation requests. A reload failure keeps the successful import result and
adds a pending validation-engine concern; a later successful reload clears that
concern, leaving other pending reasons intact.

- Explicit `modifiedtime` writes can hide a constraint change; reload the engine manually.
- Same-tick changes that preserve both count and maximum time can be missed.
- A native query/service failure reports that refresh was skipped; the data import can still succeed. Check native validation and reload manually if needed.

## The human one-click alternative

A developer in IntelliJ does not do any of the above by hand: with the Reclazz
plugin installed, **Tools > Set Up Reclazz** (or **Install Java Agent** in
**Settings > Tools > Reclazz**) writes exactly these properties into the right
config layer (`95-local.properties` when an optional config directory exists),
preserves existing values, adds the JDK flag only when the
server's JDK needs it, and reminds you to run `ant server`. The [manual setup](#enable-it-from-the-shell)
is for anyone who prefers to edit the properties, an AI assistant or a headless environment.

## Verify it attached, and the edit-run loop

The Java agent writes its status port to `${HYBRIS_HOME}/.reclazz/agent.port` once the
server is up. Check it machine-readably with the
[MCP server](mcp-server.md), pointing it at the Hybris home:

- `reclazz_status` with `hybrisHome` set reports attached, Java agent version and
  health.
- After `ant build`, `reclazz_scan` nudges a reload instead of waiting for the
  next poll; `reclazz_pending` lists what still needs a restart.

The loop on Hybris:

1. Edit a `.java` file in an extension.
2. With `autoCompile=true`, save the file: the Java agent compiles and reloads it.
   Without it, run `ant build` (or let the IDE compile) and the Java agent hot-swaps the changed classes.
3. Exercise the endpoint or backoffice. Only restart for what `reclazz_pending`
   reports (a changed superclass or a new extension). When the change belongs to
   one storefront, `reclazz_webapp_reload` can
   [reload only that storefront](#reload-one-storefront-instead-of-the-server).

Java sources held by a compilation failure are tried once more after successful
beans.xml/items.xml codegen admits its generated classes. Saving the Java and XML
files together needs no second Java save; a failed retry stays held until another
save or successful codegen.

Hybris-specific saves also reload without a restart: `*-items.xml` and
`*-beans.xml` regenerate and reload their models and DTOs (`autoCompile=true`),
changed properties and log levels reach the running server, `.impex` files import
on save with `autoImpex=true` (a REMOVE header is refused unless
`impexAllowRemove=true`; only a saved change to a file's bytes imports it, and ImpEx files
that arrive with a folder from a git checkout, stash or move, or more than three at once,
are listed in a warning instead of imported), and interceptor
registrations and backoffice labels are restored. A new items.xml attribute still
needs its database column: by default Reclazz prints a reminder to run
**HAC > Update Running System** with a link based on the configured HTTPS port and HAC webroot.
If the location is unavailable, the reminder labels the default URL. With `autoUpdateRunningSystem=true` it runs that
schema-only update itself (add columns, no data, never drop) so the attribute is live
without the manual click. That option runs DDL on the live database, so it is opt-in and
for development only. With it, a saved locales file also writes the names it keys onto
the types (what Backoffice shows), only those keys rather than the whole "Localize
types" step. A property added to a WsDTO shows in OCC responses after the regen.

A full build that includes `beans.xml` prepares a baseline so subsequent eligible DTO edits compile only the changed DTOs. This includes removing a private generated property with its matching getter and setter, even when another property is added in the same save. A possible caller in ordinary or unchanged generated source sends the edit through the full native build. In the tested SAP Commerce runtime, a warmed Spring-managed Jackson mapper omitted the removed property, and Spring and Apache BeanUtils stopped exposing it. Adding the same property back made it visible again to all three. A precompiled caller of the removed getter received `NoSuchMethodError`. Raw Groovy reflection could still find the old getter until restart. If a whole DTO disappears from native generation, clean the generated sources, modelclasses and models.jar, verify its absence, then restart. An `items.xml`-only save clears the old baseline and prepares its replacement after bytecode admission, alongside the native schema update. An edit during preparation or a failed verification sends the next DTO save through the full build. The receipt reports the class count or explains why the full build ran. Opt-in schema updates report elapsed time and use a worker-owned transaction on HSQLDB. A new SET relation whose generated accessors are unavailable requires a restart.

When you add a value to a static enum in `items.xml`, the generated Java constant
uses capitals and the SAP Commerce code keeps the spelling from XML. To persist
the value, set `autoUpdateRunningSystem=true` or run **HAC > Update Running System**
after saving. If you save its localized label at the same time, check the label
after the update creates the value.

After an SAP Commerce property save, the receipt identifies the keys applied to Config. Per-request Config reads see the new values. An existing consumer that cached a value at startup can keep the old value. Supported XML scalar setters report their own refresh.

Business-process actions (`AbstractProceduralAction`, `AbstractSimpleDecisionAction`)
are prototype-scoped beans the process engine resolves at each transition, so editing an
action body takes effect on the next step with no restart: the next resolution is a fresh
instance of the reloaded class. The same holds for a cronjob performable on its next run.

## Drop-in AGENTS.md recipe

Paste this into the Hybris project's `AGENTS.md` so the AI assistant that works on it
keeps using hot reload. Replace the paths with the project's own.

```markdown
## Hot reload with Reclazz (SAP Commerce)

This project runs its SAP Commerce server with the Reclazz Java agent attached
(wired into tomcat.javaoptions with autoCompile=true), so a running server
picks up changes without a restart. Prefer this loop over restarting: a
restart costs minutes. The reclazz MCP server is configured with
--project-dir ${HYBRIS_HOME} (its .reclazz/agent.port is found automatically).

Apply a Java change while the server runs (autoCompile=true, no ant):
1. Call reclazz_await_reload with action checkpoint. Keep the returned
   sessionId, subscriptionId and cursor. Do this before saving.
2. Edit and save the source file in the extension.
3. Call reclazz_await_reload with action wait, the three values from step 1
   as sessionId, subscriptionId and afterCursor, the absolute .java path as
   filePath and the class's binary name as ownerClassName.
4. Act on the status:
   - applied: the exact compiled bytes were loaded. Exercise the endpoint or
     run the test; applied alone does not prove behavior.
   - compile_error: read the diagnostics (file and line), fix the code and go
     back to step 1. The server keeps running the last good code.
   - held: automatic reload is paused or a BUILD is open; finish or release it,
     then wait again with the same checkpoint.
   - restart_required or refused: the change cannot be applied live; tell the
     user and check reclazz_pending.
   - timeout or unavailable: not a success. Check reclazz_status and
     reclazz_diagnose with className before retrying.
5. Do not restart the server for anything that reached applied.

If you must compile with ant instead:
1. Call reclazz_build with state started and a unique owner token; require
   it to be acknowledged before compiling.
2. Run `cd ${HYBRIS_HOME}/bin/platform && ant build`.
3. Call reclazz_build with the same owner and state ok on exit zero, or state
   failed otherwise. Classes from a failed or half-finished build are not
   loaded.
4. Confirm each changed class with reclazz_verify (className and the
   lower-case SHA-256 of its compiled .class file); only status applied
   counts. Then exercise the endpoint or test.

For *-items.xml / *-beans.xml changes the Java agent regenerates and reloads the
models; a genuinely new attribute needs HAC > Update Running System for its
column. Restart only for what reclazz_pending reports (a changed superclass or
a new extension). When Reclazz names one storefront web application for the
change, reclazz_webapp_reload with that path reloads only that storefront
instead. If the Java agent is not attached, it was added to
tomcat.javaoptions and needs `ant server` then a server restart to take effect.
```


### Opt-in new item type

With `autoUpdateRunningSystem=true`, Reclazz picks up one new `generate=true`
item type live through native generation and the schema-only update. The
`items-new-type-attempt` profile proves the generated Model and Jalo, deployment
31992/table, typed create/save, detached requery and a separate committed JDBC
read without replacing the running JVM. This covers existing behavior.

Run the outer driver `scripts/test-sap-items-live.py --new-item-type --runs 1`
with `--fixture-manifest <reviewed JSON path-to-SHA256 manifest>`,
`--restore-repo <normal checkout>` and `--lock <collab installation lock>`.
Select the disposable install with `RECLAZZ_SAP_HOME` and `RECLAZZ_SAP_BASE`.
The manifest contains the exact normal fixture source membership from the shared suite contract, including any
reviewed edits. The mode takes eight complete stopped snapshots, including
concrete generated Jalo sources, and restores the database, config, bootstrap,
native outputs, fixtures, original Java agent setup and links. It then proves the new
type/table/classes absent in a fresh normal boot. Inner PASS with failed recovery
is FAIL. Never run the inner profile alone or undo its XML on a live server.
Native HAC credentials are read only from the disposable install's local config;
the recovery checks use read-only native metadata and class observations.

Default suite membership is unchanged by this mode. This bounded profile does not certify enums,
relations, incompatible edits or arbitrary schema changes. No new dependency or
production Java agent change is involved.

The pre-generation negative control inspects class resources rather than trying
to load a nonexistent class: SAP Commerce's enabled `CacheClassNotFoundRule` remembers
failed class loads. After generation the profile requires the real generated
Model/Jalo classes and rejects generic fallbacks. A class previously requested
and negatively cached before generation is outside this bounded coverage.


### Opt-in new relations

With `autoUpdateRunningSystem=true`, the existing native generation/schema path
supports the bounded one-to-many and many-to-many relation edit exercised here.
`items-new-relation-attempt` first creates two isolated generated endpoint types,
warms their model classes, then adds both relations in one XML save. It requires
new typed accessors on those same loaded classes and persisted asymmetric links
re-read detached from both ends in a separate request. The one-to-many qualifier
is `relationParent`; `owner` is inherited from SAP Commerce's base Item and is not a new
relation attribute. The many-to-many relation has its own deployment31995.

Run `scripts/test-sap-items-live.py --new-relation --runs 1` with the same explicit
`--fixture-manifest`, `--restore-repo` and `--lock` arguments as the new-item-type
mode. Set `RECLAZZ_SAP_HOME` and `RECLAZZ_SAP_BASE` to the disposable installation.
The eight-root stopped recovery is shared: database, generated sources/classes,
config and native outputs, original Java agent setup and extension links must all recover,
then experimental types/tables/resources must be absent after a fresh normal
boot. An inner PASS alone cannot pass the outer profile. Never run this inner
profile directly or undo schema changes live. Future classes are inspected by
resource lookup before generation to avoid seeding SAP Commerce's negative class cache.

This opt-in proof covers existing behavior and leaves default suite and normal
fixture membership unchanged. It does not certify arbitrary, localized, ordered,
cascading or incompatible relation edits. No production Java agent change or new
dependency is involved. Source membership comes from the shared suite contract;
do not copy a historical fixture/test count into new profile checks.

## Existing hot-folder converter references

Changing the `converter` reference of an existing `DefaultConverterMapping` in
captured Spring XML refreshes the native `ImpexTransformerTask` cache for that
owner. Both referenced `DefaultImpexConverter` beans must already be plain local
singletons, with an unchanged literal mapping prefix. Reclazz initializes a
detached native task and publishes its completed cache to the held task, retaining
the task and any static `SingletonTargetSource` proxy. Failed preparation restores
that owner's previous reference and cache; it does not retry initialization on the
live task.

The focused live proof used real native file ingestion, conversion, import and
cleanup: the reference edit produced the B row once, and an identical save followed
by another fresh file also produced B once in the same JVM. Without the Java agent,
the same edit kept using A. This proof is opt-in and does not expand the default
suite or certify the whole hot-folder configuration surface.

New/removed mappings, prefix edits, custom or lazy mappings, proxy converters,
dynamic task proxies and unverifiable collectors require a restart. This does
not reprocess a file already in flight or provide a transaction across tenants.
The local regression `scripts/test-sap-hotfolder-sdk.py` uses installed SDK sources
and proves native converter selection and row output; its standalone JVM does not
prove tenant activation, CSV import or database persistence.

## Existing file inbound adapter regex and rate

In captured Spring XML, an existing explicit-id standard
`file:inbound-channel-adapter` can accept literal `filename-regex` and positive
millisecond `fixed-rate` edits. Reclazz prepares the new pattern and trigger,
stops that adapter, updates the native objects and restarts it only if it was
running. The source, scanner, composite filter and `AcceptOnce` history remain
in place, so an already accepted file left in the input directory is not delivered
again. Failed preparation leaves the old adapter untouched; a failed start restores
the old pattern, trigger, raw settings and running state.

This boundary requires the standard default file scanner/filter chain, no custom
poller settings, and `max-messages-per-poll="1"`. Directory, filename-pattern,
fixed-delay, initial-delay, custom source/filter/scanner/scheduler, executor,
advice/transaction settings, added/removed adapters and nonliteral settings still
require restart. Generated filter/trigger names are matched through the explicit
adapter's own references, including when other XML files were loaded first.
There is no promise to reverse a file delivery already in flight or to reprocess
queued files. The default live suite and fixture membership are unchanged.

The focused SAP Commerce proof measured the two edits separately in the same JVM:
after changing A to B, fresh A/B files yielded counts `[0, 1]`, and the fixed-rate
edit changed receipt gaps from about 2000 ms to 497 to 499 ms. The control run without the Java agent
kept A and about 2000 ms. The complete stopped twelve-root setup recovered and
normal master/junit health passed. This proof used the literal A/B patterns;
inline regex flags are covered by the local real-Spring regression, not a further
live retry.
