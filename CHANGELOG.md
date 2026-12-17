# Changelog

All notable changes to Reclazz will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/).

## [Unreleased]

### Now applies without a restart

- **A new endpoint on an existing SAP Commerce OCC controller answers after the save.** Add a `@GetMapping` or `@PostMapping` method and save: it is served with its path variables, request body, `@Secured` roles and the controller's exception handling, as after a restart, and later saves edit or remove it. An added method that would change OCC's `@RequestMappingOverride` priority choice asks for a restart by name.
- **A `@PreAuthorize` or `@Secured` method added to a SAP Commerce OCC bean is checked by OCC's own security.** OCC's `<aop:config>`, its XML aspects such as the site channel check, and JSR-107 caching no longer refuse every added method with transaction, cache or security advice; an aspect that could apply to the added method still asks for a restart.
- **A `@Secured` method or endpoint added to an existing bean is checked by the application's own `@Secured` security.** With Spring Security 6 or later and secured support enabled (`securedEnabled`, or `secured-enabled` in Spring XML as in SAP Commerce OCC), the added method answers the listed roles and is denied to others, and a changed role list applies on the next call. Without that support the save asks for a restart.
- A `@PreAuthorize` or `@PostAuthorize` endpoint added to an existing controller is served and checked like the controller's other secured endpoints, also when the controller extends a shared base class or carries an application marker annotation. It used to be refused on every call until a restart.

### Fixed

- An endpoint added after startup with an unnamed `@PathVariable` or `@RequestParam` takes its name from the compiled parameter, as after a restart, in projects built with `-parameters` such as SAP Commerce. A generic request body such as `List<Item>` binds its element type. Both used to fail the request until a restart.
- A method added after startup that Reclazz cannot run through the application's own transaction, cache or security advice now asks for a restart on the save itself. The refusal used to appear only when the method was first called, after a successful save receipt.
- An added `@PreAuthorize` or `@PostAuthorize` service method is checked by the application's own security when `@Secured` or JSR-250 support is also enabled (`securedEnabled`, `jsr250Enabled`, or `secured-enabled` in Spring XML as in SAP Commerce OCC). Such a method was refused on every call until a restart.

## [1.16.4] - 2026-12-16

### Now applies without a restart

- **A removed or replaced SAP Commerce event listener takes effect on the next event.** Delete the listener bean from Spring XML and save: the next event no longer reaches it, including listeners created at startup. Change its class under the same bean ID and the next event goes once to the new class.
- **A field added to a `@ConfigurationProperties` class gets its configured value.** Add the field and its setter and save. The value from your properties is bound and existing consumers see it, nested settings included, on Spring Boot 2, 3 and 4.
- **A new `@Configuration` guarded by a property, expression or profile registers its beans.** When the condition holds, its `@Bean` methods and aliases are live after the save.
- **A deleted `@Bean` method removes its bean.** The bean and its aliases are retired when nothing else uses them.

### Clearer restart messages

- **A changed `@Conditional` on an existing configuration is named.** Editing a condition on a configuration class or a `@Bean` method used to keep the old decision without a word. The save receipt now names the declaration and asks for a restart.
- **A deleted `@Bean` that is still in use names its user.** Reclazz says which bean depends on it and asks for a restart.

### Fixed

- **OCC `fields=BASIC` and `fields=DEFAULT` stay as configured after adding nested or list fields to a DTO.** After such a save, these levels could occasionally return every field of the DTO until a restart.
- **Calls between `@Bean` methods return the Spring-managed bean.** With the agent attached, one `@Bean` method calling another in a `@Configuration` class could get a second instance. It now gets the singleton, including for configurations present at startup.
- **Validators created before a save see the edited constraints.** A Bean Validation validator obtained earlier used to keep the old rules for the edited class.
- **A `@Bean` added again after a rolled-back save registers.** If the application looked the bean up during the rollback, every later save of that bean was refused until a restart.
- **Listing Spring beans by type during a save no longer leaves a removed bean behind.** Later lookups of that type no longer fail on the removed name.
- **One failed class no longer stops the rest of a save.** The other classes from the same save are still reloaded, and failed hot swaps show in session health.
- **A Spring MVC edit that cannot be applied safely no longer blocks later saves.** Reclazz refuses that edit and keeps processing the next ones; requests in flight still finish first.
- **Java source with non-ASCII text compiles correctly** on machines whose default encoding is not UTF-8.
- **IntelliJ and AI assistant (MCP) clients connect when the launcher changes the Java user name.**
- **IntelliJ picks launch flags for the run configuration's Java version,** and warns when Java 17 or later is needed for hot reload.
- **Maven safe build works on Windows.**
- **AI assistant (MCP) tools accept numbers written as text,** and the doctor check explains common connection failures.
- **Diagnostics say more when something goes wrong:** startup failures keep their stack trace, invalid settings name the defaults still in use, and high metaspace use is reported.

## [1.16.3] - 2026-12-11

### Fixed

- **A removed interceptor stops running.** Deleting an interceptor's class, bean and mapping in one save left it running on every model save until a restart. It is now removed from SAP Commerce's interceptor registry as well, and adding an interceptor no longer reports its type as missing.
- **A value added to an enum in items.xml applies without a restart.** The new value and its localized name are live once the running-system update has created the value (automatic with `autoUpdateRunningSystem=true`, otherwise run Update Running System in HAC). Undoing the value works too.
- **An event listener removed from Spring XML stops receiving events.** A listener added while the server ran can now be removed again without a restart; other listeners of the same class keep running.

### Changed

- **A Java class saved together with its Spring XML goes live sooner,** about 1.1 s instead of 1.5 s.
- **Adding many beans in one Spring XML save is 5 times faster.** 300 beans took 38 s instead of 193 s.
- **The IntelliJ plugin uses no deprecated IntelliJ APIs.** JetBrains' compatibility check is clean on every supported IDE version.

## [1.16.2] - 2026-12-10

### Added

- **A thread dump when SAP Commerce does not finish starting.** If the server is not ready 180 s after start, the agent writes the threads and the locks they wait on to a file and names it in the console, so a stuck startup can be diagnosed without attaching a debugger. Set `startupDumpSec` to change the wait, or to 0 to turn it off.

### Changed

- **Removing many beans in one Spring XML save is up to 7 times faster.** Removing 300 beans from a large SAP Commerce project took 110 s instead of 817 s, with the same beans removed or kept.
- **The agent starts faster on large SAP Commerce projects,** about 0.5 s less on a 35-extension project.

### Fixed

- **A Spring XML save is applied once, not twice.** Two watchers reported the same save about two seconds apart, so the file was compared and logged twice.
- **A converter edited after a `modifyPopulatorList` directive was added and removed again applies without a restart.**
- **AI assistants get an answer after large changes.** When thousands of files changed at once, such as a branch switch, `reclazz_await_reload` could lose the result it was waiting for or time out. It now answers with the class's result, and says so when it cannot.
- **An interceptor without a Spring mapping no longer marks the other classes of the same save as unverified.**
- **Clearer, shorter reload output.** A change that every Spring context reports the same way is printed once with the number of contexts, and three misleading messages are corrected. The same 40 multi-file saves print 20% fewer lines.
- **The IntelliJ plugin uses current IntelliJ APIs.** JetBrains' compatibility report goes from up to 10 deprecated and 2 experimental API uses to a single deprecated call on 2025.2 and later, which has no equivalent replacement across the supported versions.

## [1.16.1] - 2026-12-10

**If you turned autoImpex on, update now.** From 1.10.0 to 1.16.0 a git checkout, stash, branch switch or folder move could import every ImpEx file in the affected folders again, including files nobody had edited. Check development data from `INSERT` rows and from types without a unique key (prices, addresses, stock levels) for duplicates, or reinitialize the development database. `REMOVE` lines were never run unless you had also set `impexAllowRemove=true`.

### Fixed

- **With autoImpex on, only a saved change imports an ImpEx file.** Files that arrive with a folder from a git checkout, stash or move, or more than three ImpEx files changing within a few seconds, are listed in one warning and not imported. Saving a file without changing it no longer imports it again, except right after a failed import, so a retry still works. An import now starts about three seconds after the save.
- **An ImpEx saved together with the items.xml that defines its type is imported.** It waits for the code generation, or is imported once more when the generation is accepted, instead of failing on a type that did not exist yet.
- **XML-declared Spring beans get the fields and setters their class gains.** An `@Value`, `@Autowired`, `@Inject` or `@Resource` member added to the class of a bean declared in Spring XML is filled on the running object, the way a restart would fill it, instead of staying null. A value that cannot be resolved leaves the object unchanged and names the member in a restart note.
- **Removing a converter, or a service together with its alias, applies without a restart,** in either order of the beans in the file.
- **Removing a DTO class from beans.xml is reported again,** with the instruction to clean the generated output and restart.
- **A Spring XML file waiting for a class it references applies itself** once the class is compiled, instead of asking you to save it again.
- **The agent starts faster on large SAP Commerce projects.** Extension discovery is indexed in parallel and cached per module group, about 2 s less on a 35-extension project.

## [1.16.0] - 2026-12-07

### Now applies without a restart (SAP Commerce and Spring XML)

- **Edit a value on a parent bean or an abstract template.** Change or add a `value` or `ref` on a bean that others extend with `parent=`, and every bean that inherits it gets the new value, in its own context and in the web contexts below it. A bean that sets the property itself keeps its own value. Removing a parent's property, collections merged with the parent's, and beans whose startup depends on the value still ask for a restart and say why.
- **Add and remove abstract templates.** A new template is registered as at startup and the beans that extend it are created after it. Removing a template together with the beans that extend it applies too.
- **Replace an SAP Commerce platform bean with an alias.** Adding `<alias name="projectService" alias="service"/>` with a bean that extends the platform one (`parent="defaultService"`) moves the name to your bean on save, and the platform maps and lists that hold that name, such as a populator map, get your bean too, exactly as after a restart. Removing the line gives the platform bean back.
- **Change the class of a core bean that web controllers use.** Controllers in a web context, including ones that take it with `@Resource(name=...)`, get the new bean when their field or setter accepts its class. When a core bean is created again for any reason, web-context beans that hold it get the new one instead of silently keeping the old object.
- **Remove a `<property>` from a bean.** The bean is created again from the saved file, as a restart would build it, and everything that holds it gets the new object. Before, the old value stayed and every later save repeated the restart note.
- **Add an OCC field-set mapping.** A new `FieldSetLevelMapping` (for example `BASIC` fields for a new WsDTO) is picked up and the field-set cache cleared, so `fields=BASIC` returns what it would after a restart.
- **New beans with constructor arguments,** such as a DAO declared with `<constructor-arg value="Product"/>`.
- **Remove a bean that was already created** when nothing still holds it: no bean depends on it or took it by type, and no registry collected it at startup.
- **Converter and populator edits.** A `populators` list written with `merge="true"` gets its parent's populators followed by its own. List directives written with `parent="modifyPopulatorList"` or `parent="listMergeDirective"` apply, a new `listMergeDirective` is added to its list, and deleting a directive takes its populator back out. Changing a populator's class keeps its converter, and the new populator takes the old one's place. Taking a populator out of a list and deleting its bean in the same save applies too.
- **A new event listener written with `parent="abstractEventListener"`,** including its own fields and service properties.
- **A recreated bean held in a plain list keeps its place** in that list.
- **A new setter and its XML value saved together.** When the XML is handled before the Java class finishes compiling, the value now waits for the class and is applied when it reloads, instead of failing with "no physical setter". A value saved before its Java setter exists is tried again once the class is reloaded with it.
- **A bean whose `parent` is in another file** no longer forces a restart when you add a bean or remove an unrelated one in the same file.

### Fewer restart notes, and the right ones

- **Adding a bean no longer reports a restart it does not need.** Every added bean used to be listed for a restart, so AI assistants restarted the server after adding a populator or a service. The note now appears only when something running could have received the bean at startup, and names it.
- **Fixing a file clears its old restart notes.** When a save of a Spring XML file applies completely, what earlier saves of that file left for a restart is no longer listed.
- **A Spring XML file that no running context loaded is left alone.** Its beans were added to whichever context came first, which a restart would not do. The save now says the file is not loaded and how to load it: import it from a loaded file and save again, which then applies live. A file added with `<import>` is watched from then on.
- **Edits a restart would apply differently now ask for one instead of applying half.** This covers SAP Commerce startup modifications (`configurablePopulatorModification`, `mapMergeDirective`, a converter list another converter inherits), registries filled at startup (OCC field mappers, AOP advisors, `@Aspect`), properties a `PropertyOverrideConfigurer` sets, and property edits on beans with a `@PostConstruct` method.

### SAP Commerce setup

- **Set up SAP Commerce from a terminal in one command.** `java -jar reclazz-agent.jar install /path/to/hybris --auto-compile --ant` does what **Install Java Agent** does, without IntelliJ IDEA: it copies the jar to `~/.reclazz/agent/reclazz-agent.jar`, adds the Java agent to both start options in the properties file the server reads last (honoring `HYBRIS_OPT_CONFIG_DIR`) with a backup, runs `ant server` and checks `wrapper.conf`. `check` lists what still keeps the agent out of the next start, and `uninstall` removes it.
- **Let Reclazz manage a Java agent line you wrote by hand.** Settings shows "Java agent added by hand in local.properties" instead of calling it missing, and **Let Reclazz Manage It** moves the line into the managed block, keeping your other options and backing the file up first.
- **A stable download link for the Java agent.** Each release also carries `reclazz-agent.jar`, so https://github.com/onurkat/reclazz/releases/latest/download/reclazz-agent.jar always downloads the latest agent under the name the server's properties expect.
- **One numbered manual setup guide** that walks through every step the **Install Java Agent** button does, including the console lines to expect and the first reload.

### IntelliJ IDEA

- **Disconnect an AI assistant.** The Connect AI assistant dialog (**Settings → Tools → Reclazz**) and the setup wizard now have a **Disconnect** button for an assistant connected to the Reclazz MCP server. It shows the file as it will be first, removes only the Reclazz entry after a backup, and leaves other MCP servers and comments as they were.
- The setup wizard no longer needs to scroll on a 1440x900 screen after an assistant is connected.

### Fixed

- **A quick second save of the same file is no longer lost.** A save that came right after a reload with nothing to do could be dropped without a message, so the server kept the earlier content.
- **A save of several Java files compiles as one.** It could compile in two parts, and the second part was checked on its own, which added a second, misleading restart note.
- **Install Java Agent on Windows writes the Java agent path with forward slashes.** In a properties file a backslash starts an escape, so a Windows path with backslashes was read wrong and the server could not find the jar.

### Also on Maven Central

- **The Gradle plugin is published to Maven Central too,** next to the Gradle Plugin Portal, so Maven Central and the sites that index it, such as mvnrepository, show the current version.

## [1.15.0] - 2026-12-02

### Now applies without a restart

- **Spring XML property edits on SAP Commerce services.** Change a property of a service that extends `AbstractService`, including children of `abstractBusinessService`, in a `*-spring.xml` and the running service gets the new value. Beans with their own `afterPropertiesSet` still ask for a restart.
- **SAP Commerce `@Value` properties with a default.** Change a key in a properties file and a `@Value("${key:fallback}")` field or setter with a plain text default gets the new value, the same one a restart would give. Removing the key, or a default that holds another placeholder or an expression, still asks for a restart.
- **Adding a constructor dependency in the middle, removing one, and services with initialized final fields (Spring).** A service using constructor injection, such as Lombok's `@RequiredArgsConstructor`, now picks up a new `private final` dependency wherever you declare it, drops a dependency you removed, and keeps working when it has fields like `private final Map<String, X> cache = new ConcurrentHashMap<>();`, which start fresh as after a restart. Parameters are matched by name, and when several beans fit, Spring makes the same choice it makes at startup. A constructor with real logic (a condition, a loop, a call) still asks for a restart and says why.
- **New methods on proxied Spring beans.** A plain method added to a bean proxied for transactions, caching or validation runs at once, and a new endpoint on a proxied controller answers. On an `@Async` class, or when a custom aspect matches the new method, Reclazz still names the method and asks for a restart.
- **New `@Bean` methods in more configuration classes.** Configuration classes that carry other annotations, implement interfaces or return generic types now register a new `@Bean`. Beans created again after such a save keep their `@Autowired` setters.
- **Immutable `@ConfigurationProperties` classes and records (Spring Boot).** Save a property and the bean is bound again after its binding, conversion and validation are checked. Objects your code built from the old values at startup keep them until a restart, and Reclazz names each of them.
- **A constructor parameter added to a `@JsonCreator` DTO.** The endpoint keeps accepting requests, and the replaced constructor no longer shows up through reflection.
- **Kafka, JMS and Rabbit listeners with transactions.** Changing only a method body of a transaction-proxied listener keeps the listener and its consumers running.

### Clearer messages

- When a listener's topic or queue property changes, Reclazz names the Kafka, JMS or Rabbit listener that still consumes the old one and says it needs a restart.
- The support matrix now shows which edits simply reload, which need a setting (named with its default), and which are scope notes.
- The `reclazz_webapp_reload` MCP tool states the 5000 ms timeout it uses.
- After Reclazz updates the schema for an `items.xml` change, the message says that Backoffice shows the new attributes after you sign in again; an open session keeps its old editors.

### Fixed

- **Options you start the Java agent with stay on when IntelliJ IDEA connects.** A SAP Commerce server started with, say, `autoUpdateRunningSystem=true` or `autoImpex=true` in `local.properties` lost them as soon as the IDE connected: every option you had not chosen in Settings was switched back to its default, without a message. Now a running agent only receives options you change in Settings (and values an earlier version saved away from their default), and Settings shows the value the agent runs with for the others.
- If a JVM stopped while writing its status port file, the next start recovers it. Before, every later start ran without a status server, so IntelliJ IDEA and AI assistants could not connect.
- On JDK 17, a hand-written builder that calls its class's private constructor keeps building after a field is added to both. Before, every `build()` failed with an IllegalAccessException until a restart; it showed on every Windows run and only now and then elsewhere.

## [1.14.0] - 2026-11-30

### Now applies without a restart

- **Reload just the storefront, not the whole server (SAP Commerce and standalone Tomcat).** When a storefront change needs a restart, such as a new superclass for one of its classes, a `web.xml` edit or a web-context Spring XML change that cannot be applied live, Reclazz offers to reload only that web application: about 2 s instead of a full server restart. In IntelliJ IDEA, click "Reload only /yourstorefront now" in the Reload Log. Coding agents use the new `reclazz_webapp_reload` MCP tool. That storefront's sessions end; HAC and Backoffice are never reloaded.
- **Removing a Spring XML alias.** Remove a project alias that overrides a platform bean, such as `<alias name="myProductService" alias="productService"/>`, and the platform default is back, also when it is declared in a jar. Beans that injected the name get the default. An alias that a bean still refers to keeps the restart, because a restart would fail on it.
- **Removing a DTO property (SAP Commerce).** Remove a generated property and its accessors and Reclazz compiles just the changed DTOs; when other source code may use the property, the full native build runs. Removing a whole DTO names the type and says how to clean the generated output before you restart.

### Fixed

- **No false restart for unchanged Spring XML beans.** Saving a `*-spring.xml` no longer asks for a restart for a bean you did not change when its class is also annotated, such as an SAP Commerce `@Service` class an extension declares in XML.
- **SAP Commerce ImpEx with auto-import off:** saving a small ImpEx file reports invalid headers, including ones with macros or line continuations, with the file name, line and the HAC message.
- After a storefront reload, the next save of one of its classes no longer reports the class as loaded twice.
- A DTO property you add back is seen by Spring and Apache BeanUtils on DTOs that are already loaded.

## [1.13.0] - 2026-11-29

### Now applies without a restart

- **New methods on interfaces.** Add a method to a Spring service interface, implement it and call it from your code: save, and the call works in the running app.
- **New Spring Data queries.** Add a query method such as `findByStatus` or an `@Query` to a JPA repository and call it: save, and it runs with the same results and transactions as after a restart. Editing the query again works too.
- **SAP Commerce `@Value` properties.** Change a key in a properties file and every `@Value("${key}")` field or setter that uses it gets the new value.
- **More Spring XML edits:**
  - change a bean's `class=` to a compatible class
  - point an existing alias at another bean
  - edit a FactoryBean's properties or class
  - change `primary`, `autowire-candidate` or `lazy-init`
  - delete a bean nothing uses yet
- **MVC interceptors.** Add, remove or reorder interceptors in `WebMvcConfigurer.addInterceptors` and the next request uses the new chain.
- **Records.** Edit method bodies in several records at once and save them together.

When a change still needs a restart, Reclazz names the bean and the reason on a single line.

### Fixed

- **Windows:** the agent no longer leaves a folder in your temp directory every time an app stops. Folders left by apps that were force-stopped (for example with the IDE Stop button) are cleaned up the next time the agent starts.
- **Windows:** the app's log file and working folder are released as soon as the app exits, so you can delete or move them right away.

### Details

### Windows

- The agent removes its temporary bootstrap JAR after normal shutdown. Application logs and the working directory can be removed immediately after exit while cleanup continues. A later agent start can also reclaim a stopped JVM’s bootstrap JAR from the same temporary directory.

### Spring XML

- Spring XML saves can switch the selected singleton for supported autowired fields and setters, and update lazy initialization when a fresh startup would preserve the same creation state.
- Changing only the implementation class of an ordinary Spring XML singleton can update compatible direct consumers on save. Restart warnings identify the bean and reason on one line.
- Editing a warmed singleton FactoryBean's XML properties or compatible implementation class refreshes its private product and supported direct XML consumers. Spring manages factory cleanup.

## [1.12.0] - 2026-11-28
### Record reload

- A single save can update method bodies on several previously reloaded records, including alongside an independent component change on one record.
### Spring MVC

- Editing an existing `WebMvcConfigurer.addInterceptors` method refreshes interceptor registrations, order and path patterns on supported handler mappings.

### Interface reload

- A watched caller can use a newly added Spring Data JPA derived query or `@Query` method on the original repository bean. Save the repository and caller together the first time. Later query edits reach already-linked callers. Repositories with unsupported advice, ambiguous ownership or unwatched callers require a restart.

- A watched caller can use a new abstract service method on a retained Spring singleton, including supported CGLIB and JDK proxies, when the interface, implementation and caller are saved together. Unsupported receiver and caller combinations keep the previous save active.

- Adding a static or private method to a permitted subinterface keeps its sealed parent intact. Changing an added method between an array parameter and varargs preserves previously obtained handles.

### SAP Commerce

- Changing a present scalar configuration key refreshes standard Spring `@Value` fields and setters on existing SAP Commerce singletons. The receipt identifies consumers that require a restart.

- Opt-in schema updates report elapsed time and use a worker-owned transaction on HSQLDB. A new SET relation whose generated accessors are unavailable gets a named restart before use.
- Removing an unused, unreferenced singleton from a loaded Spring XML file now removes its definition on save. Created singletons and prototypes retain their restart diagnostic.
- Saving a changed Spring XML alias can redirect lookups and container-managed injection points to another local singleton. References to the original bean by its own name retain their identity.
- A new Spring XML alias can resolve an existing or newly added singleton on save. The receipt identifies names that still require a restart.

### Security

- Status connections require the credential in the agent owner’s private port file. Update IDE and build clients to use protocol 2. Updated clients can still connect to protocol 1 agents.

### Changed

- Repeated reflective calls to an added base method reuse override lookups on subclass and proxy receivers.
- SAP Commerce startup reuses the available-extension index for unchanged directory trees on filesystems exposing stable file identities and Unix change times.
- After the first full SAP Commerce build in a server session, eligible additive beans.xml changes compile only the changed DTOs. The save receipt reports the number of classes compiled or why the full platform build ran.

### Fixed

- A held base method keeps dispatching while a reload removes an added subclass override.
- A byte-identical models JAR copied with a different timestamp keeps the SAP Commerce DTO build baseline valid.

- A class file removed during Maven compilation no longer produces a spurious read error. Stale source templates name the Maven resource-copy phase.

- Windows IDE, Gradle and Maven launches stage the agent at an ASCII path when its original jar path contains non-ASCII characters or an equals sign. SAP Commerce accepts an administrator-provisioned copy for service startup.

- Supported Hibernate mapping rebuilds keep in-flight sessions usable. Destructive schema settings preserve the running factory and report a restart.

- Maven projects using maven-compiler-plugin 3.10.1 or 3.11.0 can compile Java edits on save with their compiler version’s language and warning defaults.
- Saving the active Log4j2 properties configuration refreshes logger settings in the running application.

- Saving a translation in a configured Spring Boot classpath message bundle refreshes cached lookups. If Boot also imports the file as configuration, its property values update through the normal configuration path.

- MCP clients that validate structured results can read status from both legacy and authenticated agents.

- With native redefinition, changing an interface’s static initializer now reports that a restart is needed to update its initialized fields.

- A new SAP Commerce properties file inherits the permissions shared by the files supplying its JVM options.

- Java launcher validation skips hot-reload startup on systems that expose the launcher arguments. This shortens the validation step during SAP Commerce startup on macOS.

- Maven Spring Boot projects opened through a symbolic link reload compiled class changes from their shared class and resource output.
- Launchers preserve non-ASCII paths in agent options on Windows. The agent reports readiness after directory registration and warns when no directories are watched.

## [1.11.0] - 2026-11-27

### Changed

- Spring Boot MVC reloads Jackson customizers for the auto-configured JSON mapper. A custom mapper or converter configuration receives a named restart notice.

- The setup wizard fits its steps to the project screen, remembers its size, and offers assistant connections again when reopened after a skip. Its SAP Commerce Ant output adapts to the available height so the status and Retry controls stay visible.

- On a stock JVM, saving a changed persistent entity field or a new entity with its repository keeps the previous batch running and names the change that requires a restart.

- On a stock JVM, adding an abstract service method holds its whole class save and names the affected classes. Existing callers keep working until restart.
- SAP Commerce waits for new classes referenced by a saved Spring XML file before applying it. The current converter keeps serving requests while classes compile. A warning names any class still missing after ten seconds.
- Spring Security rule edits in ordinary configuration beans refresh the serving filter chain. When the agent cannot verify publication, it names the configuration that needs a restart.

## [1.10.2] - 2026-11-26

### Changed

- The IntelliJ setup wizard warns when this SAP Commerce server is running, shows failed Ant output with a retry, and closes with Finish after setup. On Windows the warning requires the Tomcat process to identify this installation.
- A Spring singleton can gain constructor-injected dependencies on save when the constructor only adds field assignments and each dependency resolves uniquely. Ambiguous or unsupported changes report a restart while the previous endpoint continues serving.
- An existing XML bean can receive a reference through a setter added in the same edit. In SAP Commerce either file can arrive first.

## [1.10.1] - 2026-11-26

### Changed

- IntelliJ opens the project setup wizard after installation or reinstallation. You can reopen it from Tools and keep following a running SAP Commerce build.
- IntelliJ Settings groups project setup, SAP Commerce, Spring and JPA, test runs, and troubleshooting options.

## [1.10.0] - 2026-11-25

### Changed

- DOCTOR reports the registration kind for each sampled directory so a resource watch can be distinguished from a compiled class watch.

- A Spring aspect that excludes an added service method lets that method keep serving requests after a transaction edit. A matching or unresolved unsupported advisor reports its restart requirement once per method and cause.
- Java source edits compiled by the agent use a shorter collection window. IDE class output and explicit debounce settings keep their existing batching.
- Maven Spring Boot launches apply supported unfiltered resource edits on save and identify edits that still need `mvn resources:resources`.
- Maven development launches compile Java saves with the project's javac settings when supported. Projects using code-generating processors or unsupported compiler setups use Maven compilation by default.

- Spring Boot applications report an active DevTools restart watcher and name added application-class bean factories that need a restart.
- Spring Boot resource edits in Gradle runs use the project's resource processing. Runtime output changes refresh loaded properties and invalidate template caches.
- Reloading a class uses its loaded definition throughout the save. Spring Boot DevTools applications with restart disabled in application properties can update a live controller body. Ambiguous definitions report a restart requirement.

- When SAP Commerce regenerates DTOs or models, Java callers saved alongside the XML compile after generation finishes. A failed generation still surfaces genuine Java compilation errors.

- On Spring Framework 7.0.10, editing a watched `@Bean` factory in a lite configuration hierarchy reports the configuration that needs a restart and preserves its running singleton.
- Saving a resource in a watched SAP Commerce webroot invalidates its Tomcat cache entry so JSPs, tags and includes can pick up edits on the next Jasper check. Each extension watches up to 384 webroot directories, giving priority to directories containing JSPs or tag files.

- Added Spring bean factory methods can use registered web and custom scopes
  with class or interface proxies. Existing HTTP sessions retain their targets
  across a factory edit and run their destruction callbacks at session end.
- SAP Commerce schema guidance links to the configured HAC location. Applied property receipts clarify which readers see the new values.
- SAP Commerce can reload an edit to an earlier directive on a shared list while preserving startup order. The agent must have observed all directives on that list in one bean factory and through one processor kind.
- Spring constructor cache repair, singleton proxy recreation, future XML definition edits and raw configuration reload check the native members they need on the installed Spring patch. Unsupported layouts report the unavailable member.
- Suspending the application JVM no longer triggers a file watcher stall warning on wake. A build scan interrupted by the pause gets one additional ten-second window to finish.
- On stock JVMs, watched interfaces can gain private helpers and public static
  methods. Watched callers, reflection and method-handle lookups can use them.
  The first static invocation initializes a cold interface. Changing the
  superinterface list now reports the hierarchy change as the restart reason.
- SAP Commerce converters that inherit the native populator list methods can reload an edited list of populators, including references declared in the same save. The running converter keeps its identity and applies the native duplicate handling.

- Reordering enum constants keeps their running ordinals, including when the same save adds new constants. Reload reports the running order. With Hibernate 6.5.3.Final, startup-tracked factories can reload inserts and reorders when their mappings store enum names. Ordinal or opaque mappings still require a restart. Direct enum switches whose case keys would change also require restart. A newly opened Hibernate factory with incompatible storage raises a warning, and a Reclazz-managed rebuild keeps the previous factory. Managed rebuilds refuse destructive schema actions while enum order diverges. Other create/create-drop rebuilds follow Hibernate’s configured startup policy. Retiring a create-drop factory preserves the replacement’s tables and shutdown action. Enum order checks also cover converted wrappers, embedded properties, composite keys, registered XML listeners and recognized numeric serializers and compiler switch tables.

- One name for each side everywhere users read it: the part loaded into the JVM is the
  "Java agent" and Claude Code, Cursor, VS Code or Codex are "AI assistants" (plugin
  actions, settings and notifications, the MCP server's tool descriptions and messages,
  the Gradle and Maven plugins, the Spring Boot starter and the docs). Button labels
  follow, for example **Install Java Agent**. Page addresses stay the same.

- The IntelliJ plugin now enables `resetStatics` by default for ordinary projects;
  SAP Commerce projects and hand-written `-javaagent` lines keep it off, and an
  explicit choice in Settings always wins. Static finals that resetStatics prepares
  are still reported as `final` by reflection, so libraries checking
  `Modifier.isFinal` see the declared modifiers.

### Added

- Spring 5.3.39 and 6.1.14 can register an instance `@Bean` added to a watched lite configuration or its application superclass. Shared superclasses use the factory owner Spring selected at startup. Enhanced JVMs also support default factories on a newly implemented interface or an existing interface.
- Kafka, RabbitMQ and JMS listener reloads retain supported adapters and policies created by their Spring factories. Kafka filters, batch-to-record conversion and the legacy retry template follow re-registration. Kafka and Rabbit listener owners can keep their native transaction managers across a helper change. Verified with Spring Kafka 2.9.13 and 3.2.4, Spring AMQP 2.4.17 and 3.1.7, and Spring JMS on Framework 5.3.39 and 6.1.14.

- Added Kafka listeners and listener rescans apply Spring's native annotation
  enhancer; an enhancer that changes an unsupported option names it in the restart
  message. On Spring Kafka 2.9.13 and 3.2.4, an added listener with matching retry
  configuration now delivers through its retry and dead-letter topics. Removing
  the listener retires all of its consumers and generated topic beans.
- Listeners on batch container factories reload without a restart: `@KafkaListener` and
  `@RabbitListener` methods taking a `List`, on a Kafka batch factory or a Rabbit
  batch/consumer-batch factory, can be added, edited and removed after startup, and the
  helper and constructor-property refresh also covers them. A Rabbit batch still being
  collected when its consumer is replaced goes back to the queue.
- `@JmsListener` methods on topic and durable subscription factories can be added, edited
  and removed after startup, and the `subscription` attribute is accepted. A durable
  subscription keeps the name a restart would give it, so messages published while the
  listener is replaced or removed reach the next saved body once.
- One bean can listen on Kafka, Rabbit and JMS at once and still reload: every broker checks
  the bean's consumers before any of them is retired, so a save one broker refuses leaves
  all of them running. Messages sent just before a save arrive once, and listeners can be
  added on all three brokers in one save. If a broker's retirement fails after another
  broker's consumers were already retired, those stay retired until a restart, and the
  restart list names them.
- The helper and constructor-property refresh of a Kafka, Rabbit or JMS listener no longer
  needs a restart only because the application also uses another broker. It still does
  when the refreshed owner also receives that other broker's messages.

- Gson sees fields added to a watched class after startup: an existing Gson instance
  serializes and deserializes them on a stock JVM, and drops them again when they are
  removed. Live Gson instances clear their type adapter cache after such a reload.
- Getters, setters and fields added after startup are seen by Spring `BeanWrapper` and
  `BeanUtils`, SpEL, JSP/JSF EL, Velocity, commons-beanutils, and SAP Commerce
  `ConversionHelper` and OCC `fields=FULL`, even when those had already cached the
  class. Levels configured in XML for OCC stay as they are.
- Editing `spring.config.import` in a Spring Boot config file applies without a
  restart: imports are added, removed and reordered exactly as a restart would load
  them, including nested imports, relative, classpath and directory locations,
  wildcards, config trees, profile companions and multi-document files.
- A setup wizard in the IntelliJ plugin (Setup tab of the Reclazz tool window, also
  Tools > Set Up Reclazz and the first-run notification). For SAP Commerce it is three
  steps: install the Reclazz Java agent into local.properties (the exact lines are shown
  first), run `ant server` with live output, and optionally connect an AI assistant
  (Claude Code, Cursor, VS Code, Codex) to the Reclazz MCP server. Other projects turn
  Reclazz on and optionally connect an AI assistant.
- The agent's SAP Commerce extension scan no longer stops at a symlink cycle under
  bin/custom; the looping entry is skipped and named, and every other extension is
  still found and watched.
- A Spring Boot HikariCP pool takes a changed `spring.datasource.url`, username
  or password without a restart. A connection with the new settings is opened
  first from a copy of the pool's configuration, the pool is switched inside the
  same `DataSource`, borrowed connections and their transactions finish on the old
  pool, and the old pool closes once they are returned. A removed key falls back
  to what Boot builds the pool with at startup. Unreachable settings, driver or
  database-product changes and non-Hikari pools keep the running pool with a reason.

- Changing a static initializer in an interface with `resetStatics=true` no longer adds
  a per-field "not-prepared" warning next to the interface message; interface fields
  are final by definition and the interface message already names the restart.

- A Spring Boot config-file save no longer stops as "Uncheckable" when a bean
  carries `@ConfigurationProperties` on its `@Bean` method (Boot's own HikariCP
  `dataSource` is one). The prefix is read from the factory method, so such a
  bean is rebound only for its own keys.

- Editing a default or static method body in an interface no longer warns that the
  interface was loaded before instrumentation or records a pending restart: the edit
  is fully applied. An added, removed or changed interface method now names the
  actual reason (an interface member change on a stock JVM) instead of the
  uninstrumented-class message.
- Record reload diagnostics describe stock-JVM failures without native-mode wording
  and explain multi-record saves and restart once. Ordinary caller replacement
  installs every constructor initializer before leaving its record cohort; ordinary
  dispatch retargeting cancels a pending cohort for the same owner.

### Fixed

- A relative `spring.config.import` in a config file named by a location without a `/`
  (for example a Windows `file:C:\conf\application.yml`) is resolved against the working
  directory, as Spring Boot resolves it, instead of the file's own directory. Before, such
  an import was applied while a restart would have failed to find it.
- A HikariCP pool switched twice in a row keeps its JMX and metrics registration even when
  the newer old pool finishes draining first (seen on Windows): whichever old pool retires
  last hands the names to the pool that is live then.
- A `spring.config.import` directory wildcard (`dir/*/`) works on Windows, where `*` is not
  a valid path character.

## [1.9.0] - 2026-11-22

### Added

- Native enhanced-JVM record component edits use one record/caller cohort with
  real capability and ownership checks (including same-erasure metadata edits),
  retained Jackson 2/3 snapshot repair and
  Boot configuration-record replacement with live-holder reference healing.
  Binding is validated before replacement and does not destroy dependent lifecycle beans.
  Jackson hot paths avoid shared registry monitors and repeated failed-generation repairs.
  Post-native repair failures retain
  the installed schema and report an unverified receipt with precise restart concerns.
  Pre-watch, ambiguous-owner and ordinary-class/record kind changes remain refused.
- Stock-JVM record component edits use stable physical admission and one logical
  record/caller publication after a real runtime self-check. Retained constructors
  and watched constructor references follow accepted descriptors; old objects keep
  compatible values and use defaults for added/retyped components. Jackson 2/3 and
  live Boot configuration records share the repair and unverified-receipt rules.
  Stock saves with multiple changed records or physical record/caller header changes
  remain refused. Stock callers require concrete ordinary classes with initial record
  linkage through at most two watched links; deeper chains, exhausted preparation
  budgets and acquiring a first record dependency later require restart. Unrelated
  ordinary constructor references retain their native lambda path. Existing hash
  collection keys are not migrated.

- The IntelliJ plugin bundles its matching MCP server and offers **Connect AI assistant**
  in Settings for Claude Code, Cursor, VS Code and Codex. Project setup is the default;
  preview and confirmation preserve other entries, with a timestamped backup before replacement.
  Preview is read-only; Copy requires explicit publication confirmation. Project scope
  stays inside the IDE project, setup runs off the UI thread, and cleanup protects the
  running version and copied setups. Windows automatic setup refuses unsafe batch paths.
  Versioned launchers find Java 17+ without putting an IDE Java path in client configs.

- SAP Commerce Settings offers a read-only **Check setup** report with concrete
  fixes for launch properties/wrappers, debug flags, jar/JDK versions, other
  agents and watched extensions, plus a running-agent DOCTOR summary when
  reachable. Successful Install Agent/Reinstall also reports the check summary.

### Changed

- Documentation starts with Marketplace installation and links the existing English
  and Turkish SAP Commerce setup guides from the shared navigation.

- Managed SAP Commerce installation omits redundant `hybrisHome` from the agent
  line; direct IDE launches and dynamic attach keep the explicit project home.
  Detection logs its source, warns when an explicit override conflicts with SAP Commerce's
  startup home, and resolves platform.home/bootstrap fallback paths correctly.

- Named SAP Commerce watch extensions now apply from Settings on Apply/reconnect,
  together with the runtime options: scope, compiler/watch roots and admission
  change in one revision, and status reports pending or conflicting changes, already
  loaded uninstrumented classes and skipped directories. Watch-all transitions still
  require a restart. Classes loaded before they were watched accept body edits;
  structural changes to them are refused before redefinition, using one passive VM
  shape capture when no accepted schema exists.

### Fixed

- MCP discovers a SAP Commerce port file in fixed descendant installation layouts
  when the selected project sits above the platform home. Explicit endpoints keep
  precedence; multiple installations and paths escaping the project are not guessed.

- Spring Data repository type lookups remain discoverable while a warm FactoryBean
  is recreated, preventing concurrent requests from retaining an empty type cache.

- A refused constructor refresh no longer warns or marks receipts unverified
  when its constructor bodies are unchanged. Refused constructor edits keep
  their warning and restart concern across later saves. Refused static-initializer
  edits also retain a precise warning and an unverified receipt.

- Constructor bodies continue updating after constructor overloads are added;
  added overloads keep following later body edits. Inherited added instance and
  static fields resolve through subclass references while preserving field shadowing.

- Removing a Logback/Log4j2 property level restores its pre-edit state; Boot
  startup properties restore the logging-file/debug baseline. SAP Commerce
  startup pairs reset when their in-memory declaration is verified. Root
  changes target the real root logger, unrelated console levels stay intact,
  and unprovable owners remain pending with a precise warning. Missing baselines
  receive one restart warning and ledger note; retries preserve applied levels.
  Boot logger groups reset their members, fresh edits replace obsolete baselines
  after logging reconfiguration, and SAP Commerce removal honors lower property
  layers while non-level logging keys retain their restart warning.

## [1.8.0] - 2026-11-20

### Changed

- SAP Commerce runtime options synchronize from Settings on Apply/reconnect. AutoCompile
  switches compiler/watch roots without restarting; runtime status shows effective
  options, pending changes and conflicts. Watch extensions still requires restart.

- Build tooling uses Gradle 9.9.1, IntelliJ Platform Gradle Plugin 2.20.1 and
  Kotlin 2.3.21 while preserving the IDE 2023.3 API target. Gradle plugin
  TestKit coverage selects both 8.10.2 and 9.9.1 consumer runtimes.

- Eligible annotated singletons also retain state when creation setters and callbacks are
  inherited from unchanged platform/library classes. Previously reloaded watched
  superclasses or missing superclass baselines still select recreation.

- Eligible Spring singletons keep their identity and mutable state across
  business method edits, added methods and supported added-field initializers.
  Changes to creation, injection or lifecycle code still recreate the bean;
  reload output names the decision and reason.

### Fixed

- The file watcher no longer keeps an extra WatchService open for its lifetime;
  on Linux each one held an inotify instance.

- Save preparation leaves first-time classes unloaded until instrumentation admission,
  preserving new component and prepared-entity reload behaviour.

- Record component changes are refused before record/caller publication, including
  later consumers of refused factories. Original-shape recovery keeps its restart
  note until native admission succeeds; startup catch-up preserves the save batch.

- Boot 4 configuration-property changes pass the scratch binding check, with
  fallback validator factories closed after successful and rejected checks.

- Enum switches compiled by javac keep the correct case mapping after adding or
  reordering cases, including a new switch table for another enum.

- Jackson 3.1 to 3.3 added fields and setters use the live DTO and virtual storage
  while preserving mapper access checks and final-field write restrictions.

- SAP Commerce settings and Install Agent use the resolved installation, including
  nested layouts and module content roots when configuration files are kept elsewhere.

- Added getter serialization works with Jackson 3.3.
- SAP Commerce compilation keeps bootstrap-generated DTO/model classes out of extension output
  and removes proven stale copies before codegen so combined XML and Java saves compile.
- Watcher health and pushed failure reports detect a stopped or stalled watcher,
  including failure after the agent jar is overwritten.
- SAP Commerce codegen ignores unchanged generated constants source touches while
  generated output is held. Already running, byte-identical javac byproducts no
  longer cause redundant reloads; real constant edits still rebuild consumers.

- IDE-managed Java test runs skip agent injection by default, with an explicit
  opt-in in Settings. Server run configurations retain their existing behaviour.
- Dynamic attach takes current class files as its baseline without replaying
  changes made since JVM startup; subsequent saves still reload normally.
- New Spring component registration skips unavailable bean factories and
  declines annotated non-components before factory-dependent work.
- Java sources held by missing generated accessors are compiled again after
  successful SAP Commerce codegen admission, without another source save.

- On Spring Framework 7, a controller could continue serving an old injected
  service after reload recreated that service. Stale resolved MVC handlers are
  now invalidated under the registry lock, including concurrent resolution.

## [1.7.2] - 2026-11-18

### Fixed

- **Compatible with IntelliJ IDEA 2026.3.** The `until-build` was capped at
  `262.*`, so the Marketplace did not offer the plugin on IDE build 263. The
  range now extends through `263.*`, and the Plugin Verifier runs against
  2026.3 as well. No agent, plugin or MCP code changed.

## [1.7.1] - 2026-11-18

### Fixed

- Saving a Backoffice `labels_*.properties` file now shows the new text. The
  label cache was cleared, but Backoffice reloaded it on a thread that still
  read the file's old bytes, so the navigation tree kept the old label even
  after signing in again. Reclazz now reloads the labels straight away through
  Backoffice's own class loader, checks one key of the saved file, and says
  so; if that key still reads the old text it tells you to restart instead.
- Saving a `*-beans.xml` or `*-items.xml` file no longer makes SAP Commerce
  code generation run again and again. Before running `ant build`, Reclazz
  touches the saved file so the generator does not skip it, and it ignored the
  file event that touch causes only when the event came within three seconds.
  On a JDK without native file watching the watcher polls, and while `ant`
  kept the CPU busy it reported the touch four to six seconds late. Every late
  event started `ant build` again, until the server was restarted. Reclazz now
  recognizes its own touch by the file's content, however late the event
  arrives, and saving the same content again after a failed build still
  retries.

## [1.7.0] - 2026-11-16

### Highlights

- **Spring Boot 4 and Spring 7.** A new controller endpoint now appears without
  a restart when Boot's actuator is on the classpath. Getters you add to a JSON
  DTO show up under Jackson 3. `@Value` fields that read a relaxed property
  name (`a.b-c` written as `a.bC`) pick up the new value. Spring 7 property,
  MVC, security and constructor changes reload on the same paths as Spring 6.
- **First `@Bean` in an empty `@Configuration` (Spring 7).** You can add the
  first `@Bean` method to a configuration class that had none, while the app
  is running.
- **JDK 25.** The agent is tested on JDK 25 for unit, end-to-end and Spring 6
  and 7 suites. JDK 17 and 21 remain the main supported versions.
- **IntelliJ IDEA 2026.2.** The plugin passes JetBrains' Plugin Verifier on
  every version from 2023.3 to 2026.2, and was checked by hand on 2026.2.5.
- **New documentation and website.** Quickstart with one tab per setup
  (IntelliJ, IntelliJ + SAP Commerce, Gradle, Maven, plain Java agent), a
  "what reloads" table you can search, troubleshooting by symptom, and guides
  that open with what you can change and when a restart is needed. Old links
  keep working, and no page loads anything from another site.

### Fixed

- Saving a Backoffice configuration file reset Backoffice twice in some
  cases. It now resets once per save.
- A lambda reloaded with a structural change lost marker interfaces such as
  `Serializable`. They are kept now (serializing the lambda is still not
  supported).
- Spring Integration 7 file polling adapters keep their running source after
  a reload.
- The warning for a `.properties` file Reclazz cannot match to a loaded copy
  now names the edited file and the loaded files with the same name.
- The agent is built against the Java 17 API, so it cannot call a method that
  only exists on newer JDKs.

### Notes

- A Jackson 3 DTO keeps the shape it had when a reader or writer was first
  created; create a new reader/writer after adding fields or setters.
- A managed configuration that was closed or replaced still needs a restart
  to gain its first `@Bean`.

### Details

#### Added

- JDK 25 runtime validation on macOS for agent unit, end-to-end and Spring 6 suites, with Spring 5/6 process fixtures targeting Java 21. An Ubuntu/JDK25 CI lane builds on JDK21; hosted Linux results are pending. The Spring 7 suite also passes on JDK 25 with application classes compiled for Java 25.
- A stateless empty full configuration on Spring 7.0.10 can gain its first
  instance `@Bean` while running, preserving held configuration references and
  per-context singleton calls. Closed or replaced managed raw receivers require
  a restart; manual configurations retain ordinary Java calls.

#### Changed

- Simplify the homepage and generate sourced comparisons, bilingual claims and FAQs from shared contracts.

- Organize the usage manual by launch mode and framework while preserving existing section text and website bookmarks.

- Explain framework edits with source-derived result tables, grouped agent options and preserved messaging and reload-timing links.

- Make documentation task-focused with five first-reload routes, symptom-based troubleshooting and a searchable matrix that preserves every support outcome.

- Improve website typography, responsive navigation and shared components with local fonts, underlined prose links, keyboard-accessible scrolling, stable mobile navigation and page quality checks.

- Group website documentation by task, keep maintainer references on GitHub, and preserve legacy links through clean URL redirects.
- Clarify unowned `.properties` warnings with the edited path and verified loaded files of the same name. Every warning remains visible; matching names do not establish a resource copy relationship.

#### Fixed

- Avoid repeating a Backoffice configuration reset when a late watcher notification reports the file version already delivered by the hot scan. Distinct edits, reverts and explicit resaves remain eligible.

- Refresh relaxed-name `@Value` dependencies with the native resolver on Spring Boot versions that provide `ConfigurationPropertySources.createPropertyResolver` and `attach`. Retain the existing raw placeholder path when those public methods are absent. Preserve file precedence, trace deleted keys against accepted file values, and carry validated selection into field and constructor/factory refresh. Unknown resolver policies remain refused.

- Refresh Jackson 3.1.7 mapper caches and route added getters through its method-handle accessor path, preserving lookup access and getter exceptions. Retained writers/readers keep their prefetched shape; fresh instances are needed for shape changes. Added setters/fields and relocated databind annotations are outside this coverage.

- Re-scan standard Spring MVC endpoints when an actuator mapping shares the context, preserving unique custom mappings and leaving lazy mappings uninitialized.

- Refresh Spring 7 MVC singleton routing and scoped `@Secured` annotation caches after supported reloads.

- Recognize measured Spring 7 placeholder, exception-handler and constructor-cache shapes while retaining conservative reload checks.

- Structurally reloaded lambdas retain requested marker interfaces, including
  `Serializable`, on newer JDKs. Serialization itself remains unsupported and
  fails with `NotSerializableException`.
- Standard Spring Integration 7 file polling adapters retain their live source and
  duplicate history during supported regex and rate edits after the source class
  relocation; custom source subclasses still require a restart.

## [1.6.0] - 2026-11-14

### Changed

- New controller classes in captured plain XML component-scan packages register
  in the actual scan owners before native MVC refresh. SAP Commerce OCC now
  serves a new endpoint after startup without placing its bean in the global
  context. The default live suite includes this case (61 scenarios); source
  deletion does not remove an already loaded endpoint.

- The default SAP Commerce suite adds native facade/service-chain coverage: an
  owned service edit changes converted ProductData while native bean wiring,
  persisted rows and an independent facade control stay stable (60 scenarios).

- The opt-in CMS profile covers native SAP/Tomcat JSP source saves with Reclazz
  present, with escaped HTML, stable Java/identity controls and owned recovery.
  This documents existing Jasper serving rather than adding agent JSP reload.

- The default SAP Commerce suite adds native SearchRestriction user/catalog
  visibility through a Java DAO edit, with exact persisted results, stable
  admin/query controls and owned cleanup (59 scenarios).

- The opt-in SAP Commerce CMS tests now check rendered Java changes after native
  UID lookup and page/slot selection in persisted catalog versions, with stable
  controls, persisted identities and owned cleanup.

- MCP clients can wait for a scan to finish queuing file changes using a matching
  request and agent session; scan completion does not claim reload success.

- A reloaded method that reads or writes a protected field inherited from a
  superclass in another package no longer fails with IllegalAccessError.

- Spring scheduled singleton refresh uses native initialization once, avoiding
  a duplicate immediate tick. Batch RELOAD receipts follow deferred bean
  recreation so restored schedules belong to the current singleton. Repeated
  notifications of one Java disk version compile once; explicit resaves remain
  eligible for compilation and retry.

- SAP Commerce ImpEx imports refresh the native validation engine when persisted
  constraint or constraint-group counts or latest modification times change.
  Refresh failures preserve the import result and leave a pending engine concern.

- SAP Commerce ImpEx auto-import scopes native calls to the application context
  classloader so installed providers such as JAXB can be discovered, then restores
  the caller's original thread context classloader.

- Cache/transaction annotation reloads attempt a batch-wide metadata repair and
  one delayed repeat, with independent diagnostic checks and warnings on detected
  stale or uninspectable metadata. A request racing the reload can still leave
  old metadata until another save or restart; matching checks are silent and
  do not promise freshness. Restart advice remains in the pending ledger until
  a later supported check verifies the corresponding concern has cleared.

### Added

- **Pause Automatic Reload** in the IDE (Tools menu and the Reclazz tool window). Saves made while paused are kept by the agent and applied on resume; the status bar shows `Paused` with the number of waiting changes until then.

- IDE Settings are reorganized into SAP Commerce, Reloading and a collapsed Advanced group, with short labels and the details behind each option's help icon. The enable switch comes first, the agent status has a Test connection link, the reload boundary reads Immediately or At the next request boundary, and the Documentation link opens the docs site. SAP Commerce projects get a switch for the Backoffice configuration reset on save (`backofficeConfigReset`), which the agent already supported.

- Changing the `add` or `remove` populator of an existing SAP `ModifyPopulatorList` in Spring XML now updates the running converter without a restart. Other directive edits keep the restart message.

- Reload literal filename-regex and positive fixed-rate edits on an existing explicit-id standard Spring Integration file inbound adapter. The native source and duplicate history stay in place; failed restart restores the previous settings and running state. Other adapter/poller changes still require restart.

- Create newly appended ordinary Spring XML singleton beans through native Spring initialization, including InitializingBean and init-method. Identical saves retain the initialized instance; failed initialization removes its definition and singleton. Infrastructure, disposal and event-listener registration keep their existing restrictions.

- Refresh existing plain Spring XML scalar setters using native SAP Commerce configuration values when an exact `${key}` placeholder changes. Keep bean identity and definitions; unsupported lifecycle or failed setters report restart guidance. A later file save can retry without pending-key bookkeeping.

- An edited Spring Integration endpoint in XML (service-activator, transformer, filter, router and other consumer endpoints) now answers the next messages without a restart: the old endpoint is stopped and unsubscribed, the new one is created and started, and a failing new handler leaves the old endpoint in place. Namespace infrastructure beans and generated handler names no longer show up as restart items. Only endpoints with an explicit id are replaced; an endpoint without an id keeps its booted handler and the save reports it, because its generated name can belong to another file's endpoint. When a file is loaded into several contexts, each status line names its context. The default SAP Commerce live suite covers this case (64 scenarios).

- Register a newly added plain SAP Commerce XML event listener through its owning Spring context without restarting. Native listener initialization and registration run once; failed creation removes the exact registration, including a failed proxy. Custom lifecycle, construction and changed existing listeners still require restart.

- Reload access-expression edits in a captured single Spring Security XML http group through the existing filter proxy. Scope/authentication changes are refused; boot bean definitions remain unchanged.

- Add opt-in live coverage for existing SAP Commerce one-to-many and many-to-many relation admission, same loaded model accessors and detached bidirectional persistence, with full stopped recovery.

- Refresh the native SAP Commerce hot-folder converter cache after an existing plain converter mapping changes its converter reference in captured Spring XML. The existing task and static proxy stay in place; failed native preparation restores that owner's prior reference and cache. Unsupported mapping/task shapes require a restart.

- Hold generated SAP Commerce class output until native compilation and generated classpath readiness, then complete class delivery before the schema step. Failed generation retains its output while corrected XML can retry; user build ownership and pause remain independent.

- Initialise the native code of appended generated SAP Commerce static enum values before publication. Unsupported custom SAP enum initialisation is refused with restart guidance.

- Add default live coverage for resolved ImpEx UPDATE macros, whole-file unresolved-header refusal and corrected-save recovery with owned row cleanup.

- Add opt-in live coverage for the existing SAP Commerce new-item-type path, including generated Model/Jalo visibility, typed persisted reads and full stopped recovery; default membership stays unchanged.

- Add default live coverage for native SAP Commerce OCC error responses after an owned Java throw-type edit, with stable success/error controls and same-JVM restoration.

- The live SAP Commerce logger scenario checks real INFO/DEBUG/INFO delivery,
  unchanged control/root/appender state and complete private-sink cleanup.
  Default-suite acceptance of this addition remains pending.

- Live SAP Commerce tests cover RemoveInterceptor body reload with exact native
  callback counts, committed row absence and cleanup outside the measured scope.

- Live SAP Commerce acceptance covers LoadInterceptor body reload through fresh
  native model loads after context clearing, same-request warm lookups, explicit
  old-model reattachment, exact callback counts and complete cleanup. This does
  not assert a database or region-cache miss.

- Live SAP Commerce acceptance covers InitDefaultsInterceptor body reload through
  native creates before save, retained unsaved defaults, detached persisted reads,
  exact callback counts and complete held-model cleanup.

- MCP exposes read-only status, pending and bounded event resources, plus a
  verification workflow prompt, while preserving the eleven tool contracts.

- MCP `reclazz_events` lists bounded, filtered event pages from a shared reload
  checkpoint, with explicit cursor eviction, timestamp and attribution limits.
  Listed events do not confirm applied bytes or application behavior.

- MCP `reclazz_await_reload` checkpoints received events and waits for an
  exact-owner reload plus a same-session byte receipt, with bounded diagnostics,
  cancellation and explicit source-path/source-revision correlation limits.

- Live SAP Commerce acceptance covers PrepareInterceptor body reload through
  persisted model saves, exact callback counts, retained native registry and
  unchanged DAO/dynamic/schema fixture controls.

- Opt-in `resetStatics` re-runs changed, isolated pure initializers of existing
  prepared static fields. First-load preparation makes eligible static finals
  non-final for warmed readers; constants, captured aliases and refused shapes
  retain documented restart limits. Available in IDE Settings; off by default.

- SAP process registration and edits evaluate proven native owners independently
  in their own tenant/session scope, preserving other owners on a refusal.

- New SAP Commerce process names can be registered without a restart when their
  resource singleton is added through an observed, watched Spring source and
  the standard native cache is warm. Both file-save orders work; exact resource
  ownership and batch collision checks fail closed. Cold caches retain native
  lazy loading, later edits retain version history, and deletion remains a
  restart diagnostic.

### Fixed

- After a failed codegen build, classes written later (for example by a manual `ant build`) reload again; the failed build's own pending output is discarded.

- Deleted ImpEx file events no longer attempt an import or warn about a missing
  file. Explicit imports of missing paths still warn.

- Log4j2 property level changes select the existing context that owns the named
  logger and verify its effective level before reporting success. Ambiguous
  owners are refused unless a saved SAP logger alias is declared by every
  owner in a verified in-memory property source. That source-backed group is
  updated and read back in every member; partial failure rolls changes back,
  and failed rollback reports an error and a restart concern. Inherited levels create
  only a named child configuration, preserving the parent and root. Discovery
  includes the initialized selector default omitted by the public context list,
  without initializing an unused default. Unknown or inaccessible selector
  layouts are refused; arbitrary thread-bound/custom contexts are not enumerated.

- SAP process reload clears its pending restart concern after verified recovery
  of the same resource in the same owning context, while retaining refusal warnings.

- SAP interceptor reload skips mappings whose type is absent in that owner before
  changing registrations; genuine failures retain registration and rollback causes.

- SAP Commerce interceptor reload no longer reports a restart for contexts whose class loader cannot resolve the interceptor class.

- BUILD holds retain automatic source, resource and platform work until a
  successful build; held action counts remain visible alongside class files.

- Backoffice module configuration saves run the native F4 cockpit-config reset
  in their owning tenant/session without a restart. This resets UI-made
  configuration too; `backofficeConfigReset=false` leaves it manual. Reset
  failures report their cause instead of claiming Backoffice is absent.

- Removing a previously added DTO property drops its implicit Orika mapping
  from retained plans, including the final added property. Application-defined
  mappings remain intact and report removed accessors with a restart-ledger note.

- SAP Commerce extension-root project.properties edits are watched and baselined
  without recursively watching extension roots. Registered process resources use
  the same physical identity through installed symlinks, including both new-file
  save orders; module filters and exact native resource ownership still apply.

- SAP interceptor reloads retain each owner's native registry and mapping identities,
  including the registry cached by ModelService. Watched XML mapping additions and
  setter-based ref/type edits update those registries in place. Mapping definitions
  requiring recreation still need a restart; registration failures retain restart advice.
  Preservation discovery uses initialized owner-local native types, so contexts without
  SDK visibility still refresh ordinary beans; a discovery failure leaves that owner's
  singleton intact and does not block the remaining owners.
  XML property edits reach every owner even when definitions are shared; failed
  owners remain retryable, and existing and new consumers see updated lazy definitions.
  Same-save property refs follow edited dependencies; failed prerequisites defer
  their consumers for retry while independent changes continue. Cyclic edits
  retain XML order and advise a restart.

- Batched reloads install native constructor updates before recreating Spring
  singletons. Framework work and reload effects stay scoped to each class;
  failed native updates skip that class's framework refresh.

- Reload receipts remain `applied` when a removed method now fails exactly as
  after a restart. Removal fallbacks that retain an old body and other reload
  warnings still prevent verification.

- The live SAP regression runner correlates each source's compile and reload,
  waits for all changed classes, polls HTTP status and behavior, and restores
  committed fixture bytes and the synthetic ImpEx baseline after each run.
  A source's own Spring bean refresh failure fails its scenario even if class reload
  succeeds. Portable contract checks reject stale events, stale data and incomplete restores.

## [1.5.0] - 2026-11-08


### Added

- IntelliJ project settings now expose SAP Solr updates, running-system updates,
  ImpEx REMOVE permission, request-boundary reload, structural reload and class
  transformation exclusions. Defaults match the agent; SAP options stay scoped
  to SAP projects and REMOVE permission requires auto-import.

- Java Backoffice modules with explicit metadata can compile `backoffice/src`
  and reload `backoffice/classes`. Initial preparation requires the standard
  WidgetClassLoader, a unique selected output owner and identical startup bytes;
  later reloads target that prepared loader only. Required module compile inputs
  and core output routing are preserved. Local Chrome acceptance on
  2211-jdk21.8/JDK21 verified the self-connected synthetic widget's new-view
  binding, body edit and removal without stale dispatch.

- Opt-in `autoSolrReindex` queues bounded native updates of existing local
  SAP Commerce Solr documents after provider/resolver code reloads. The default
  stays off. Stock standalone targets, exact provider metadata and explicit
  stored PKs are required; native listeners and bookkeeping still run.

- Registered local SAP Commerce process XML edits can update the active
  in-memory definition after native validation. Processes started afterwards
  use the edited graph; already started processes retain their stored version
  within the current JVM. The agent must observe the native initial load.
  Late attachment, renamed or duplicate definitions, active dynamic DB
  definitions and custom factory/cache implementations remain refused.
  Process restart, cache eviction and cluster propagation are outside scope.

### Changed

- Backoffice socket-handler advice now distinguishes newly composed default
  MVC components, native-invalid signatures and unverified static reloads.
  Added public handlers already bound through generic reflection; this change
  corrects the restart advice rather than introducing that binding behavior.
  The advice checks use detached cockpitng/ZK components; the separate module
  acceptance verifies a rendered self-connected synthetic widget on local
  2211-jdk21.8/JDK21. Arbitrary widget routing remains unverified.
- Document the verified stock SAP Commerce 2211 limitation: a modern-only
  `TypeValueResolver` cannot be a persisted type provider because the native
  converter requires `IndexedTypeFieldsValuesProvider`.

### Fixed

- SAP agent installation rejects conflicting manual agent tokens before writing,
  verifies the local.properties fallback without reading back its own block,
  and restores the previous file on verification failure. Install/Reinstall use
  the current Settings form; applying settings preserves the hidden support line.
- Solr indexing failures use error colour, and unverified completion uses a bold
  amber warning style with light/dark console defaults. Ordinary WARN lines share
  the visible warning style. Solr outcomes retain their INFO level and independent
  class reload count.
  Dynamic attach explicitly falls back to immediate reload when request mode
  requires startup instrumentation.

- SCAN no longer turns an old file with no recorded timestamp into a creation
  event. Existing unseen resources establish a silent baseline instead of
  triggering automatic ImpEx import or other platform actions. Overflow and
  lost-directory inventory use the same safety rule; observed edits, real
  creation events and newly built packages retain their normal handling.

- Methods added after startup no longer keep their last body after removal
  when a framework holds their reflective Method or another class holds a
  direct caller. They fail with `NoSuchMethodError`, or fall back to a surviving
  inherited physical or added method; restoring the signature restores calls.

## [1.4.1] - 2026-11-06

### Changed

- A caller that still uses a method a save removed, a class nobody recompiled
  or a framework holding its `Method`, gets what it would get after a restart:
  `NoSuchMethodError` naming the method, or the inherited implementation when
  the removed method was an override. It used to keep running the removed
  method's previous body until restart. Putting the method back makes it answer
  again with the restored body.

### Fixed

- A lambda object created before a save keeps running its body when the same
  save removes the method that created it; it threw
  `UnsupportedOperationException`.
- With `autoCompile`, a SAP Commerce core class that javac compiles only
  because a web source uses it is written to the extension's `classes/`, not
  to `web/webroot/WEB-INF/classes`, where the copy shadowed later edits from
  the next server start.

## [1.4.0] - 2026-11-05

### Added

- A property added to a SAP Commerce WsDTO in `beans.xml` appears in OCC
  responses once the DTOs regenerate, in JSON and XML and in field sets that
  name it. Orika's refreshed mapper compiles against the class file the reload
  applied rather than the startup copy in `models.jar`, and cached MOXy contexts
  that map the changed class or a subclass are rebuilt on the next response.
  Removing the property again answers as a fresh server does. Verified on a
  running SAP Commerce 2211 server.

- A type or attribute added to `items.xml` is reachable through ModelService on
  a running SAP Commerce server after code generation and, with
  `autoUpdateRunningSystem`, the running-system update. Generated model classes
  load from the regenerated directory, type-system-aware model converters
  re-read their attributes, and the converter registry drops cached answers.

- With `autoUpdateRunningSystem`, a saved `<ext>-locales_<iso>.properties` file
  writes the type, attribute and enumeration names and descriptions it keys onto
  the stored types, the way the platform's "Localize types" step writes them, in
  one transaction: about one second on a 2211 install instead of the whole
  75-second step. The full step runs only when the narrow write cannot.

- The live SAP integration runner accepts `RECLAZZ_TEST_ONLY`, a list of scenario
  class names, to re-run one scenario without editing the runner.

- Add versioned P3b MVC evidence with native endpoint HTTP tests and explicit Spring 6 added-handler and registered-interceptor limitations; retain component-only and unrun variants separately.

- Native servlet acceptance warms bean-validation metadata before six constraint
  edits and checks HTTP rejection before controller side effects. Overlapping
  asynchronous requests and timeout workers retain old code until all owners
  finish, then reach the latest save; Spring5/6 and normal/child loaders are tested.

- Ordinary Spring feature evidence separates live watcher observations from
  component-only checks and unrun version/shape cells. New acceptance observes
  singleton recreation, held caller repair and added field injection annotations.
  The registry checks inherited isolated Spring 6 observers without loading
  Spring 6 into the ordinary Spring 5 test worker.

- Versioned core JVM evidence records distinguish watched behavior, component
  observations, named limitations and unrun runtimes. New portable acceptance
  covers member reflection/removal/restore, lambdas, live enum collections and
  stock-JDK interface refusal without restarting the fixture.

- Changes to the effective `lazy-init` flag on existing ordinary Spring XML
  beans now require restart before their properties or definitions are updated.
  Native-equivalent defaults remain quiet, and current creation state is preserved.

- Instantiated ordinary Spring XML properties now use native physical setter
  descriptors and bounded generic-aware conversion for scalar and typed
  collection values. Failed conversions retain previous definition values;
  resource targets and unsupported explicit/custom conversions require restart.
  Getter bodies are not used to select setters, and compatible bean references
  retain identity. Private/proxy setters keep their limited legacy assignment.

- Ordinary Spring XML lifecycle and postprocessor checks now use the live
  factory's application loader and merged declared type as well as an existing
  singleton's type. Changed `InitializingBean`, `DisposableBean`,
  `BeanPostProcessor` and `BeanFactoryPostProcessor` definitions require restart
  before property mutation, including child-loader and inherited lazy types.
  Proven unchanged standard declarations remain quiet; preflight does not
  initialize classes, create beans or replay callbacks.

- Existing ordinary XML `FactoryBean` definition changes now require restart
  before factory properties or metadata are updated. Cached products and their
  consumers remain intact; lazy and nonsingleton-product factories use the same
  conservative refusal. Proven unchanged definitions remain quiet.

- Unchanged standard Spring XML definitions with unsupported shapes, including
  abstract templates and prototypes, no longer emit restart findings on each save.
  Real changes, additions, removals and unverifiable/custom construction retain
  the existing safety checks; independent supported edits still apply.

- Spring XML property comparison now detects named inner-bean configuration edits
  and local/parent reference changes while preserving unchanged anonymous inner
  beans. Simple inner edits retain native resolution; resource/lifecycle or
  unsupported inner replacements require restart before mutating their owner.
  Merge diagnostics use the same declared-value semantics.

- Existing ordinary Spring XML beans now report restart for changes to
  depends-on, primary, autowire or autowire-candidate before applying their
  properties. The affected bean and definition stay unchanged; independent
  supported bean updates and unchanged-metadata property edits remain available.

- Failed Spring XML property updates on already-instantiated ordinary beans now
  preserve the previous bean-definition value. Supported sibling updates still
  apply; application setter side effects are not rolled back. Lazy edits invalidate
  only the affected merged definition, retaining deferred creation and validation.

- A new `autoUpdateRunningSystem` agent argument runs the SAP Commerce running-system
  schema update in place after an items.xml change regenerates and reloads the models, so
  a new persistent attribute's column exists without a manual HAC click or a restart. It
  drives the platform's own HAC update facade reflectively with every data step off
  (schema only, non-destructive: add columns and tables, never drop, no essential or
  project data, no localization). It is opt-in and off by default because it runs DDL on
  the live database, and if it cannot complete the manual HAC guidance stands.

- A new `refreshOwnersOnHelper` agent argument recreates selected Spring singleton
  cache-owner beans after a mapped helper class reloads, so a custom cache they hold is
  rebuilt through the fresh helper logic. It is opt-in and off by default; owners are
  recreated through the normal guarded bean-reload lifecycle, and non-singletons,
  FactoryBeans and event-listener owners are declined. See the usage guide.

- Spring XML lookup-method additions, removals and target changes on existing
  ordinary beans now require restart. The affected bean and its definition remain
  unchanged, including mixed property edits; independent bean updates still apply.

- Spring XML alias additions, removals and target changes now report that restart
  is required when observed for the edited resource. Existing alias lookups remain
  unchanged; new-bean aliases are explicitly reported as unapplied. Source ownership
  is captured during successful XML loads, including alias-only resources.

- Spring XML property removals now report the required restart even when other
  properties are edited or added in the same save. Removed values remain unchanged;
  supported property updates still apply.

- Spring XML edits to existing merge-enabled collections now require restart
  before changing the affected bean or its definition, preventing loss of inherited
  list/map entries. Merge-flag changes and nested collections are detected; ordinary
  replacements and unchanged merged properties retain their existing behavior.

- Successful SAP Solr provider/resolver code reloads now explain that Reclazz did
  not reindex stored documents and advise validating indexing before explicitly
  reindexing affected documents. Recognition uses implemented SDK interfaces;
  ordinary classes receive no indexing guidance.

- Changes to registered local SAP process definition XML now warn that they are
  not applied and require restart, including files outside native watch roots.
  Detection uses existing singleton registrations in captured active contexts;
  unrelated XML and uninitialized registrations are not claimed.

- SAP OCC controller reload rebuilds override priorities and bean-discovered request
  mappings together, restoring eligible fallback handlers and rolling back registry
  changes on registration failure. Synthetic added endpoints and existing instance
  registrations trigger a restart requirement before existing mappings change.

- Existing SAP populator/list-merge directive XML edits now report restart before
  mutating their definitions or beans, preserving effective converter lists.

- Existing SAP OCC field-set mapping XML edits refresh standard helper tables and
  manager-backed field selection caches, including dependent child contexts.
  Unsupported consumer configurations report restart guidance.

- Spring XML reload recognizes successfully loaded local resources and nested imports
  with arbitrary XML filenames, targets their owning contexts and checks captured
  files outside normal watch roots without including unrelated neighbouring XML.
  Existing bean safety and exclusion rules remain in effect.

- Added instance and static fields can use isolated forward-only switch expressions.
  Unrelated try/catch blocks no longer prevent extraction when their control flow
  cannot cover, enter, skip or repeat the initializer; constructors and handlers
  are not replayed, and stored values remain preserved.

- Added instance fields can use equivalent isolated conditional initializers
  across multiple constructors and proven `this(...)` delegation chains, without
  replaying constructors or replacing stored values; uncertain routes are refused.
- Select MCP startup project/port-file defaults with per-call overrides; explicit projects require same-connection working-directory evidence before commands, with no fallback on invalid targets.

- Pause and resume automatic reload without restarting the app, retaining pending changes independently of BUILD ownership; inspect/control admission through the status socket or `reclazz_reload_control` MCP tool.
- Gradle `application` projects can opt into agent attachment for `run` with
  `reclazz.applyToRun=true`, retaining JVM arguments and leaving other JavaExec
  tasks and packaged launch scripts unchanged.
- Release tooling keeps GitHub releases in draft until all five required assets
  are complete, and reports completed commands, explicit channel skips and manual
  follow-up on success or failure without claiming remote availability.
- Local/tag release checks and Linux JDK 17 CI exercise the documented minimal
  Maven consumer's first reload, requiring matching class bytes, changed behavior,
  the same JVM and the preserved extra JVM argument before accepting installation.
- Failed added-instance-field initialization is isolated per object and generation.
  Repeated failed reads do not retry until a later registration; stale computations
  cannot overwrite newer outcomes, successful values or application writes.
- IDE injection and Maven `prepare-agent` reuse an identical existing Reclazz
  JVM argument and reject conflicting jar paths/options or duplicate flags,
  while preserving other agents and quoted paths in their explicit arguments.
- IntelliJ log export retains all received event levels, including warnings,
  information, compilation and connection events, in its latest 500-event history.
- The Gradle plugin automatically watches all main compiled-class output directories,
  with stable ordering and deduplication, while preserving explicit watch overrides.
- The Maven installation recipe now combines target JVM/version checks, DOCTOR
  watch evidence, same-session exact-byte VERIFY and observed application behavior,
  with next steps for incomplete or mismatched evidence. It reuses existing tools.
- Installation starts with a launch-method chooser and accurate local/release
  artifact names. A minimal Maven development example preserves JVM arguments
  and provides a first-reload check without requiring IntelliJ or SAP Commerce.
- Release preparation completes tests, packaging and local signing before any
  publication. A commit/version/SHA-256 gate rejects changed source or artifacts;
  upload steps reuse checked files, and tag releases run the shared checks too.
- Production reload regression coverage holds superclass method salvage to native
  identity/type boundaries and tests whole-class refusal for new-base method
  signatures and unsafe constructors. No superclass replacement support is added.
- A reproducible superclass research probe distinguishes direct redefinition
  refusal from prewired same-loader delegation on named JDKs. The report records
  original-object and native-type limits; this adds no production reload capability.
- Reproducible agentic workflow evaluation measures seven live-JVM scenarios,
  recording success, false completion, observed restarts, tool calls and elapsed
  time. Failure reports retain unrun scenarios; negative recorder tests guard
  against accepting stale receipts or unchanged live behavior as completion.
- Independent official MCP TypeScript SDK acceptance exercises all eight tools
  against packaged jars and a persistent JVM, including failed-build holds,
  exact-byte receipts, error schemas and paths with spaces. The consumer test
  is wired into Linux/Windows JDK 17 CI; environment evidence is documented in
  `docs/client-matrix.md`.
- Opt-in root Gradle `reclazzSafeBuild` and Maven `safe-build` entrypoints wrap a
  complete child build in an acknowledged owned BUILD hold using a local MCP jar.
  Failed reactors retain the hold; real two-module acceptance proves recovery
  and exact-byte reload evidence separately from compilation success.
- `reclazz_verify_batch` checks up to 32 unique class/hash pairs on one connection
  with a shared deadline and per-item receipts. Stdio cancellation frees the
  observation socket while ping stays responsive; results never claim atomic reload.
- Read-only `reclazz_doctor` and correlated DOCTOR receipts expose target JVM,
  VERIFY session, live watcher registrations and wired capabilities with bounded
  evidence and next checks. Unavailable evidence never implies readiness or reload.
- Named BUILD ownership prevents competing or legacy clients from changing a held
  build, including after failure or disconnect. MCP build calls require an owner;
  the terminal wrapper generates one and supports `--owner` for recovery. Ownership
  lasts through output capture; acknowledgements still do not prove live reload.
- MCP 2025-06-18 sessions expose typed output schemas, structured results with
  matching JSON text, and conservative tool behavior annotations for all six tools.
  Explicit 2024-11-05 sessions retain legacy text; unknown versions negotiate
  2025-06-18. Dispatch, build acknowledgement and reload proof stay distinct.
- A packaged agentic end-to-end test exercises a clean Java consumer, real javac,
  stdio MCP receipts and live behavior in the same JVM, including failed-build
  output isolation and recovery with preserved service state.
- `:mcp-server:mcpRelease` stages the versioned standalone MCP jar and portable
  SHA-256 sidecar. Future tag releases attach both after packaged-jar tests;
  installation and client configuration are documented. No publication implied.
- `reclazz_verify` and the requester-only VERIFY socket command return structured,
  correlated receipts for exact compiled class bytes. Receipts wait for the whole
  reload batch, distinguish failures and uncertainty, and supersede stale proof.
  Matching current agent/MCP jars are required; no publication is implied.
- Terminal Gradle/Maven compilation can be wrapped by the MCP jar's `BuildMain`.
  It waits for a correlated BUILD receipt before launching the compiler and holds
  partial output on failure. The `reclazz_build` MCP tool exposes the same signals.
  Receipt support requires the updated agent; it does not prove reload completion.

### Fixed

- With `autoCompile`, a changed mapping annotation on an existing controller
  method moves the request mapping. The class's redefinition was deferred to
  the end of the reload batch, after the MVC re-scan, which mapped the old path
  again; a class whose annotations changed is now redefined before the re-scan.

- `autoUpdateRunningSystem` now completes on a real SAP Commerce install. The
  update facade's tray notifier was null when built reflectively, the update
  thread had no tenant, and the audit step could not find JAXB; each attempt
  ended in an exception. A regenerated extension constants class no longer
  queues sources from other extensions, a dependent that fails to compile no
  longer holds the saved files, and regenerated model classes reload in
  `autoCompile` mode.

- SAP OCC reloads on a running server: rebuilding the override registry after a
  controller save binds a tenant first, an edited OCC XML file applies only to
  the web context that loaded it (also through a `bin/custom` symlink), SAP's
  lazy web beans are no longer refused as a lazy-init change, a field-set edit
  no longer instantiates lazy mappings in other web applications, and a changed
  `@RequestMappingOverride` priority property rebuilds the registries that read it.

- Application code that walks classes with Spring's `ReflectionUtils`
  (`doWithMethods`, `doWithLocalMethods`, `findMethod`) sees methods a reload
  added; SAP Commerce's model converter finds accessors this way. A removed
  method whose name survives in another overload is hidden, so a handler whose
  parameter list changed maps to the new method instead of being refused as an
  ambiguous mapping.

- JavaBeans caches are flushed before and after the subclass scan that follows a
  reload, so a request in between no longer sees an added getter next to stale
  bean info. Injected `__reclazz$` members are hidden before a class's first
  reload shows its added members, so a framework scan never sees both.

- Unchanged Spring XML definitions compare equal to their live counterparts
  after the sandbox parse. Every untouched SAP `ModifyPopulatorList` or
  `ListMergeDirective` in an edited file was reported as a list directive edit
  needing a restart.

- A key removed from a SAP platform properties file is reported as kept until a
  restart instead of "No property values changed".

- The Spring Boot starter's actuator endpoint finds the agent through the
  `portFile` argument of the attached `-javaagent` flag, including SAP's quoted
  wrapper form, before the usual places. It reported the agent as unreachable
  when only that argument named the file.

- The IntelliJ "agent updated" notification names the staged agent shared by
  every project on the machine and says a server started earlier keeps the
  previous agent until it restarts, instead of always addressing a SAP server.

- Expose companion methods, fields and added constructors through ordinary
  Class reflection on the tested JDK 17/21 paths. Back fields with the shared
  FieldStore, preserve access checks and primitive conversions, and refresh held
  constructor/MethodHandle dispatch across saves. Preserve parameter names and
  parameter, return, nested, receiver and throws type-use annotations through real
  metadata carriers with logical declarations. Support unreflect, unreflectSpecial,
  unreflectConstructor and field getter/setter handles without resolving virtual
  VM slots. Added constructors execute the actual superclass/this delegation;
  preserve pre-super receiver writes on instrumented delegation chains. Support
  get/set/compareAndSet VarHandles for mutable added int instance fields and
  added-constructor findConstructor/canonical watched-caller new expressions. Flush standalone and copied Jackson mapper caches through
  weak constructor tracking as well as Spring bean discovery. Keep native Spring
  method scans on VM-declared methods so existing callback adapters retain
  lifecycle ownership and warm JavaBeans caches remain current. Keep enum memory
  operations on physical fields so reflectively visible added constants still
  use FieldStore without asking the JVM for a nonexistent field offset.

- Expose added DTO bean accessors to the tested SAP Commerce Orika resolver,
  route generated mapper calls to current implementations, and refresh retained
  ordinary bidirectional default mappings while preserving explicit fields,
  exclusions and renamed mappings. Verified against the local SDK Orika graph;
  this mapper path does not certify live tenant or database schema updates.

- Recreate bounded local Rabbit consumers after helper-body or scalar constructor-
  property saves on the measured Spring5/AMQP2 and Spring6/AMQP3 graphs. Wait for
  complete native workers before reconstructing current helper/owner callbacks,
  including already-added callbacks and a same-key owner scalar. The indirect
  path requires standard AUTO acknowledgment and nontransacted channels;
  unsupported ownership is refused before destruction and failed reconstruction
  records partial application.

- Preserve constructor dependency bookkeeping and captured values when a plain
  Helper refresh reconstructs one same-factory or direct-child leaf Owner,
  including SDK Spring5.3.43/6.2.12 profiles, source-factory isolation and ordinary
  save-batch coalescing. This does not add unannotated body-save discovery,
  arbitrary context graphs, consumer lifecycle or live SAP tenant guarantees.

- Recreate bounded local Kafka consumers after injected-helper body or scalar
  constructor-property saves on the measured Spring5/Kafka2 and Spring6/Kafka3
  graphs. Coordinate native consumer completion, current constructor edges and
  original/added callbacks for nontransactional RECORD and default BATCH
  acknowledgment; refuse unsupported ownership before destruction and report
  partial reconstruction failures. Batch-listener APIs and Rabbit cascade remain
  outside this repair.

- Recreate bounded local JMS consumers when only a plain injected helper or its
  constructor property changes. Snapshot native dependencies before destruction,
  drain owned consumers before reconstructing their owners, and preserve original
  and added callbacks. Do not rebuild an already-current listener twice when the
  same property also feeds its own constructor. Direct-only consumer property
  rebuilds are refused before destruction. Unsupported ownership is refused; failed reconstruction
  reports partial application. Rabbit and Kafka have their separately bounded repairs above.

- Preserve native constructor dependency bookkeeping during direct singleton
  class refreshes on Spring 5.3.39 and 6.1.14 for the bounded plain constructor
  path. Repeated refreshes re-resolve current dependencies without replaying old
  dependency names or clearing unrelated definitions. This does not yet coordinate
  messaging consumers when only their helper or properties change.

- Register added listeners with Spring Kafka 3.2.4 by recognizing its removed
  retryTemplate field within the verified version and preparing the native
  endpoint ID before registration. Unknown versions and unsupported factories
  retain their refusal guards.
- Accept native jakarta.jms.Message replies from added Spring JMS callbacks,
  preserving javax replies and native conversion/correlation behavior.

- Spring method-security policy edits refresh plain factory products as well as
  stereotype classes. Removing the last security annotation also refreshes the
  rules held by an existing proxy; body-only helpers keep their metadata gate.

- Plain Spring factory products refresh existing transaction and cache annotation
  metadata after relevant class saves, without entering bean recreation. Body-only
  helpers retain the metadata relevance gate; held-proxy rollback/cache behavior
  and cold-product guards are covered by dedicated reload tests.

- Added Kafka callbacks accept exact `groupId=""` and preserve native listener-ID
  or factory-group selection. Real broker delivery, repeated body/topic saves,
  removal and shutdown are observed against normal Spring Kafka2.9.13 controls
  on JDK17/21; required listener literals remain guarded.

- Added event listeners recognize Spring 6.1.14's native restricted transaction
  factory, including async and transaction-phase callbacks in transaction-enabled
  contexts. Custom factory subclasses, duplicate transaction factories, invalid
  ordering and extra advice on added phase callbacks remain unsupported.

- Registered plain MVC singleton interceptors use current recreated bean identities
  and dependency state after class reload on measured Spring5.3.39/6.1.14 and JDK17/21.
  Supported DispatcherServlet lookups follow recreated mappings while native order
  and path matching remain intact; unsupported routing is retained in the restart ledger.

- Added exception handlers work with the measured Spring 6.1.14 constructor-Function
  resolver path on stock JDK17/21, including local/controller-advice selection,
  existing/new endpoints and repeated saves. Unknown factory shapes still refuse
  the hook; Spring5.3.39 retains its direct-constructor path.

- Separately reloaded watched callers directly read/write added instance fields
  through the same store as the owning class, preserving first-read values,
  explicit null writes and later saved-body values. Null instance receivers
  raise NullPointerException instead of returning a default or dropping a write.


- Core JVM documentation states measured field and serialization scope. The
  current IntelliJ description states Reclazz's superclass policy rather than a
  universal JVM rule.

- Spring Data refresh now recognizes the actual repository hierarchy, refreshes
  each warm singleton product once, and re-points ordinary singleton consumers
  by product identity. Ordinary `@Repository` DAOs are no longer recreated twice.
  Lazy/cold products are not created for capture; failed recreation is not
  reported as repository success.
  Shape-preserving repository interface edits now reach that refresh from the
  real watcher; temporary missing-type results during recreation are invalidated.
- Added Backoffice socket actions now produce a restart finding instead of
  silently relying on an unverified widget registry API. Existing action bodies
  and separate label/config paths retain their reload behavior.
- README and the IntelliJ description distinguish retained JVM/object state from
  recreated bean state, and no longer present unverified specialized competitor
  behavior as an unconditional negative.

- Version preparation validates all release metadata and stages all four outputs
  before replacing files, restoring originals on caught update failures. Plain
  changelog bullets also generate IDE change-notes without leaving mixed versions.
- Superclass diagnostics now state Reclazz's unapplied hierarchy and restart
  requirement without universal JVM claims or premature method-application
  success. Live-agent regression checks partial/refused receipts, retained
  restart notes, repeated saves and ordinary recovery.
- MCP scan/pending/diagnose report connection, invalid-handshake and missing
  diagnostic-response failures as tool errors. Malformed agent handshakes no
  longer end stdio; scan success describes dispatch without claiming completion.
- MCP initialization negotiates its implemented `2024-11-05` protocol instead of
  echoing unsupported client versions, and rejects missing or blank versions.
- MCP rejects malformed request shapes, non-string tool arguments, invalid timeouts
  and control characters without ending the stdio session. Bounded strict JSON
  frames resume at the next line, and diagnose names cannot inject socket commands.
- The Gradle plugin resolves the agent at its own packaged version, independently
  of the application's version, and does not resolve the agent when disabled.
- Maven agent arguments preserve paths containing spaces or quotes as a single
  JVM argument. The quoting parser is tested without adding a runtime dependency.
- Invalid MCP ports return a not-attached result without terminating the stdio
  session. Gradle status requires an agent handshake before reporting attached.

### Documentation

- Unify home, comparison, privacy, license and docs navigation/footer; share theme
  and search, preserve bilingual home, and improve responsive content layouts.

- Consolidate documentation in main/docs, generate the complete website reference,
  and reduce README to a concise project entry point. Derive setup excerpts, support
  matrix, AI discovery and version labels from canonical sources; align security
  and publishing guidance and validate source anchors.

- Add held Spring Data repository evidence across a prepared-schema native JPA
  factory swap, including validation retry and opt-out/ambiguity refusals on
  H2/Spring 6 and JDK17/21. No agent runtime behavior changes.

- Add SQL-native Spring Data watcher evidence on H2/Spring 6 and JDK17/21,
  including query errors and valid-save recovery; distinguish current dependent
  recreation from excluded retired external owners. Agent runtime behavior is unchanged.

- Add real broker/file-watcher evidence for plain Service/Repository messaging
  receivers and Kafka factory/concurrency/startup/group options on JDK17/21.
  All seven follow-up records have scoped delivery/reload observations;
  broader variants remain explicitly unverified.

- Record Kafka/JMS/Rabbit messaging evidence from fresh JDK 17/21 broker runs;
  distinguish watched delivery, component contracts and unverified variants.
  This evidence package changes no agent runtime behavior.

- Record current properties/XML/message/template evidence with separate watcher,
  component and unsupported-resource scopes; narrow record-holder, native Boot 3
  and packaged-template claims to their available evidence. No agent runtime
  behavior changes in this evidence package.

### Build

- Compile SAP automation in a separate premium source set while retaining the
  complete Apache-2.0 canonical agent. Add a local core-only verification jar;
  published and bundled agents continue to include the automation module.

- Test waits measure elapsed time with `System.nanoTime`, so a host that sleeps
  during a run no longer expires them on wake. The RabbitMQ harnesses find and
  tag the pinned image through `docker image ls`, which works with the
  containerd image store. The SAP SDK interceptor probe compiles against the
  premium classes.

## [1.3.0] - 2026-09-17

### Fixed
- Computed constructor and native scalar factory `@Value` changes can recreate
  singletons protected by standard classic/modern method security, optionally with
  transaction advice. Native authorization, commit/rollback and supported holder
  repair survive property saves on JDK and CGLIB proxies. Candidate checks never
  initialize deferred security advice; missing/custom/filtering infrastructure is
  held before live changes. Verified on Spring 5.3.39 / Security 5.7.11 and
  Spring 6.1.14 / Security 6.3.4, including real file-watcher tests.
- Added ordinary service methods accept fixed, parameterless composed
  `@PreAuthorize`/`@PostAuthorize` markers on the supported classic and modern
  Spring Security paths. Nested policies and class defaults use native authorization;
  each required modern pre/post advisor must be present. Mixed, parameterized and
  duplicate-policy graphs are refused before the body. Real-agent tests cover
  saved policy/body changes and removal/restoration on both application loaders.
- Added JMS listener methods can return synchronous String, byte array, Map,
  JMS Message or Spring Message replies through Spring's native adapter.
  Direct method `@SendTo`, caller `JMSReplyTo` priority, correlation, null results
  and local transaction redelivery are verified with Spring JMS 5.3.39 and
  ActiveMQ 5.19.11, including actual-agent saves in normal and child class loaders.
- `reloadBoundary=request` also protects Spring 6 Jakarta MVC `Callable`,
  `WebAsyncTask` and `DeferredResult` lifetimes through native completion, including
  timed-out Callable workers that ignore cancellation. The transformed servlet
  descriptor selects the API namespace. Real HTTP and lifecycle tests cover
  Spring 6.1.14 / Tomcat 10.1.60 alongside the existing Spring 5 path.
- Newly added public no-argument void scheduled methods support direct `@Async`
  through the application's native executor and error handler on Spring 5.3.39.
  Direct transaction/cache advice runs on the worker. Saves update subsequent
  submissions while accepted work retains its target/body; removal cancels future
  ticks. Standard async proxy identity/order is checked, and class-level async
  metadata is refused instead of silently running synchronously.
- Ordinary added service methods support pure composed `@Cacheable`, `@CachePut`,
  `@CacheEvict` and `@Caching` annotations through native Spring cache operations.
  Nested aliases, class defaults, saved metadata changes and held CGLIB references
  are verified on Spring 5.3.39. Unsupported mixed graphs, async/generic operations
  and composed-cache callbacks are refused before their bodies.
- Added `@Bean` factories can refresh scalar `@Value` arguments on property saves
  for their existing unproxied singleton products. Saved parameter metadata drives
  candidate checks and recreation; invalid values preserve the live product and
  environment. Definition/supplier ownership is verified, aliases and supported
  holder references follow replacements, and arbitrary suppliers remain excluded.
- Added `@Bean` factories support direct Boot `@ConditionalOnProperty`,
  `@ConditionalOnBean` and `@ConditionalOnMissingBean` through native saved-metadata
  evaluation. Configuration saves re-evaluate conditions and retire owned products
  and aliases; missing Boot metadata refuses registration. Verified with Boot
  2.7.18 / Spring 5.3.39, including inferred return types, parent contexts and
  normal/child-loader reloads. Other composed conditions remain unsupported.
- Added service method authorization also works with native `@EnableMethodSecurity`
  on Spring 6.1.14 / Security 6.3.4. Both pre/post policies are required independently;
  saved class defaults, lazy authentication, native observations and transaction/cache
  ordering are preserved. Unsupported matching filter/result advice is refused.
- Added ordinary singleton service methods can use direct `@PreAuthorize` and
  `@PostAuthorize` through the application's classic native Spring Security
  interceptor. Saved policies, class defaults, old CGLIB references and native
  transaction/cache ordering are covered on Spring 5.3.39 / Security 5.7.11.
  Unsupported security infrastructure and async/callback combinations refuse;
  pre-authorization denies before the body, post-authorization checks its result.
- New JPA entities can join a single Spring ORM persistence unit with
  `jpaRefresh=true` and Hibernate `hbm2ddl.auto=validate` when their schema is
  already prepared. Failed validation preserves the old native factory and
  managed-class list; a later body-only save retries the pending mapping.
  Candidate metamodels are checked before installation. Conflicting schema
  actions and changed pending metadata are refused. Verified on Spring ORM
  6.1.14 / Hibernate 6.5.3.Final / H2 with normal and AutoCompile reload paths.
- Opt-in `reloadBoundary=request` now keeps Spring 5 `javax` MVC `Callable` /
  `WebAsyncTask` and `DeferredResult` requests protected through native servlet
  completion. Admitted redispatches can finish while a reload drains; a Callable
  worker ignoring timeout cancellation remains counted until it exits. Default
  immediate reloads are unchanged. Verified with Spring 5.3.39 and test-only
  embedded Tomcat 9.0.121; Jakarta async and WebFlux remain outside this scope.
- Async bean refresh does not install the same standard advisor twice on an
  existing proxy. Supported added async event callbacks no longer receive the
  generic scan-invisible method warning.
- Condition resource lookup uses the application's classloader during reload,
  preserving context protocol resolvers and restoring the caller's loader even
  when resource resolution fails.
- New component classes evaluate class-level `@Profile` and `@Conditional`
  against the running Spring context before registration, including composed
  annotations and both condition phases. Rejected or unevaluable conditions stop
  both reload paths before class initialization. A single auto-compiled component
  no longer tries to report a class swap when it was only registered or filtered.
- A method first called after reload retains a receiver's proxy/override dispatch,
  so an existing Spring proxy still applies its advice on that first call.
- Register new components with the application loader captured by Spring's bean
  factory, so background file watching also finds classes in a child classloader.
- Validate the AST even when a quoted `#{` inside a single `@Value` expression
  sends it through template parsing. Unsupported operations in dormant branches
  now hold the property save without changing the environment or live fields.
- New component classes honour singleton/prototype scope and defer lazy or
  prototype creation until lookup. Custom scopes and scoped proxies are refused
  before registration instead of silently becoming ordinary singletons.
- Correct the usage guide's stale Jakarta/proxy exclusions and its claim that
  additional transaction/cache advice on added scheduled/event methods is supported.
- Retry the config write's atomic move past a transient Windows sharing violation,
  so a save no longer fails when another process has the target file open.

### Added
- Added ordinary service methods accept supported runtime composed transaction
  annotations, including nested composition, `@AliasFor` and class defaults.
  Native Spring owns transaction manager selection, propagation and rollback;
  unsupported mixed metadata is refused before the method body runs.
- Computed constructor and native scalar `@Bean` property arguments refresh on
  supported standard transaction-only JDK/CGLIB proxies. Native Spring recreation
  preserves commit/rollback and replaces surviving plain holders' proxy references.
  Invalid candidates stay held; extra/custom advice and unsupported target sources
  remain outside this path, and live lifecycle failures still report Partial.
- Added instance `@Bean` methods in default/full `@Configuration` accept supported
  dependency and `@Value` arguments. Enhanced configuration calls preserve first
  creation arguments, singleton identity, native null-stub resolution and prototype
  arguments, with nested/concurrent/context isolation and exception cleanup.
- Property saves recreate existing native `@Bean` singleton products whose scalar
  `@Value` factory arguments change. Every factory value is checked before live
  recreation, including unchanged expressions, while Spring retains dependency
  injection, lifecycle and alias behavior. Unsupported creation policies hold the
  candidate; factory failures report partial application without a rollback claim.
- Direct `@Async` on supported added service methods with `void`, `Future` or
  `CompletableFuture` results. Concrete generic signatures reach native metadata
  consumers, while Spring owns executor selection, outer future completion,
  exception handling and worker transaction/cache behavior. Removing async advice
  can restore ordinary synchronous Future-returning calls.
- Direct `@Async` on supported added public void `@EventListener` methods uses the
  application's native executor and uncaught-exception handler. Transaction/cache
  advice runs inside the submitted invocation. Queued work retains its admitted
  target and direct body across reload/removal, while later events use the new
  listener. Standalone, scheduled and transactional-phase async additions remain
  outside this scope.
- Added `@KafkaListener` methods resolve topic and group expressions through the
  application's native processor. `__listener` refers to the real singleton;
  temporary bindings are restored on success/error, and later saves re-evaluate
  routing while preserving consumer retirement and partial-registration cleanup.
- Added `@RabbitListener` methods resolve queue expressions through the application's
  Spring processor, including bean-provided names, `Queue` objects and lists.
  Later listener saves re-evaluate routing; expression errors clean up partial
  registrations and a valid save retries.
- Direct `@Conditional` on supported added `@Bean` methods evaluates saved native
  method metadata against the live Spring context in the registration phase.
  Later saves re-evaluate conditions, remove inactive products and aliases, and
  recover after condition errors. Composed Boot conditions remain unsupported.
- Direct transaction/cache advice on supported public methods added with
  `@Scheduled` or ordinary `@EventListener`. Native operation interceptors now
  handle these callbacks, including checked rollback, cache eviction and cached
  returned events. Private/final/generic or inherited advised callback shapes
  remain refused; added transaction-phase listeners and Async remain separate.
- **`${property}` in a message listener's selection metadata.** Beyond the
  destination, a `@KafkaListener` `groupId` and a `@JmsListener` `selector` added
  at runtime may now be a `${property}` placeholder, resolved by the
  application's own value resolver. Real-broker tests confirm the Kafka consumer
  group is the resolved value and the JMS selector filters as configured. Tracking
  identifiers stay literal, and `#{SpEL}` stays out of scope.
- **Template `@Value` expressions follow property changes.** A mixed text and
  `#{...}` value such as `host:#{${port} + 1}` on a scalar field or constructor
  parameter is now re-evaluated when a referenced property changes, alongside the
  single-expression and inline-collection forms. Each embedded expression is
  checked against the same side-effect-free rules, so a placeholder that resolves
  into a bean or type call holds the whole save as uncheckable and leaves every
  old value in place.
- **Inline list and map `@Value` expressions follow property changes.** A
  computed `@Value` on a `List`, `Set`, `Map` or array field, such as
  `#{ {${a}, ${b}} }` or `#{ {'x': ${a}} }`, is re-evaluated when a referenced
  property changes, alongside the scalar expressions already supported. The
  inline collection AST is side-effect-free and every branch is still checked
  before evaluation, so an uncheckable candidate holds the whole save and leaves
  all old values in place. The type converter now receives the field, so generic
  element types convert. Bean/method calls, `T(...)`, `new` and templates stay
  out of scope.
- **Jakarta lifecycle methods added after startup on Spring 6.** A
  `@PostConstruct` or `@PreDestroy` added to a running singleton is now honoured
  in the `jakarta.annotation` namespace as well as `javax.annotation`, so the
  feature works on Spring 6 as it did on Spring 5. The adapter recognises both
  descriptors and the reloader accepts a `CommonAnnotationBeanPostProcessor`
  wired for either namespace, including Spring 6.1's set of annotation types. A
  separate real Spring 6.1 test graph exercises init/destroy order, instance
  identity, six saves, removal and context close with jakarta annotations.
- **Custom stereotypes register a new bean class after startup.** A brand-new
  class carrying a custom meta-annotated stereotype, not only a direct
  `@Component`/`@Service`/`@Repository`/`@Controller`/`@RestController`, is now
  registered as a live bean. The registrar resolves the stereotype and the bean
  name through Spring's own merged-annotation and bean-name generation, so a
  composed stereotype and an `@AliasFor` name are read exactly as component
  scanning reads them at startup. Common definition metadata is retained; the
  scope and lazy-creation corrections are listed above. A class with no stereotype is still left alone.
- **`${property}` destinations for message listeners added after startup.** A
  `@KafkaListener` topic, a `@JmsListener` destination or a `@RabbitListener`
  queue added at runtime may now be a `${property}` placeholder instead of a
  literal. The application's own value resolver resolves it, the same as at
  startup, so the listener consumes from the configured destination. A `#{SpEL}`
  expression stays out of scope. Real-broker tests (embedded Kafka, embedded
  ActiveMQ, a RabbitMQ container) add a placeholder listener, deliver a message
  to the resolved destination, and remove it.
- **`@Scheduled` and `@EventListener` methods added to a proxied singleton.** A
  service that is already a standard transaction or cache proxy can gain a
  scheduled task or an event listener after startup. The method is unwrapped to
  run on the real target, so it reads the live fields instead of the proxy's.
  Additional transaction/cache advice on the added callback itself remains
  unsupported. The
  existing proxy advice keeps working, and a later save can edit or remove the
  method. A frozen proxy, a non-singleton target source, or a proxy carrying a
  non-standard advisor is named and left for a restart; `@Async` stays out of
  scope. Real-agent reload tests cover both class loaders.
  [Scheduled scope](docs/usage.md#scheduled-methods-added-after-startup),
  [event scope](docs/usage.md#event-listener-methods-added-after-startup).
- **`@Lazy`, `@Scope` and `@Profile` on `@Bean` methods added after startup.**
  A direct `@Lazy` factory is created on first access instead of when the save
  applies, and is destroyed normally once created; `@Scope("prototype")` hands
  out a distinct instance per lookup and is not tracked for destruction; a
  direct `@Profile` registers the bean only when the running `Environment`
  accepts its expression, evaluated by Spring itself, and a later save that
  changes the expression re-evaluates it so the bean joins or leaves on an edit.
  Arbitrary `@Conditional`, web or custom scopes, and scoped-proxy `@Scope` are
  refused with a named reason rather than silently ignored. Lite and default
  `@Configuration`, instance and static factories are covered. Real-agent
  reload tests cover both class loaders; a stock JDK is enough.
  [Scope and lifecycle](docs/usage.md#bean-methods-added-after-startup).

## [1.2.1] - 2026-09-10

### Fixed
- **Compatible with IntelliJ 2026.2.** The `until-build` was capped at `261.*`,
  so the Marketplace flagged the plugin as incompatible with IDE build 262 and
  stopped offering it to users on that release. The range now extends through
  `262.*`. No agent or plugin code changed; the verifier still reports
  Compatible from 2023.3 through 2025.2, the newest this toolchain resolves.

## [1.2.0] - 2026-09-10

### Fixed
- **Added MVC endpoints in child classloaders.** Controllers loaded by Tomcat
  and other child loaders can expose reload-added endpoints without a second
  privileged lookup. Local/advice exception handling, binding and model methods
  keep the original controller receiver. Regression tests cross a real unnamed
  module boundary and exercise five saves with real HTTP responses.
- **SAP reload reliability.** ImpEx REMOVE detection covers macro headers and
  refuses unresolved/recursive headers by default. Failed property writes stay
  pending for an identical save; successful keys keep their own baseline.
  Code generation preserves real edits inside the own-touch window and releases
  its queue atomically. Interceptor reload captures old mapping identities and
  updates the SAP registry after Spring refresh; missing/failed updates no longer
  earn a success effect. The integration test now saves a product, requires one
  invocation with the current nonce/version and rolls back. Corrected circular
  Tomcat setup examples and obsolete blanket restart limitations. The old DAO
  constant check no longer claims Hibernate L2 coverage.

### Added
- **New bean methods on default Configuration.** Added overridable, no-argument
  instance factories resolve inter-bean and external calls through Spring's
  singleton registry, including aliases and existing configuration references.
  Native dependency tracking and circular-creation errors are preserved; static
  calls retain ordinary Java semantics. Parameterized instance factories and
  additional proxies remain outside the full-configuration scope.
- **Transaction listeners added after startup.** Supported direct `void`
  `@TransactionalEventListener` methods use Spring's native four transaction
  phases, fallback, conditions and ordering. Ordinary added listeners also work
  with the standard transaction factory present. Reload/removal retires pending
  callbacks before condition evaluation; new events use the new registration.
  Cleanup failures remain retryable. Real H2 and startup-agent regressions cover
  commit/rollback and transactions held open across edits, removal and restoration.
  See [scope](docs/usage.md#transactional-event-listeners-added-after-startup).
- **Selected Spring XML singleton recreation.** Existing constructor arguments,
  static/instance factory methods and explicit init/destroy metadata can change
  in `*-spring.xml`. Native replacement recreates supported dependents and repairs
  writable direct holder fields across saves. Exact resource ownership, type and
  graph checks run before destruction. Failed creation attempts restoration and
  reports callback side effects and restoration failures. Per-context value copies
  isolate placeholder resolution; parsing uses the application bean classloader.
  See [scope](docs/usage.md#xml-singleton-recreation).
- **Richer arguments for added `@Bean` factories.** Instance and static factories
  now accept concrete generic collections/maps, reference arrays, `Optional`,
  Spring `ObjectProvider`/`ObjectFactory`, and direct `@Value` parameters including
  primitives. Spring retains generic selection, qualifiers, ordering and lazy
  provider lookup. Saved parameter names remain local to hidden metadata, including
  names after wide primitive slots. Failed resolution prevents factory invocation;
  a corrected configuration save recovers. Property-only saves do not recreate
  these factories. Generic returns, wildcards and raw generic injection remain
  unsupported. See [scope](docs/usage.md#bean-methods-added-after-startup).
- **YAML and removed Boot configuration keys.** Already-loaded local YAML and
  properties files reload through their original source positions. Nested values,
  lists, key/file deletion and restoration preserve higher-priority overrides.
  Removed values fall back to lower sources/defaults; writable mutable property
  beans retain their identity. Validation holds rejected candidates across
  contexts, and partial binding failures remain retryable. Active document
  topology and config imports stay fixed. Verified on Boot 2.7.18; SnakeYAML is
  test-only. [Scope](docs/usage.md#yaml-and-removed-configuration-keys).

- **JSON input and fields added to running DTOs.** Jackson can discover new void
  setters and instance fields on a stock JDK, populate new or existing mutable
  objects and serialize their current values. Saved field/method metadata keeps
  aliases, ignore/access/null rules, generic conversion and custom deserializers.
  Repeated saves rename, remove and restore properties across application
  classloaders. Final added fields remain unwritable. Verified with Jackson 2.13.5.
  [Scope](docs/usage.md#jackson-properties-added-after-startup).

- **Lifecycle methods added to running singleton components.** Supported new
  javax `@PostConstruct` / `@PreDestroy` methods run through Spring creation and
  destruction. New instances initialize after injection and retain their added
  destroy entry body through later edits/removal. Private callbacks, existing
  lifecycle order, real resource cleanup, failure handling and independent
  contexts are covered. Verified on Spring 5.3; annotation API is test-only.
  [Scope and policy](docs/usage.md#lifecycle-methods-added-after-startup).

- **Rabbit listeners added to running singleton components.** Supported new
  `@RabbitListener` methods use Spring's processor and simple queue containers.
  Repeated saves edit queues, remove and restore listeners. Original listeners
  retain Spring's metadata handling, including generated IDs; added-method
  restrictions apply only to additions. Worker completion
  is tracked beyond channel shutdown before bean recreation; timeout/retry,
  ID ownership and mixed-broker refusal are covered. Tests use a pinned real
  RabbitMQ Docker broker and test-only Spring Rabbit dependencies.
  [Scope](docs/usage.md#rabbit-listeners-added-after-startup).

- **JMS listeners added to running singleton components.** Supported new
  `@JmsListener` methods register through Spring's processor and queue container
  factory. Owned consumers finish destruction before singleton recreation;
  later saves edit destinations, remove and restore listeners. ID ownership,
  unfinished shutdown/retry and unrelated consumers are checked. Real broker
  tests preserve local transaction rollback/redelivery. JMS dependencies are
  isolated from the existing test classpath and never ship with the agent.
  [Scope](docs/usage.md#jms-listeners-added-after-startup).

- **Kafka listeners added to running singleton components.** Supported new
  `@KafkaListener` methods register through the application's Spring Kafka
  processor and record container factory. Direct listener-class reloads stop
  owned consumers before bean recreation and support later body/topic edits,
  removal and restoration, while retaining unrelated containers. Duplicate IDs
  and unsupported added-listener shapes are reported. Real embedded-broker
  tests use test-only dependencies.
  [Scope](docs/usage.md#kafka-listeners-added-after-startup).

- **Binding and model callbacks added to running controllers and advice.**
  Supported plain beans can gain `@InitBinder` and `@ModelAttribute` methods on
  a stock JDK. Existing/new endpoints use Spring's named binding, model
  initialization, advice ordering and selectors across subsequent edits,
  removal and restoration. Unsupported metadata/receivers are refused.
  [Scope](docs/usage.md#binding-and-model-methods-added-after-startup).

- **Exception handlers added to running controllers and advice.** Supported
  plain controllers and controller advice can gain entirely new
  `@ExceptionHandler` methods on a stock JDK. Spring retains handler selection,
  local priority, advice selectors and its argument/response pipeline; existing
  and added endpoints follow edits, removal and restoration. Repeated exception
  cache rescans preserve response-body advice registrations. Unsupported
  metadata/receiver shapes are refused. No new dependencies.
  [Scope](docs/usage.md#exception-handlers-added-after-startup).

- **Transaction and cache operations on added service methods.** External
  companion-method calls on supported singleton beans now use the application's
  real Spring interceptors and actual target. H2 and real-agent tests cover
  commit/rollback, cache hits/put/eviction, combined operations, metadata changes,
  removal/restoration and old/new bean references. Unsupported advice/receiver
  shapes fail explicitly; existing-method and self-call dispatch remain separate.
  Spring JDBC/TX and H2 are test-only. See
  [scope](docs/usage.md#operations-on-added-service-methods).
  Added plain methods on classes without operation routes retain typed dispatch
  without per-call argument boxing; route publication activates interception on
  already-linked call sites.

- **Edited pointcuts reach existing Spring singleton proxies.** Supported JDK and
  CGLIB proxies update their aspect advisors in place, preserving injected
  references, target state and unrelated advice. Real HTTP tests cover matching
  changes across four saves for component and factory-registered aspects.
  Invalid pointcuts keep existing chains; unsupported beans are named. Previously
  unproxied objects still need a restart. AspectJ is test-only; no weaving is
  enabled. See [scope](docs/usage.md#edited-aspect-pointcuts).

- **Jackson getters added to live DTOs on a stock JDK.** Added getters now reach
  Jackson's property discovery and invoke their current companion bodies. Real
  HTTP tests cover old/new objects, naming, inclusion, private annotated getters,
  custom serializers and property rename/removal/restoration across saves.
  Runtime annotations on added instance fields are refused instead of ignored;
  place serialization annotations on the getter for this path.
  Spring-managed mapper caches also drop Jackson 2.13's read-only serializer
  snapshot. Jackson remains a test-only dependency. See
  [scope](docs/usage.md#jackson-getters-added-after-startup).

- **Conditional initial values for fields added to existing objects.** Isolated
  ternary and short-circuit expressions in single-constructor classes now run
  on first read using the object's current state, without replaying its
  constructor. Selected branches, primitive/reference results and prior writes
  (including null) follow the existing field-store lifecycle. Unsafe control
  flow, constructor arguments, multiple constructors and shared writes are
  refused. See [scope and example](docs/usage.md#new-field-values-on-objects-that-already-existed).

- **Conditional initial values for static fields added after startup.** Isolated
  ternary and short-circuit expressions now initialize the added field on a stock
  JDK, including nested conditions and reference/primitive values. Only the
  selected branch runs; unrelated static blocks and already initialized fields
  are preserved. External control flow, loops, shared writes and unsupported
  local/exception handling shapes are refused. See
  [scope and example](docs/usage.md#added-static-field-values).

- **Static `@Bean` methods added after startup.** Supported configurations can
  now gain static factories, including private methods and required reference
  bean arguments. Calls reach the current static companion body without an
  instance receiver. Parameter names, qualifiers, primary selection, aliases
  and the existing product lifecycle are preserved. The existing configuration
  and infrastructure restrictions still apply. See
  [scope and example](docs/usage.md#bean-methods-added-after-startup).

- **Returned events from `@EventListener` methods added after startup.** A
  supported listener can return a single event object for Spring to publish,
  preserving its identity. Null results and skipped invocations publish nothing;
  edits and removal follow the existing listener lifecycle. Non-single and async
  result shapes are refused, including actual values hidden behind `Object`.
  See [scope and example](docs/usage.md#event-listener-methods-added-after-startup).

- **Aliases for `@Bean` methods added after startup.** Multiple `name`/`value`
  entries register one singleton with aliases, available to same-save factory
  arguments. Later saves update the names; removal and failed creation clean up
  owned registrations. Name collisions refuse the affected factory, and alias
  cleanup preserves externally retargeted bindings and replaced beans. See
  [scope and lifecycle](docs/usage.md#bean-methods-added-after-startup).

- **Selection metadata for `@Bean` methods added after startup.** Direct method
  `@Primary` and `@Qualifier` annotations now participate in Spring candidate
  selection, including providers added in the same save and qualifier values
  different from bean names. Later saves update or remove the metadata. Missing
  or ambiguous matches are reported and a corrected reload recovers. Class-level
  policies and composed qualifiers remain outside scope. See
  [scope and lifecycle](docs/usage.md#bean-methods-added-after-startup).

- **Required bean arguments for `@Bean` methods added after startup.** Factories
  can take non-generic reference bean parameters. Spring resolves types, primary
  candidates, direct parameter qualifiers and preserved parameter names. Each
  creation obtains current dependencies, including beans added in the same save,
  and records dependency names with its factory. Missing, ambiguous or null
  dependencies prevent the factory call and produce a parameter-specific reason;
  a corrected reload recovers. Optional, collection/provider, primitive/array and
  `@Value` parameters remain outside scope. See
  [scope and lifecycle](docs/usage.md#bean-methods-added-after-startup).

- **`@Bean` methods added after startup on a stock JDK.** Supported no-argument
  object factories on direct `@Configuration(proxyBeanMethods=false)` singletons
  register through hidden delegates and Spring bean definitions. Spring injects
  and initializes the product; subsequent saves recreate it and removal cleans
  owned registrations. Existing names and externally replaced registrations are
  preserved by the added-factory reloader. Unsupported metadata and failed
  factories are reported. See [scope and lifecycle](docs/usage.md#bean-methods-added-after-startup).

- **`@Value` follows indirect property dependencies.** Changing a source key now
  updates fields and rebuilds supported constructor beans that read it through
  `${...}` property-value chains. Selection follows Spring placeholder resolution
  and source priority, including nested keys and defaults, without flattening
  aliases or adding derived keys to the accepted candidate. Invalid selected
  values are checked before live writes; unreadable, cyclic or oversized traces
  that cannot determine affected targets hold the save as uncheckable. See
  [scope and examples](docs/usage.md#indirect-value-dependencies).

- **Computed `@Value` constructor arguments follow property saves.** Supported
  scalar expressions on directly constructed, unproxied singletons with one
  constructor are checked before bean destruction. All `@Value` arguments on
  an affected constructor are checked, including unchanged expressions and
  placeholders resolving to SpEL. Valid changes recreate the bean through Spring
  and re-point surviving singleton holders; unsupported creation policies hold
  the candidate with a reason. Constructor/lifecycle failures during live apply
  remain partial and are not rolled back. See
  [scope and lifecycle](docs/usage.md#computed-value-constructor-parameters).

- **Computed `@Value` fields follow property saves.** Scalar instance fields
  using whole arithmetic/conditional SpEL expressions over `${...}` placeholders
  are checked and recalculated without recreating their bean. Invalid expressions
  or conversions hold all candidate keys before live writes. Unsupported nodes,
  including nodes in untaken branches, are named without evaluating them and
  hold the candidate as uncheckable. The application's conversion service is
  preserved. Constructor support is described separately above. See
  [scope and example](docs/usage.md#computed-value-fields).

- **Event listener methods added after startup on a stock JDK.** Direct
  `@EventListener` methods with one reference parameter and a `void` return on
  unproxied Spring stereotype singletons receive matching events through a
  hidden adapter. Spring handles event types, conditions and `@Order`; each
  invocation reaches the current singleton. Further saves replace registrations,
  and removing the method or annotation stops delivery. Unsupported shapes are
  reported. See [scope and example](docs/usage.md#event-listener-methods-added-after-startup).
  Listener refresh now scans only the affected beans and releases their old
  adapters from both the multicaster and context registry. A real Spring
  regression previously delivered an unrelated listener's event twice after
  refreshing another class; it now delivers once.

- **Schedule methods added after startup on a stock JDK.** Direct `@Scheduled`
  and `@Schedules` declarations on no-argument `void` instance methods of
  unproxied Spring stereotype singletons are registered through hidden
  adapters. Subsequent saves replace the registration and target the current
  bean; removing the method or annotation, or closing the context, cancels it.
  Unsupported shapes and registration failures are reported. No new dependency
  or agent option is required. See [scope and example](docs/usage.md#scheduled-methods-added-after-startup).

- **Invalid property saves keep the running configuration.** Non-SAP Spring
  `.properties` changes are checked on detached targets with Boot's binding
  policy before live application. Rejected or uncheckable candidates remain
  pending with all their changed keys and logger levels. Acceptance records
  the exact checked file version, including across request-boundary waits.
  Interrupted work accepts nothing; post-check failures are reported as
  partial and are not rolled back. See [usage and limits](docs/usage.md#property-changes-keep-the-last-working-values).

  | Measurement | Before | After |
  |---|---:|---:|
  | Live values changed by invalid timeout in the six-value regression | 3 | 0 |
  | Failing cases in the initial three-test regression | 2 | 0 |
  | Keys offered again after fixing only the timeout | 1 of 2 | 2 of 2 |

- **A build's output is published whole, or held.** AutoCompile stages all modules before publishing successful output; IntelliJ BUILD signals hold external class changes until a complete byte snapshot is accepted. Newer builds invalidate pending acceptance; missing results keep output held and appear in HEALTH.

  Measured with `AutoCompileHoldsABrokenPackageTest` and
  `BuildSignalHoldsClassFilesTest` in child JVMs:

  | Measurement | Before | After |
  |---|---:|---:|
  | Failed source attempts that changed Service.class (2 cases) | 2 | 0 |
  | A's live value before external build success (initial value 1) | 2 | 1 |

  After fixing or deleting only the broken source, the held Service reaches
  value 2. After a successful external build, both held classes reach value 2.
  AutoCompile publication I/O failures may leave some files replaced on disk;
  no agent reload starts for that attempt. See [usage and limits](docs/usage.md).

- **Spring cache eviction follows observed dependencies.** Editing an
  unannotated helper now invalidates the cache regions computed through it.
  Nested cache hits carry dependencies to their callers; unrelated regions
  remain warm. Cache instances and class identities are tracked separately,
  including resolver-only caches. External compilation and AutoCompile use
  the same behavior. Attach, hook failure and bounded-ledger overflow retain
  conservative annotation fallback. Computations overlapping a reload clear
  their regions after the outermost synchronous interceptor exits; failed
  clears retain their records for retry and do not change application results.
  See [usage and limits](docs/usage.md#cache-dependencies-after-reload).

  Measured with `CacheDependencyReloadTest` in a real Spring 5.3.39 child JVM:

  | Measurement after helper changes from 10 to 20 | Before | After |
  |---|---:|---:|
  | Cached price, external compilation | 10 (stale) | 20 |
  | Outer cached quote, external compilation | 10 (stale) | 20 |
  | Cached price and quote, AutoCompile | 10 / 10 (stale) | 20 / 20 |
  | Unrelated description calculations | 1 | 1 |

  The subsequent service edit returns 21 from both caches while the description
  counter remains 1. `CacheComputationCrossingReloadTest` holds a first miss
  across reload: its caller gets 10, and the following call gets 20, for both
  ordinary and `sync=true` caching. The existing dispatch test measured a
  settled companion call at 2.96 ns before this feature and 6.10 ns after it
  in local sample runs. These are observations, not an isolated benchmark
  or a statistically established overhead estimate.

- **Opt-in class reloads between synchronous Spring MVC requests.**
  `reloadBoundary=request` waits for active dispatches, then applies the class
  batch and Spring follow-up before admitting new requests. A one-second
  drain timeout reopens admission and retains the edit until an idle boundary.
  External compilation and AutoCompile both use the boundary; AutoCompile
  compiles before closing admission. The default remains `immediate`.
  Startup `-javaagent` is required. Missing or failed MVC hooks defer class
  edits instead of silently disabling protection. Both servlet namespaces,
  nested dispatches, and exceptional exits are covered. Async work, filters
  outside the MVC dispatch, background jobs and resource reloads are outside
  the guarantee. See [usage and limitations](docs/usage.md#reload-between-requests).

  `RequestBoundaryReloadTest` holds a real Spring MVC dispatch across a
  method-body edit in a child JVM. The two numbers are the code versions
  observed by successive calls in the same request, not timings.

  | Measurement | Before | After (`request`) |
  |---|---|---|
  | Held request's two calls | `1:2`, mixed versions | `1:1`, original version |
  | Probe after drain timeout | `2:2` | `1:1`, admitted while edit waits |
  | Request after queued edit applies | `2:2` | `2:2` |

### Changed

- **The reload line says what the save touched.** `Reloaded OrderService
  (12ms): bean orderService re-created, mappings re-scanned, caches evicted`,
  and `; 1 thing now waits on a restart, ask PENDING` when the reload added
  to the restart ledger. Each Spring step used to print its own line after
  the swap line, so one save of a `@Service` was three agent lines and the
  answer to "what did it touch" was spread over them; measured in
  `ReloadSaysWhatChangedTest`, the same save is now two lines (the change
  detection and the reload), and the step sentences are printed under
  `verbose=true`. The reload line is emitted after the framework steps rather
  than before them, so it can carry them; the `RELOAD` and
  `STRUCTURAL_RELOAD` levels and the prefix of the message are unchanged. The
  IntelliJ status bar widget's tooltip shows the last reload line.

### Added

- **An instance field added by a reload gets its initialiser's value on
  objects that already existed.** The initialiser's own instructions are
  lifted out of the constructor, the way an added static's are lifted out of
  `<clinit>`, and run for each object on the field's first read from the
  field store; nothing else in the constructor is re-run. Measured in
  `AddedFieldInitialiserTest`: a live object that gained
  `cache = new ArrayList<>()`, `retries = 3` and `label = name.toUpperCase()
  + "!"` answered `NullPointerException` before and `size 1 retries 3 label
  HOLDER!` after, with the second read seeing the list the first read
  created. The first read cost 5.5 ms on that run, the later ones 0.3 ms.
  A value the application wrote first, null included, is kept, which needed
  the store to tell a written null from an empty slot. An assignment that
  reads a constructor argument cannot be lifted and is named with that
  reason, as before. Companion engine only: on JBR/DCEVM the field is real
  and pre-existing objects keep the type default. JRebel's FAQ says an added
  field "will not be initialized in existing instances", and HotswapAgent's
  ClassInit plugin covers static members.

### Added

- The README has a Documentation table naming every document under `docs/`
  and what each is for, held to the folder by a test; `docs/usage.md`
  points other clients and build tools at the protocol document.

### Added

- **CI builds and tests on JDK 17 and 21, and Dependabot watches the
  dependencies.** The agent runs on 17 through 25 and the two javacs compile
  the same source differently; an enum switch test passed for weeks on the
  maintainer's 21 while every run on CI's 17 failed. Linux now runs both,
  Windows stays on 17 for the path handling. Gradle dependencies (root and
  agent) and the workflow actions get weekly grouped update pull requests
  instead of being noticed when something breaks.

### Added

- **`scripts/release.sh X.Y.Z` cuts a release.** The seven commands in
  `docs/publishing.md` had two known ways to go wrong, a GitHub release
  forgotten four times and a signed zip uploaded under the wrong name, and
  the tag's workflow could only refuse a mismatched version after the tag
  was pushed. The script refuses first, naming everything at once: a dirty
  tree, a branch other than `main`, a `gradle.properties` version that is
  not the one asked for, a changelog or `plugin.xml` without an entry for
  it, an existing tag, a missing password or token. Then it verifies,
  signs, publishes (unless `--skip-publish`), tags, pushes, waits for the
  release and attaches the zip under the name every release has used.
  `--dry-run` prints the steps instead, which is what its test holds it to.

### Added

- `docs/usage.md` gains "When a Reload Goes Wrong": the way back is the
  way in (change the file back and save), what `DIAGNOSE`, `PENDING`,
  `HEALTH` and `sessionLog` answer, and the three ways to take the agent
  out of the picture without losing the application's state.

### Added

- **`sessionLog=<path>` records the session.** Every status line the agent
  emits is appended to the file with an ISO timestamp and its level, one
  per line, without colour codes or wrapping: what the console shows and
  then scrolls away, kept. Restarts of the same server append to the same
  file. A file that cannot be written is said once and costs the record,
  not the reload.

### Added

- The promise in `SECURITY.md` that nothing leaves the machine is a test:
  the shipped sources of the agent and the plugin open no HTTP or other
  client connection, and the only sockets are the status socket bound to
  loopback and the plugin's client to it, which names `127.0.0.1`. What the
  agent prints about a property change is the key, never the value; that
  was checked by hand and stays as it is.

### Added

- **`scripts/bump-version.sh X.Y.Z` prepares the release commit.** The
  version, the changelog's `[Unreleased]` section dated as `[X.Y.Z]` with a
  fresh `[Unreleased]` above it, and an `<h3>X.Y.Z</h3>` change-notes block
  seeded with the changelog's headlines, in one command instead of three
  edits copied from the last release commit. `docs/publishing.md` now says
  what patch, minor and major mean for this project and which tests pin the
  contracts a major bump is about.

### Added

- The plugin's persisted settings are a pinned contract: a test holds the
  component name, the `.idea/reclazz.xml` file and the thirteen property
  names with their defaults, because renaming any of them would reset that
  setting for every project on the next update with nothing saying so.
  Together with the argument table and the socket document, every surface
  another party depends on now has a test that notices a change.

### Added

- **Every agent argument is in the table, and the table is held to the
  agent.** Nine of the nineteen arguments the agent accepts (`watchDirs`,
  `excludeClasses`, `impexAllowRemove`, `jpaRefresh`, `structuralReload`,
  `platform`, `wrapOutput`, `transformDumpDir`, `verifyTransform`) were not
  in `docs/usage.md`. They are now, with the promise written down: an
  argument is never removed or renamed within a major version, and an
  unknown one is named and ignored rather than fatal. A test keeps the
  table equal to what the agent accepts.

### Added

- **The status socket is documented for clients other than the plugin.**
  `docs/protocol.md` says where the port file is, what the JSON lines
  carry, which levels there are, what the four commands answer, and how a
  Gradle or Maven build can send `SCAN` when it has finished writing class
  files. `ProtocolContractTest` holds the document to the server: the
  fields, the levels and the commands it lists are the ones the code has.

### Fixed

- **An edited constraint is re-read on Spring Boot 2 as well.** The
  validator's constraint cache was looked for behind
  `jakarta.validation.ValidatorFactory` only; Spring 5 and Boot 2 hold it
  behind `javax.validation.ValidatorFactory`, so on those the reload
  reported the constraints re-read while the old ones kept validating. Both
  names are asked now.

- **A call site created while its callee's reload had already landed could
  run its initial target once.** The dispatch table published a new call
  site into its map and only then pointed it at the callee's latest
  companion method, so a second thread bootstrapping the same key in that
  gap took the site as it was and threw "method not found" for one call;
  and a reload landing between a bootstrap's read of the latest target and
  its publication would have missed the site for good. Publication and the
  first retarget now happen under the same lock the reload takes. A test
  bootstraps one key from eight threads across four hundred rounds after a
  retarget and requires no initial target to run.

### Fixed

- **A JetBrains Runtime is recognised on a Turkish machine.** Three
  comparisons lowered a string with the machine's default locale, and in a
  Turkish one the capital I of "JetBrains" lowers to a dotless ı, so the
  runtime went unrecognised and the companion engine ran where the JVM
  itself would have redefined the class; `platform=HYBRIS` was not
  `hybris` either. Every case conversion in the agent names `Locale.ROOT`
  now, a test runs the two decisions under Turkish, and a source guard
  keeps a locale-dependent conversion from coming back.

### Fixed

- **SAP Commerce codegen runs on Windows.** The `ant build` behind an
  items.xml or beans.xml save looked for `setantenv.sh` and
  `apache-ant/bin/ant` and ran them through bash, so on Windows, where the
  platform ships `setantenv.bat` and `ant.bat`, every such save reported
  that the platform's ant was not found and left codegen to the developer.
  The launch now picks the pair the operating system has and runs the batch
  pair through `cmd.exe`; the platform path stays on the process's working
  directory rather than in the command line, on both.

### Fixed

- **Breakpoints bind in reloaded code on a stock JDK.** An edited method
  body runs in a companion class, and the companion was written without
  the original's `SourceFile` attribute: it had the new body's line numbers
  but no file for a debugger to map them to, JDI answered
  `AbsentInformationException`, and a breakpoint on a line of the new body
  could never bind. The companion now carries the source file name. A test
  attaches over JDI the way the IDE does, finds the companion, sets a
  breakpoint on a line only the new body has, and waits for it to hit in
  `Greeter.greet` of `Greeter.java`, in a method the IDE's default step
  filter does not skip. `docs/usage.md` gains a section on debugging
  reloaded code.

### Fixed

- **A reload that dies unexpectedly leaves a trail.** When a class-file
  reload ended in an error thrown rather than a failure returned, from the
  constant check, a new-bean registration or the reloader itself, the console
  said "did not finish" and nothing else heard of it: the session counters
  did not count it, no `reclazz.ReloadFailed` event was recorded, and
  DIAGNOSE answered that no reload had been attempted and the rebuilt bytes
  must have been identical, which sends the developer to their build for a
  failure that is in the log. All three now record it as a failure with the
  error's words. When the class had reloaded and the framework refresh after
  it was what died, DIAGNOSE says exactly that, and a class file that could
  not be read is recorded too.

- **A call from a reloaded body to a method another reload added no longer
  fails for good.** On a stock JDK a method a reload adds lives in the
  class's companion, not on the class, and a call site in an instrumented
  class reaches it through the dispatch table that class's reloads
  re-target. A call from a *companion*, an edited body, into another class
  went through a resolver that looked the method up on the class, found
  nothing, and failed the linkage; an `invokedynamic` whose bootstrap fails
  is failed for good, so every later call threw `BootstrapMethodError`,
  after the callee had been reloaded too. Measured with a caller and a
  callee saved together, the caller's new body calling a method the save
  added to the callee: every call failed and kept failing until the caller
  was reloaded again. A companion's call into another class now goes the
  way an instrumented class's does: the same bootstrap, the same site in
  the callee's dispatch, so it gets the callee's latest target on creation
  or when the callee is reloaded.

- **An edited override calls the parent it extends, not its own previous
  body.** Editing a method that calls `super` in a class whose parent had not
  itself been reloaded returned the wrong value, and kept returning it:
  `Derived.describe()` written as `"d2/" + super.describe()` served
  `d2/d1/b1`, the new prefix on top of the *old* Derived body on top of Base.
  The edited body runs in a companion class, whose super call resolved
  through the parent's public method; that is a trampoline whose call site
  finds the parent's renamed copy virtually, and since every instrumented
  class in the hierarchy names its copy the same way, from a child receiver
  that resolution lands on the child's own copy. A super call in an
  instrumented class already goes straight to the parent's renamed copy for
  this reason; the companion now follows the same rule, and falls back to
  the public method when the parent was never instrumented. Measured: 335
  million calls after such a reload, 325 million of them wrong, under 16
  threads; single-threaded it was simply the answer. Under load, with the
  parent reloaded first, the same defect showed as a few torn values during
  the child's reload, which is what `HierarchyReloadUnderLoadTest` had been
  catching in the full suite and nowhere else.

### Added

- **A reload can be traced back to the file it came from.** The last
  attempt DIAGNOSE reports for a class now ends with the class file the
  bytes were read from, or the `.java` file that was compiled in AutoCompile
  mode, so with two build outputs holding the same class the report says
  which one the JVM is running. The Flight Recorder events carry the same
  file as `source`, and the JVM's own class name, `Outer$Inner` included,
  where the console prints "Outer (inner class)" for every inner class of
  Outer alike. A class registered as a new bean is recorded as such, where
  DIAGNOSE used to say no reload had been attempted.

- **Reloads are JDK Flight Recorder events.** `reclazz.Reload` carries the
  class, whether the change was structural, the measured duration and what
  changed; `reclazz.ReloadFailed` the class and the reason. They appear
  under a Reclazz category in JDK Mission Control and in `jfr print`, on the
  same timeline as the garbage collections, safepoints and compilations
  around them, so a pause can be placed and a recording of a slow session
  can be sent instead of a console log. Nothing to configure: they are
  emitted whenever a recording runs, and a runtime built without
  `jdk.jfr` switches them off rather than failing a reload. See
  `docs/usage.md`.

### Changed

- `./gradlew :agent:unitTest` runs every test but the 24 end-to-end ones in
  about twenty seconds, for the inner loop; `:agent:e2eTest` runs just
  those; `test` is still the gate. The unused `TransformVerifier` is gone;
  the status server's start-up is a method of its own rather than forty
  lines inside the agent's initialisation. The README points at the session
  log, the protocol document and the two new usage sections.

- The JPA rebuild's two conditions, the `jpaRefresh=true` opt-in and
  whether the JVM applies added fields to a loaded class, are handed to
  `JpaMappingRefresh` by the agent at start-up instead of being read off
  the agent class's static state. Nothing there could be tested with the
  conditions true without starting the agent; now a test flips them, and
  `reload` no longer names the agent class at all.

- The generic Spring smoke test runs on the shared end-to-end harness like
  the other eighteen, instead of carrying its own copy of the process
  launch, the output reader, the fixture compiler and the Spring classpath
  filter; the filter is the harness's now, and the one other copy of it is
  gone.

- **One list says which files matter.** The watcher had its own list of
  extensions worth an event and the agent its classification of what to do
  with one, and the two had drifted: the watcher reported every `.xml`
  where four patterns are handled, so an unrelated XML save was hashed,
  queued and handled as nothing. The watcher now asks the classification
  (`ChangeKind.watched`), so a new kind of file is one classification rule
  and one handler, and a test requires every kind to carry a sample the
  watcher accepts while `pom.xml`, `web.xml` and `notes.txt` stay unwatched.

- **The reload thread and its queue are one class.** The executor, the
  stall watch, the class-file coalescing with its grace period, the
  callee-first ordering and the batch bracket were spread through the
  agent's 450-line start-up and three helpers beside it. `ReloadQueue` owns
  them; what is done per event and what a bracket means are handed in, so
  the queue is tested on its own without a thread, a clock or a sleep: one
  file goes straight through, several are one bracket, a straggler during
  the grace joins, and the bracket closes when a handler throws.

- **The agent's options and the class lookup no longer live in the
  composition root.** `AgentConfig` moves to `config`, which depends on
  nothing but `ui`; `ClassLookup` to `util`; and the watcher is handed a
  callback for the properties files it finds at start-up instead of calling
  the agent class. With the ledger's move this takes the two-way package
  dependencies from ten to four, and the layering test now pins that
  `platform`, `transform` and `watcher` do not know the agent either.

- **The restart ledger lives with the status reporter.** It was in `agent`,
  the composition root, and every reloader that noted a restart pulled
  `agent` in with it: ten pairs of the agent's packages depended on each
  other both ways, three of them through the ledger alone. It is reporting,
  so it sits in `ui` next to `StatusReporter`, and a test now pins the
  layering that leaves: `ui` references no other package, `util` only
  `ui`, and `spring`, `hybris` and `compiler` do not reach up into `agent`.
  The graph is read from the compiled classes, so a javadoc mention does not
  count and a new reference cannot hide.

- The agent's sources name the project's own classes through imports
  instead of fully qualified names inline: 322 such sites across 59 files,
  now none outside string literals and the bootstrap package, whose classes
  reference nothing but each other and the JDK. The platform stub the
  watcher tests use is one shared class instead of seven nested copies, six
  identical and one that had drifted.

- **CI is green again, and cheaper.** Every run on `main` since 1.0.27 had
  failed on one test, `EnumAppendTest`, on Linux and Windows alike, while
  passing on the maintainer's machine: javac 21 compiles a switch over an
  enum from the same compilation unit to a `lookupswitch` on `ordinal()`,
  javac 17, which CI builds with, emits the `$SwitchMap` table even then,
  and the test assumed the first. A CI that is always red costs its minutes
  and tells nobody anything; the test now grows whatever table the loaded
  classes hold, as the reload does, and expects the default on either shape.
  Two trims alongside: the build and the plugin package run in one Gradle
  invocation instead of paying configuration twice per job, and a change to
  prose alone (`*.md`, `docs/`, `branding/`) no longer runs the matrix,
  Windows included, to test code it did not touch.

- **The watcher keeps one record per class file instead of three maps of
  boxed numbers.** The content hash, the baseline modification time and the
  last-seen modification time of every watched class file were three
  `Map<Path, Long>` entries. Measured on 20,000 class files, the baseline
  walk retained 520 bytes per file; a SAP Commerce install has fifty
  thousand. One entry holding three primitive fields is the same knowledge
  at 408 bytes per file, the rest being the path itself. The member names
  and descriptors in the per-class record are interned as well, which took
  the record's share from 4,945 to about 4,400 bytes per transformed class
  on spring-context; the deflated bytecode cache, capped at 8MB, is the
  larger half of that and is unchanged.

- **A save's JVM redefinitions go in one call.** Each `redefineClasses`
  call is a safepoint and a deoptimisation. Measured on 30 small classes,
  30 calls took 247 to 284ms and one call with the same 30 definitions 15
  to 24ms, in a per-class reload that took 350 to 400ms all told: a save of
  many classes spent most of its time in the redefinitions, one at a time.
  Inside a batch the structural reloader now defers each class's
  redefinition and applies them all at the end in one call; the same 30
  reloads take 91ms, and the end-to-end batch of 30 class files went from
  268ms to 122ms. The call is all or nothing, so when the JVM refuses any
  one definition (a class carrying members added since startup is the
  usual one) every class goes back to its own call and its own outcome,
  which is exactly what it had before. Between a class's switch and the end
  of the batch it already serves its new bodies through the companion; what
  waits is the constructors and the renamed copies, for the length of the
  batch.

- **The IDE tells the agent when a build has finished, and the agent
  looks.** The first change to a file in a session waits for the JDK's file
  watcher to notice it, and on macOS, where the JDK has no native watcher,
  that is a poll on a two-second cycle. The plugin already hears every build
  finish; it now sends `SCAN` over the status socket, and the watcher stats
  its directories itself and enqueues what changed as due, since a finished
  build has nothing left to debounce. Measured on macOS, from the class file
  being written to the agent's "Class file changed" line, fresh classes each
  time:

  | | round 1 | round 2 | round 3 |
  |---|---|---|---|
  | left to the JDK's poll (plus the 200ms debounce) | 2,123ms | 1,783ms | 1,781ms |
  | scan on build finished | 114ms | 106ms | 125ms |

  `SCAN` reads nothing a client names and loads nothing; it moves a look the
  watcher was going to take to now. Where the JDK watches natively the event
  has usually arrived already and the scan is a harmless check. The
  watcher's idle poll of its own queue is 200ms instead of a second, so the
  request is picked up promptly; idle, that poll touches no file.

- **Within one save, a class is reloaded after the classes it calls.** A
  reload is atomic for a class and not for a save; between the first class
  of a save and the last the application runs a mixture, and the mixture
  that fails is a caller reloaded before its callee, whose new body reaches
  for a shape the callee does not have yet. The other way round never
  fails: a reloaded callee keeps every method its old callers use. So the
  files of a save are ordered callees first, from the references in their
  constant pools, with a cycle broken at the class the most of its members
  call. What is left is the window in which old callers reach new callees,
  which is what every reload already is.

- **A save's files are dispatched once the save has settled, not one by
  one.** The debounce was judged per file, so two class files written 30ms
  apart by one javac run came due in different passes of the watcher and
  reached the reload thread as two saves, with the caller in one and the
  callee it was compiled against in the other. The wait is now measured
  from the newest pending file: the first waits for the burst to settle,
  a single save waits exactly what it did, and a build that writes for
  longer than a second still gets its files in batches of what is due.

- **The staged agent jar is compared with the bundled one by content.** A
  SAP Commerce server loads the agent from a copy staged under the user's
  home directory, and the plugin decided whether that copy was current by
  its length and modification time. A copy of the right length whose bytes
  were wrong, cut short by a full disk and then touched, or damaged on disk,
  counted as current, and every start of the server pointed at it failed
  with "Error opening zip file or JAR manifest missing" while the IDE said
  nothing. The copy is now current only when its SHA-256 matches the
  bundled jar's; an older build and a damaged file are one case, and both
  are staged again. The test that mirrored the old decision privately now
  calls the production comparison.

- **A reload whose bookkeeping fails after the switch is reported as what
  it is.** A structural reload switches the class's call sites to the new
  bodies and then does its bookkeeping: registering added fields, showing
  added members to reflection, hiding removed ones, initialising added
  statics. A step in that sequence that threw fell through to the catch at
  the end, which reported the reload as failed, of a class already running
  the new code, and skipped every step after the one that failed. Each step
  is now on its own: one that fails is named, with its cause and with what
  will be missing until the next reload of the class, and the rest still
  run. The record of the class keeps describing what the JVM holds, as
  before; that is what the next save is diffed against.

- **A request that arrives while a controller is re-scanned waits for the
  mapping instead of missing it.** Reloading a controller took its mappings
  out of Spring's registry and scanned them back in, and a request between
  the two found no handler for a path that had one a millisecond earlier:
  a 404 for having saved a file. Driven at eight threads against a real
  `RequestMappingHandlerMapping` across 200 re-scans, 34,096 of 38,965
  lookups missed. The registry serialises its writes with a read-write lock
  and takes the read side for every lookup, so the re-scan now holds that
  lock across the whole swap: the same run misses nothing, and a request
  waits the few milliseconds the re-scan takes. The lock is reached through
  the same two private fields in Spring 5.3 and 6.x; where it cannot be, the
  swap runs as before.

- **A reload that does not come back is reported, and so is its return.**
  Reloads run one after another on a single thread, on purpose, so one that
  hangs holds every save made after it, and a queue is silent: the developer
  sees what they see when the watcher has died, which is that saving does
  nothing. After 30 seconds the reload is named, with how long it has run and
  where the reload thread is, once; when it does finish, that is said too,
  and `HEALTH` names it while it is still running. Nothing is interrupted: a
  reload halfway through a framework refresh is not something to abandon
  from outside.

- **The agent's own start-up failing no longer stops the application.**
  Whatever escapes `premain` ends the JVM before the application's main has
  run, and the start-up caught `Exception`, so an `Error` there, a class
  missing from the jar or a static initialiser that threw, was the
  application not starting. It is caught now, the failure is said with its
  cause, and the application starts without hot reload.

- **The SAP Commerce code generator's five-minute limit is a limit.** The
  `ant build` it runs had its output read to the end before the wait with
  the timeout began, so an ant that hung with its output open held the
  reload thread for good. The output is pumped on its own thread now and the
  wait is what bounds the call; on timeout the process is killed and its
  last lines are kept for the report.

### Security

- **The bootstrap jar is extracted into an owner-only directory with a random
  name.** The bootstrap class loader reads that jar lazily for as long as the
  JVM runs, so whoever can write it can put code on the bootstrap class path.
  It was written to `$TMPDIR/reclazz-bootstrap-<pid>.jar` with
  REPLACE_EXISTING: on a shared temp directory another local user could
  pre-create the path (which stopped the agent starting, the temp directory
  being sticky) or, where it is not sticky, replace the file afterwards. A
  directory from `createTempDirectory` is `rwx------` and its name is random,
  and the jar inside it is written into the `rw-------` file `createTempFile`
  made rather than copied over it, which would have re-created it under the
  umask. A test occupies the old path and checks extraction neither touches
  nor needs it.

- **A status-socket line that never ends now ends the connection.** The
  512-byte cap on a command was checked after `readLine` returned, and
  `readLine` returns when it sees a newline, so a local process could make
  the application's JVM hold whatever it sent until then. The reader now
  stops one byte past the cap and closes; a test sends a megabyte with no
  newline through a real socket and checks the server drops it and accepts
  the next client.

- `SECURITY.md` now says what the agent writes to disk and what the status
  socket can and cannot be made to do, and lists 1.1.x as the supported line.

### Changed

- **Class files that land together are reloaded as one batch.** An IDE build
  or a save-all writes every changed class at once. Each arrived on the
  reload thread as its own task, and each bean's refresh cascaded to its
  dependents and re-pointed its holders on its own: a walk over every
  singleton in every context, per class. The autoCompile path already
  bracketed its classes with one deferred sweep; the class-file path, which
  is the one an IDE build takes, now does the same. The watcher hands over
  everything that became due in one poll pass as one list, so the first
  class of a save can no longer be under way before the second is queued.
  Each class is still reloaded and reported as before; a single save is
  handed straight through with no bracket and no waiting.

  Measured on the agent's own window, from noticing the first class file to
  the application serving every new version, on a plain Spring context:

  | context | saved | sweeps before | sweeps after | before | after |
  |---|---|---|---|---|---|
  | 2,000 beans | 30 classes | 21 to 22 | 0 to 1 | 384 to 386ms | 296 to 300ms |
  | 10,000 beans | 60 classes | 51 to 53 | 1 | 1,237 to 1,284ms | 1,021 to 1,125ms |

  The sweep is what grows with the context, so the saving is the product of
  classes saved and singletons held; the rest of the window is the per-class
  redefinition and bean refresh, which are unchanged. So are the two seconds
  before that window on macOS, which are javac and the JDK's polling file
  watcher.

- **The agent's every-class scan reads the constant pool, not the code.** The
  reflection intercept has to look at every class the JVM loads, because any
  of them might call `getDeclaredMethods` on a class Reclazz later adds a
  member to. It used to find out by walking every instruction of every
  method; now it walks the constant pool, where an `invokevirtual` on
  `java/lang/Class` has to leave a `Methodref` behind. Measured over a
  17,700-class corpus of Spring, Spring Boot, Hibernate, Jackson and Tomcat:

  | | before | after |
  |---|---|---|
  | cold (first pass, as at startup) | 518ms | 138ms |
  | warm | 184 to 231ms | 43 to 60ms |
  | classes rewritten | 170 | 170 |

  The same 170 classes are rewritten either way; a test walks two real jars
  both ways and requires the answers to agree class for class. A SAP Commerce
  server loads several times that many classes, so this is the difference
  between the agent costing a second or two of every start and costing a
  fraction of one.

- **The serialVersionUID decision reads a watched class once instead of three
  times.** Whether to write the UID was three questions asked of the same
  bytes, each parsing the class again. One parse answers all three; on the
  685 non-interface classes of spring-context the step went from 11ms to 6ms
  of a transform that took 80ms.

- Two opt-in throughput measurements now live beside the tests, skipped
  unless a jar or a corpus is named on the command line, so the numbers above
  can be re-taken on the next change rather than remembered.

## [1.1.1] - 2026-09-07

### Changed

- **One of the two deprecated platform APIs is gone.** The Marketplace verifies
  each release against eight IDE builds; all eight passed 1.1.0, and the newest,
  IntelliJ IDEA 2026.1, reported two deprecated API usages where the others
  reported one. `ReadAction.compute(ThrowableComputable)` is the one only 2026.1
  sees, and `runReadAction` is the same thing without the deprecation, present
  as far back as 2023.3.

  `FileSaverDescriptor`'s vararg constructor is the other and it stays. Its
  replacement was added in 2025.2 and does not exist at 2023.3, the oldest build
  this plugin claims, so calling it would turn a warning into a
  `NoSuchMethodError` there. Dropping the extension argument was tried and
  changes nothing: at 2023.3 the vararg constructor is the only one, and that is
  what the call compiles to.

- **The release workflow publishes a usable checksum.** The `.sha256` beside the
  agent jar carried the hash of the right file under the path the CI runner
  built it at, so `shasum -c` looked for `/tmp/...` on the reader's machine and
  reported a file it could not read rather than checking theirs. The 1.1.0 asset
  has been replaced with a correct one, same hash.

- The local plugin verifier now records what it cannot see: it resolves 2025.2
  at the newest, so a deprecation that only the 2026.1 platform reports is one
  this gate could not have caught.

## [1.1.0] - 2026-09-06

### Fixed

- **A `super` call into a parent that does not declare the method threw
  `NoSuchMethodError`.** Reported from an SAP Commerce project as an ImpEx
  import aborting on `GeneratedBadge.__reclazz$v0$createItem$...`. A super call
  cannot be left alone in an instrumented class, since the parent's method is a
  trampoline and calling it dispatches back into the override forever, so it is
  rewritten to the parent's renamed body. javac writes the direct superclass as
  the owner and lets the JVM resolve upwards, so that owner is frequently not
  the class that has the method: `GeneratedBadge` inherits `createItem` from the
  platform's own `Item`. Instrumenting it would not have helped, because a class
  gets renamed copies only of the methods it declares. The chain is walked now,
  by reading class files through the defining loader rather than loading them,
  and the rewrite goes to the class that declares the method. Every hybris item
  class has this shape, so on SAP Commerce this affected item creation
  generally.

- **A structural reload removed mutual exclusion from `synchronized` methods.**
  The other half of the same problem, and the one that was reported rather than
  repaired at the time. A reload copies the body into the companion, which holds
  every body as a static method, where the flag would take the companion class's
  monitor rather than the object's. The body is wrapped now in the monitor the
  original took, the receiver for an instance method and the declaring class for
  a static one, released on every way out including the exceptional one.
  Measured with two threads through a method that holds for 300ms, before and
  after a structural reload: 618ms then 305ms before this, 609ms then 615ms
  after it.

- **Attaching the agent removed mutual exclusion from `synchronized` methods.**
  The flag was moved to the trampoline on the reading that every call goes
  through it, which is exactly what the call-site rewriting stops being true.
  Measured with no reload at all, two concurrent calls to a synchronized method:
  6.3 seconds without the agent, 3.3 with it. Both copies carry the flag now,
  which is safe because a monitor is reentrant.

- **Attaching the agent changed a class's `serialVersionUID`.** The injected
  members change the number the JVM computes for a class that does not declare
  one, so anything serialized before the agent could not be read after, and a
  cluster node running with it could not exchange objects with one running
  without. The original number is computed from the pre-transform bytes and
  written into the class.

- **A reload-added field broke serialization and was shared with clones.** The
  array those fields live in was an ordinary field, so default serialization
  walked into it and threw `NotSerializableException` naming a class the
  developer never put there; it is transient now. `Object.clone` copied its
  reference, so a clone and its original shared one store and a write through
  either was a write to both; writes copy instead.

- **A clean build ended the watch for the rest of the session.** On Linux the
  watch is registered against the inode, so deleting the output tree
  invalidates it permanently; the directory was dropped and never looked at
  again, and when it was the only watched tree the watcher stopped outright.
  Directories are remembered and picked up again the moment they exist, with
  what the build wrote treated as changed. A directory gone for over thirty
  seconds is reported, since that is no longer a build.

- **The stack frame naming your own method had no line number.** The moved body
  kept the line table, the dispatch that carries the readable name was given
  none, so the frame an IDE offers to jump from read `Unknown Source`.

- **`@EventListener` was registered a second time on every reload**, so a
  reloaded listener fired twice, then three times.

- **A changed `@RequestParam` default did not apply**, because Spring resolves a
  parameter's name and default once and keys the cache by something a fresh
  `MethodParameter` equals.

- **A datasource URL change was reported as applied while the pool kept the old
  one.** The properties objects really were rebound and the pool really did keep
  the old URL; the only line printed was the one that reads as success. The pool
  is asked what it is using, and only a real disagreement is reported, which
  keeps the tuning knobs that *are* applied quiet.

- **`./gradlew clean build` produced only a jar that cannot work.** It left
  `agent-<version>-thin.jar`, which carried an agent manifest without the shaded
  bytecode library, so attaching it printed the Reclazz banner and then killed
  the JVM in native code. The ordinary build produces the real agent jar now,
  and the thin one no longer claims to be one.

- **A run configuration started without the agent said nothing about it.** If
  the agent jar was not where the plugin was installed, the injector returned
  quietly: the application ran, the tool window waited for a connection that
  was never coming, and nothing hot-reloaded, with no line anywhere saying why.
  It is reported once per project now, with the run configuration named, what
  it means, how to put the jar back, and where in `idea.log` the path it looked
  at is written.

- **A refused structural change said the JVM could not redefine classes.** On
  the fallback path, the one every unwatched class reloads through, a stock JDK
  refuses an added method with `UnsupportedOperationException: class
  redefinition failed: attempted to add a method`. That message was replaced
  with "Class redefinition not supported by this JVM", which is wrong about the
  JVM and throws away the sentence that says which change to undo. The clause
  below it, which reads the message to decide whether the refusal was
  structural, could never run for the commonest refusal there is. The JVM's own
  words are reported now, and the classifier is a named function with its own
  test.

- **One framework reloader failing stopped the nine after it.** Every reloaded
  Spring bean goes through ten steps: evict the caches, drop the cached answer
  to what an annotation says, re-register the scheduled methods, the event
  listeners, the AOP proxies, the async methods, the repositories, the security
  configuration. They ran as a bare sequence. Each of them asks a class the
  agent did not compile against what it has, in an application whose Spring
  version the agent has never seen, so a missing optional module answers with a
  `NoClassDefFoundError`, and an Error is not an Exception: it walked out past
  every remaining step and reached a catch that told the developer their class
  file could not be read. It could, and the class had reloaded. Each step runs
  on its own now, is named when it fails, and says so once rather than on every
  save. A new framework integration is a name and a lambda in that list.

- **The status socket's encoding was whatever the two machines happened to
  agree on.** It carries the agent's own words to the IDE, and both ends built
  their streams with no charset, which means the default one, in two different
  JVMs. The IDE's is UTF-8; the application's belongs to whoever wrote its start
  script, and SAP Commerce installations do set `-Dfile.encoding=ISO-8859-1`.
  Reproduced: "Reloaded com.acme.Sipariş (Masaüstü)" left an ISO-8859-1 agent
  and reached a UTF-8 reader as "Sipari?" and "Masa�st�". Nothing
  failed; the developer read nonsense in their tool window, on their machine and
  not on anybody else's. Both ends name UTF-8 now, and a test runs one of them
  in a child JVM whose default is not UTF-8, because that is the only place the
  question can be answered.

- **A source file that was not UTF-8 was read as no source file at all.**
  `Files.readString` is UTF-8 whatever the machine, which is right, and is not a
  safe assumption about a file Reclazz did not write. A Java source saved as
  ISO-8859-9, ordinary in a Turkish repository, threw `MalformedInputException:
  Input length = 1`. Two scans read sources and only look for ASCII in them, so
  they fall back to a byte-per-character decoding: the package-declaration
  parse, and the scan for files that inlined a changed constant, which had been
  answering "no mention" for every file it could not decode and leaving them out
  of the warning that exists to name them. ImpEx deliberately does not fall
  back, because its content is re-encoded and handed to the platform's import
  service and a wrong guess would put wrong characters in the database; it says
  the file is not UTF-8 and what to do instead.

- **A mistyped agent argument was not ignored, it corrupted the one before
  it.** The argument string is split on a comma only when a name the agent
  knows follows it, deliberately, so that a value may contain a comma of its
  own. The consequence nobody would guess is that an unknown key never becomes
  an argument at all: it joins the value of the argument before it.
  `hybrisHome=/srv/hybris,debouceMs=200` parses as one setting whose hybrisHome
  is `/srv/hybris,debouceMs=200`, a path that does not exist, and what the
  developer is then told is about their platform rather than about their typo.
  In front of `portFile` it means the agent writes its port where nothing reads
  it and the IDE never connects. The parse is unchanged, because splitting on
  every comma would take the commas out of values that are allowed them and
  refusing to start over a stale config line is a worse trade than a warning.
  Unrecognised names are now listed at startup, with what happened to them and
  what this version does accept.

- **The plugin threw away the version the agent told it.** The socket has
  carried a protocol version since the beginning and it has always been 1,
  because the protocol has not changed; the plugin logged it to `idea.log` and
  went on. What differs in practice is the release: the plugin updates with the
  IDE, while the jar a server attaches is the one its start script names, so
  the ordinary state after an upgrade is a new plugin talking to last month's
  agent with the fixes in the release notes absent from what is running. The
  agent sends its release now, in a field older plugins ignore, and a mismatch
  is said once in the tool window along with the fact that it is the server
  restarting, not the plugin updating, that changes it.

- **The file watcher could die and take the session with it, silently.** Its
  loop is handed to an executor with `submit`, which captures anything thrown
  into a `Future`, and nobody holds these futures. A runtime exception anywhere
  in it ended the thread, went into an object discarded on the next line, and
  left a session where saving a file does nothing at all, for as long as the
  server stays up. The IDE went on showing a connected agent, because the
  heartbeat runs on a different thread and it was fine. The two clean exits had
  the same shape: an `IOException` was reported as "FileWatcher error", which
  reads as one error among many rather than as the end of reloading, and a loop
  that ended while it was still meant to be running said nothing at all. Work
  that should run for the life of a session is wrapped now, catches `Throwable`
  because an Error is what such a task dies of, and says what it costs rather
  than where it happened: nothing will reload until the application is
  restarted. It reaches the restart ledger too, so the answer to "do I still
  need to restart?" includes the largest possible reason. It does not restart
  anything: whatever killed a watcher will kill its replacement, and a loop that
  respawns forever is worse than a sentence.

- **The heartbeat stopped for good the first time it threw, and the status
  server could stop accepting while its port stayed open.** `scheduleAtFixedRate`
  cancels every future execution the first time its task throws, and says
  nothing; the IDE then stops hearing from an agent that is perfectly well,
  decides it has gone, and drops a connection it did not need to drop. The
  accept loop was worse: it catches the socket exceptions inside its own loop,
  so it survived those, and anything else ended the thread while the
  `ServerSocket` stayed bound. The port file went on pointing at a port that was
  open and that nobody was accepting on, so the IDE's reconnect found something
  to connect to, forever, and never got in. A failed beat now costs one beat, a
  failed connection costs one connection, and a loop that ends while it was
  meant to be running says so.

- **The files Reclazz writes into a SAP Commerce installation were replaced in
  two steps.** `Files.writeString` truncates the target and then writes into it,
  so between those two things the file on disk is empty, and if the IDE is
  killed or the disk is full it stays that way. These are not Reclazz's files:
  they are `95-local.properties` and the generated wrapper configs, and a
  truncated `wrapper.conf` is a server that will not start. The backup does not
  answer it, because it is taken once, the first time Reclazz touches a file it
  did not create, and every later write goes at a live file carrying weeks of
  the user's own edits. Measured with a concurrent reader over the same shape:
  the old write was caught mid-flight by 96 of 353 reads. The content goes to a
  temporary file beside the target and is moved onto it now, so a reader sees
  either the old file or the new one.

  The agent's port file had the same shape and a sharper edge: the IDE polls it
  with no lock between the two processes, and "586" is a perfectly parseable
  port number that nothing is listening on.

- **A failed ImpEx import printed the rows that failed.** The platform's
  `getUnresolvedLines()` hands back its own rows, and printing them printed the
  data: an ImpEx that loads customers carries names, e-mail addresses and postal
  addresses, and that line put them in the server console, over the status
  socket, into the IDE tool window, and from there into any log a developer
  exports and attaches to a ticket. Nobody chose that, and under the GDPR and
  the KVKK it is processing that nothing declares and nothing minimises. The
  count of refused lines is what tells a developer their import failed; the
  detail is in HAC, where the platform already decides who may look at it.

- **A translation saved outside a Spring message source reached nobody.**
  `ResourceBundle.getBundle` memoises per classloader, base name and locale and
  never looks at the file again, so every framework cache above it can be
  emptied and the next lookup is still answered from that one, with the text as
  it was when the application first asked. Reclazz was clearing it, but only as
  the last step of refreshing a Spring `MessageSource`, which means it happened
  when there was such a bean to find. Bean Validation's `ValidationMessages`,
  SAP Commerce's own bundles, and any code that calls `getBundle` itself all sit
  under that cache and none of them is a Spring bean. It is cleared on every
  localization change now, for each classloader a bundle could have been loaded
  through.

- **`ValidationMessages.properties` was treated as configuration.** Bean
  Validation fixes that name, and an application that rewords a constraint puts
  it exactly there, so the mistake cost something in both directions at once:
  the new wording never reached the validator, and the keys, which are things
  like `jakarta.validation.constraints.NotBlank.message`, were pushed into the
  running property system as though somebody had set them there. A save that
  silently keeps serving the old sentence is the worst shape a translation bug
  has, because the old sentence is real text in a real language and nothing
  looks broken.

### Security

- **Application code could ask the agent for a watched class's own
  `MethodHandles.lookup()`.** That value carries private access to the class,
  and on a classpath application `privateLookupIn` turns one into private access
  to everything else on the classpath. The holder sits on the bootstrap
  classloader, so anything able to call a static method could ask: an expression
  language evaluating a submitted string, a deserialization gadget. None of
  those can write a class file into a watched directory, which is the boundary
  the README draws. The engine now names the classes allowed to ask, by
  identity, before the application starts.

### Removed

- **A second reload engine that nothing called.** `ClassReloader.reloadBatch`,
  eighty-five lines, redefined a whole map of classes in one call. Two tests
  asserted the order of the comparisons inside it, describing it as the path
  startup catch-up takes, and it is not: nothing in the agent, the plugin or the
  integration suite ever called it. Dead code is one thing; dead code with
  guards over it is worse, because it reads as maintained, and the last round's
  reasoning about what a large build does to a running server started from the
  fact that a method called `reloadBatch` existed. Gone, with the assertions
  that were about it, leaving the ones about the path that runs.

- **Eighteen other methods with no caller**, from a controller-advice
  delegation and a bytecode verifier that nothing verified with, down to
  getters for a hybris config directory and an agent's own instrumentation.
  About 200 lines.

- Two that look exactly the same to any tool and are load-bearing now say so:
  every bootstrap method in `ReclazzBootstrap`, and `LambdaFactory.altMetafactory`,
  are named in bytecode this agent generates rather than called from Java.
  Removing one produces a class that verifies, links, and throws on first use.

- **One way to reach into a class the agent did not compile against.** "Find
  the method or field this framework declares somewhere up the hierarchy and
  open it" was written six times under five names, across the Spring, hybris and
  reload packages, and the copies had drifted. Four let anything other than a
  missing member escape, so a JVM that would not open a field turned "this
  version does not have it" into a failed reload; one turned the same thing into
  a null. One did not walk at all: it used `getMethod`, so it saw public methods
  inherited from interfaces that the walking copies missed and missed the
  private ones they found, and twelve call sites were relying on that difference
  without it being written down anywhere. The shared one is a superset of all
  six, and its policy is stated once. The reads that look for a field by shape,
  refuse when two match, or treat a null value as an error keep their own code:
  those are different questions wearing similar clothes.

### Added

- **The agent jar is downloadable.** Somebody using Reclazz without IntelliJ,
  on Eclipse or a plain `-javaagent` line or in a pipeline, had no download at
  all: the README told them to clone the repository and run Gradle, which is a
  strange thing to ask of a person deciding whether to try a tool. Every release
  carries `reclazz-agent-<version>.jar` and a `.sha256` beside it.

- **Pushing the tag creates the GitHub release.** It was a manual step, written
  down twice with the story of why it matters attached, and forgotten anyway for
  1.0.24, 1.0.25 and 1.0.26, so the repository's newest release read 1.0.23
  while people were installing 1.0.26. The tag does it now: it checks that the
  tag and `gradle.properties` agree, takes the notes from that version's section
  of the changelog and stops if there is no such section, and attaches the agent
  jar. Signing stays on the maintainer's machine, where the key is, so the
  signed plugin zip is still uploaded by hand, but to a release that already
  exists rather than one that has to be remembered.

- **A guard that nothing leaves your machine.** The welcome dialog says "no
  telemetry, no analytics, no outbound", which is true because nobody has
  written any, and is the kind of thing that stops being true in one commit: a
  crash reporter, a version check, an update ping. A test reads the built
  classes and fails on a call that dials out, as calls rather than as types, so
  the status server can go on handling the loopback connections it accepts while
  nothing gains the ability to open one. For a developer whose employer has to
  answer for what leaves the building, "we read the source once" is not an
  answer.

- **The session report says what watching costs.** On a platform where the JDK
  has no native file watching, which is macOS, it walks every registered
  directory and stats every file about twice a second whether or not anybody is
  editing, and the cost is linear in the files rather than the directories.
  Measured against a real SAP Commerce extension tree, 953 directories holding
  18,680 files: 9% of one core, steady across four consecutive thirty-second
  windows, with nothing being edited. Roughly 1% of a core per two thousand
  watched files, all day, and until now it was invisible. The report carries the
  file count and the figure, and points at the two settings that shorten the
  walk.

- **A third question the agent can be asked: how is this going.** The other two
  are about a particular thing, why that class did not reload and what a restart
  would still change, and neither answers the plainest one. A developer whose
  saves feel slow had no number of their own, only the one in this README,
  measured on somebody else's machine; a developer who thought nothing was
  reloading could not tell a watcher that never saw their directory from reloads
  landing on code they were not exercising. `HEALTH` on the socket, and
  Tools > How Is Reclazz Doing? in the IDE: how long the agent has been up and
  which release it is, what it has reloaded split into structural and method
  bodies, what failed, what a save costs at the median, the 95th and the worst,
  how many directories are watched and how many could not be, when anything last
  changed, and how much is waiting on a restart. Counted as it happens, so
  asking costs nothing, and the timings are a bounded ring rather than a leak in
  somebody else's process.

  What it says about itself matters as much: a session that has reloaded nothing
  says so rather than reporting a median of zero, and the latency line names how
  many reloads it speaks for, because most of them on SAP Commerce go through
  the batch path, which times the batch and not the classes in it. Measured on
  the live server: 353 of 379.

### Changed

- **The agent jar carried no licence and no notice.** It redistributes a
  hundred and fifty relocated ASM classes and ASM's BSD terms ask for its
  copyright notice to travel with them; the build put the licence files in the
  plugin zip and not in the jar, under a comment saying the licence terms travel
  with the thing they license. The README tells people to build that jar and
  attach it, and plenty of them never see the zip. It carries `LICENSE`,
  `NOTICE` and `THIRD-PARTY.md` under `META-INF` now.

- **The NOTICE claimed a library that stopped shipping and the inventory named
  the wrong version.** It said the agent shades Byte Buddy, which it has not
  since this release, and `THIRD-PARTY.md` named ASM 9.8 against a build that
  resolves 9.10.1. A compliance review reads those two files and little else. A
  test now checks both directions against the built jar: nothing shaded goes
  unnamed, and nothing named is absent.

- **The README described the JDK's polling as a two-second cycle.** Measured on
  SapMachine 21: it notices a change about half a second later, and the same
  half second whether one directory is registered or nine hundred, so the tree
  costs CPU rather than latency. The end-to-end numbers beside it were measured
  and stand; the mechanism sentence did not.

- **Save to live is about four times faster on macOS**, 2447ms to 612ms
  measured end to end at the default settings. The JDK has no native file
  watching there: it walks its registered directories and stats every file, and
  notices a change about half a second later. The files you are actually
  editing are checked directly on a short cycle, a handful of stat calls rather than a walk of the
  tree; the first change to any file still waits for the JDK, and where the JDK
  watches natively none of this is used.

- **Class files up to Java 27 are read** (ASM 9.10.1, up from 9.8 and Java 25).
  Where the compiler is still newer than the library, that is said once, in
  Java releases rather than header numbers, with both ways out.

- **Coverage is measured.** `:agent:check` now runs JaCoCo with a floor under
  it, at 52% of instructions and 41% of branches against the 55% and 43% the
  suite reaches, so ordinary refactoring has room and a change that quietly
  stops running a few hundred instructions cannot pass as green. Reading it
  found `ClassReloader`, 715 instructions and no test at all, which is the
  engine every unwatched class reloads through; writing those tests found the
  message defect above. The figure counts only what runs in the test process,
  and fourteen of these tests launch a child JVM with the real agent, so a
  class exercised only there reads as nought.

- **The names Reclazz writes into your classes have one owner.** A method
  whose body moves out is renamed to `__reclazz$v0$<name>$<descHash>`, and a
  call site finds its implementation by `<name>:<descHash>`. The transformer
  writes those names and the bootstrap classes read them back at dispatch time,
  from a different classloader, with nothing checking that the two agree; they
  were spelled out by hand in five places for the renamed method and six for
  the site key, with the prefix a string literal in nineteen files. They come
  from `InjectedNames` now, and a test fails on a twentieth. The prefix is what
  keeps an injected member out of every framework that walks declared members,
  which is not a style question: a member without it once fed
  `MethodHandles$Lookup` to JAXB and turned every OCC response into an empty
  400.

- **Counts read as English.** The status bar said "Reclazz: 1 reloads" after
  the first reload of a session, and the tool window said
  `Structural reload: app.Greeter (v1, +1 method(s))` about the same event in
  the same second. Thirty-eight messages across the agent hedged a plural with
  a parenthesis; they name the thing now, and the count picks the word. A
  guard on each side, over the agent's sources and over the plugin's compiled
  output, fails on a new one.

- **One reload prints one line.** The shape of a structural change and the time
  it took were reported separately, so a save produced two consecutive lines
  opening with the same four words, one with `(v1, +1 method)` and one with
  `(29ms)`. They arrive together. A batch reload, which is timed as a whole and
  passes -1 for the individual class, no longer prints `(-1ms)`.

- **The verbose framework-cache line is printed only when something was
  flushed.** It reported "0 Jackson mapper(s), 0 constraint cache(s)" on every
  save of a class no framework had ever cached.

- **Long messages are laid out for a terminal**, broken on words and indented
  under the first line, with `wrapOutput=always|never|auto` for output that is
  not a terminal but is being read by someone anyway.

### Added

- **A method you add that a framework was going to find is named.** Added
  methods live in the companion, which call sites reach and reflection does not,
  so an added `@Bean` is not a bean, an added `@Scheduled` never runs and an
  added getter is not serialized. A new `@RequestMapping` is the exception and
  really does answer. Rather than the reload looking like it worked, Reclazz
  says which method and what will not happen.

- **An added field with an initialiser names the field.** A field's initialiser
  is constructor code, so objects that already exist read null, and for a Spring
  singleton every object is one that already exists. The line was an INFO that
  named nothing; it is a warning that names the fields, and only for the case
  that is surprising.

- **Failures are named by type.** `getMessage()` is null for a plain
  `IllegalStateException`, null for a reflective call that threw with the real
  cause inside it, and the path with no reason for the file exceptions, which is
  where `FileWatcher error: null` came from.

- **Everything that says a restart is needed reaches the restart ledger**, so
  "do I still need to restart?" stops answering as though it were complete.

- **A warning before metaspace runs out.** Redefining a class costs metaspace
  the JVM never returns: measured at 10.6 KB per redefinition with no agent
  involved at all, against Reclazz's 8.5 KB per reload, whose companion classes
  are collected one for one. Where metaspace is capped, and on SAP Commerce it
  is, the pool is checked after each reload and reported once at 85% and once at
  95%.

## [1.0.29] - 2026-09-01

### Fixed

- A member removed and then restored stayed hidden from reflection, so an
  endpoint a save had just brought back answered 404. Shipped in 1.0.28 and
  found by the integration suite on the run after it: the undo was gated on the
  diff calling the member added, and 1.0.28's own fix, which correctly keeps a
  removed method in the record because the JVM will not let it leave the loaded
  class, made it not added. The question is what the source declares now, which
  is the honest one anyway. If you are on 1.0.28 and have seen a restored
  endpoint 404, this is why.

- A removed member was hidden from `getDeclaredMethods()` and still answered
  `getDeclaredMethod(name)`. The array accessors have hidden removed members
  since the feature existed; the by-name ones only ever checked for Reclazz's
  own injected members. Asking by name is not unusual: it is what a bean
  property lookup does, what Jackson does resolving an accessor, and what
  Spring's `findMethod` does. Half a member being gone is worse than either
  whole answer, because which half a framework meets decides whether the removal
  took and nothing says which one it used.

- The interface message no longer sends anyone to a different JVM for a change
  that JVM also refuses. DCEVM documents its one unsupported operation as the
  hierarchy change and counts removing an interface as exactly that, alongside
  changing the superclass, so only an added interface names the flag now. On a
  SAP Commerce server that advice was expensive as well as wrong: taking it
  meant running the platform on a runtime SAP does not support.

### Added

Seven things a framework had cached and nobody was telling it about. Each was
measured on a live Spring Boot 3.3.4 server before it was written and again
after.

- **`@Autowired` added to a field that was already there now injects.** Spring
  resolves a bean's injection points once and keeps them, so the class reloaded,
  the annotation was on it, the bean was destroyed and re-created, and the field
  was still null, with nothing saying why. `@Resource`, `@PostConstruct` and
  `@PreDestroy` come with it, and a `@Autowired` moved onto a constructor too.
  Four caches over two post-processors, and they are not on the same class:
  `@PostConstruct` lives on a superclass of the one that caches `@Resource`, so
  stopping at the declaring class finds one and misses the other.

- **A constraint added to a field is enforced.** Bean Validation resolves a
  class's constraints once, so adding `@NotBlank` left the request that should
  now be rejected being accepted: measured, `POST` with an empty value answered
  200 before and 400 after, and 200 again when the constraint is taken back off.

- **`@ExceptionHandler`, `@InitBinder` and `@ModelAttribute` added to an
  existing method take effect.** Three caches on two beans, and three separate
  traps. The advice maps are built once and never lazily, so emptying one
  without Spring's own initialiser would leave the application with no advice at
  all, which is worse than the stale handler; nothing is touched unless that
  initialiser is found first. The exception resolver is not a bean, because Boot
  builds it inside a composite. And the handler adapter's initialiser prepends
  to the body-advice list rather than replacing it, so calling it twice would
  run a `ResponseBodyAdvice` twice for every response; the list is put back
  exactly as it was.

- **An edited pointcut is parsed again.** Only the "was this bean advised"
  record was being cleared, not the parsed advisors, so editing an `@Aspect`
  expression did nothing at all, restart aside. Both are cleared now, and the
  half a restart is still needed for is said out loud rather than left to be
  discovered: a bean already proxied keeps the advice it was built with until it
  is itself reloaded.

- **Jackson stops serialising the old shape.** The mapper caches a class's
  serializer, so a property renamed with `@JsonProperty` and a removed getter
  both reached the JSON only after the caches were dropped. An added getter is a
  different thing and is not claimed here: it lives in the companion and
  reflection cannot see it, which is the stock-JDK wall rather than a cache.

- **A `@ControllerAdvice` class is a Spring bean.** It is a `@Component` one
  level up, and only direct annotations were being read, so those classes were
  reaching none of the Spring reloaders at all.

- The integration suite's two required agent flags are written down.
  `autoCompile=true` and `autoImpex=true` are both needed, and without the first
  the very first scenario fails with a timeout that reads like a broken agent
  rather than a missing flag.

### Changed

- A constructor the JVM will not redefine is said out loud when it costs a
  value. Once a class carries members added since startup, `redefineClasses`
  refuses it, so a field added by a later save reads its default even on objects
  created after the reload. That went to a verbose-only line, and an hour was
  spent on a field reading 0 with nothing anywhere saying why.

## [1.0.28] - 2026-08-31

### Added

- Enum constant appends survive JDK 26. Writing a final field is what adding a
  constant needs, and the door it used, `sun.misc.Unsafe`, is being closed on a
  published schedule: an exception by default in JDK 26, removal after that.
  What that schedule closes is that one class. `jdk.internal.misc.Unsafe` is
  what the JDK uses for the same operations itself, is not deprecated, and is
  not governed by `--sun-misc-unsafe-memory-access`; it is only unexported, and
  an agent can open it, which this one already does for `jdk.internal.reflect`.
  So a refusal is now a fallback rather than an ending. Measured on JDK 21 from
  a class on the bootstrap class path, which is where these live: before the
  open, `InaccessibleObjectException`; after it, a `static final` field written,
  in the same test run where core reflection answers `IllegalAccessException`
  and a VarHandle answers `UnsupportedOperationException` for that same field.
  The order is deliberate: `sun.misc.Unsafe` is still tried first, and the
  second door opens only after the first has actually refused, so an
  application on a JDK that refuses nothing never has a JDK-internal package
  opened on its behalf. The flag is now a way to keep this quiet rather than
  the only way to keep it working, and the messages say so.

- Method security is re-read on reload. `@PreAuthorize` and friends are
  enforced by interceptors that resolve the annotation once and file the answer
  under the method and its class, neither of which redefinition changes, so an
  edited expression kept being enforced as it was written with nothing
  reporting it: a rule tightened at 11am was still the 9am rule at noon. That
  is the staleness `@Transactional` had, one framework over, and it gets the
  same answer. It runs for every reloaded class rather than only for security
  configurations, because the edit that needs it is an annotation on a service,
  which is not a security configuration class and reached nothing before.

  Two things a live Boot 3.3 / Security 6.3 server said that unit tests could
  not. Asking for the concrete interceptor type answers nothing: the bean
  registered as `preAuthorizeAuthorizationMethodInterceptor` is a
  `DeferringMethodInterceptor` holding a `SingletonSupplier` of the real one,
  so the first version of this found no beans and reported nothing, twice over
  correct and completely useless. `AuthorizationAdvisor` is the interface the
  wrapper does implement, and asking for it returns exactly the five
  method-security interceptors. And clearing turned out to be half the job:
  after the clear, the very next call filled the map back up with the OLD
  expression, because the re-resolution reads the annotation off the `Method`
  the AOP invocation carries, captured when the proxy was built and never
  re-parsed, while a freshly taken `Method` for the same method reads the new
  value. So the map is refilled from fresh `Method` objects, whose equal keys
  are what the stale lookup finds: the same move the `@Transactional` fix
  needed, for the same reason. `@Secured` and the JSR-250 annotations resolve
  without caching, so their answer is computed and stored under the framework's
  own `MethodClassKey`.

  Measured end to end against Boot 3.3 with the agent attached: with the
  decision already cached, `@PreAuthorize("hasRole('ADMIN')")` edited to
  `hasRole('USER')` turns a denied call into a served one on the next request,
  `@Secured("ROLE_ADMIN")` to `ROLE_USER` likewise, and tightening either back
  denies again. The walk reads and clears nothing outside
  `org.springframework.security`, which is a stronger bound than the field-name
  list it replaced, because it survives the next rename.

- A bean that takes a changed `@Value` through its constructor is rebuilt,
  measured on the same live server: a `demo.greeting` edited in a watched
  properties file changes what the endpoint answers, without a restart. A
  constructor parameter has no field to write into: by the time the bean
  exists, the value is already inside whatever the constructor did with it.
  That was reported as out of reach, next to a path that answers the identical
  shape for constructor-bound `@ConfigurationProperties` by rebuilding the
  bean. It is the same answer here, and the same care: the singleton is
  destroyed and re-created against an Environment that already holds the new
  value, and the stale-reference sweep re-points what held the old instance. A
  SpEL `@Value` is still left alone on purpose, because re-evaluating an
  arbitrary expression is running application code at a moment it did not
  choose. `@ConfigurationProperties` beans are skipped here, since rebuilding
  one would throw away the instance the rebind path just filled in.

- A removed method's existing callers keep the implementation they had, and
  the class stays redefinable afterwards. The second half of that sentence is
  the one the live suite added, after the first half broke two scenarios that
  had passed for a year. On the ordinary path the raw payload goes to
  `redefineClasses` and the registered transformer runs during the
  redefinition, re-recording the class's members FROM that payload, which
  carries the removed method because the JVM will not let it leave. A
  pre-transformed payload is passed through untouched, so that recording never
  happened and the class was left recorded without a member it still has.
  Restoring the method in a later save then read as ADDING one, and a class
  carrying an added member cannot be redefined at all: the constructor-body
  refresh stopped landing from that point on, and a field added afterwards read
  its default even on objects built after the reload. The schema the payload
  leaves behind is now recorded when the redefinition lands, which is what the
  transformer would have done, and the two scenarios pass again.

- A removed method's existing callers keep the implementation they had. The
  JVM will not let a method leave a loaded class, so the payload carries it
  either way and the only question is what is in it; it was a stub that threw,
  and whether a caller met that stub depended on history nobody can see. A call
  site an earlier reload had retargeted kept the last reloaded body, a refused
  redefinition kept everything, and a site that had never been reloaded threw
  `UnsupportedOperationException` on the application's own thread: measured on
  Spring Boot, a removed getter turning its JSON endpoint into an HTTP 500. One
  edit, three outcomes, and the worst of them breaks a live request for a change
  the developer made deliberately. The previous implementation is now spliced
  into the payload through the same machinery the superclass salvage uses, so
  all three paths end the same way, and it is the way the documentation already
  described: hidden from every scan immediately, still running for code that
  already holds it, settled at the next restart when the caller either compiles
  without the method or does not compile at all. Measured live: the endpoint
  that returned 500 now answers what it answered before the save.

- The sources that inlined a changed compile-time constant are found and
  named, and rebuilt where Reclazz is the compiler. javac copies a constant
  into every use site and leaves no symbolic reference, so the dependents are
  unreachable from the class that changed; the tool said exactly that and
  stopped, leaving the developer to work out which files it meant. The
  bytecode cannot answer that, but the project can: the dependents are the
  sources that name the constant, and the sources are on disk. They are now
  listed by name, and with `autoCompile` they go through the same queue and
  the same compile-and-swap a save goes through. Measured live on Boot 3.3:
  editing `MAX_RETRIES` from 3 to 7 rebuilt and hot-swapped both files that
  read it, and the endpoint answered 7 without a restart.

  The match is the constant's name as a word, which is loose on purpose: a
  file named without inlining anything recompiles to identical bytes and the
  watcher's content hash drops it, so a false positive costs one javac pass
  while a miss costs a wrong value in a running server. Found while measuring
  it, and fixed with it: the class this matters most on was the one that
  produced no warning at all. A holder whose only members are constants is
  never loaded, because every use of it was inlined, so the transformer never
  saw it and there was nothing cached to compare a save against. What each
  class file last declared is now remembered on the way past, so the first
  save of such a holder names the constants it declares and every save after
  that is an exact diff.

- A saved message bundle is re-read outside SAP Commerce. Spring caches a
  bundle after the first lookup, and the answer to a saved
  `messages.properties` was "may require a restart to take effect", a guess
  printed as a fact. `ReloadableResourceBundleMessageSource` ships the reset
  and now gets it, ancestors included, because a Boot application stacks more
  than one source and clearing the front one leaves what was resolved through
  it. `ResourceBundleMessageSource`, which is what Boot autoconfigures and
  therefore what most applications have, ships no reset at all: this was
  written expecting one and the live server answered that no such method
  exists anywhere up its hierarchy. It is reset by emptying its own caches and
  the JDK `ResourceBundle` cache underneath them, since the maps alone refill
  from the same bundle object. Measured on Boot 3.3: an edited bundle changes
  what the endpoint answers on the next request. The classifier learned
  Spring's default basename to go with it, and only that: a bundle can be
  called anything, and a configuration file misread as text would quietly stop
  being rebound, so the rule is narrow on purpose.

- Method-security metadata is refilled whether or not there was anything to
  clear. An empty cache is not a safe state: the first call after a reload
  resolves through the `Method` the AOP invocation carries, which is the stale
  one, so a cache nobody had filled yet filled itself with the old expression
  exactly like a cleared one did. Measured: with the guarded method never
  called before the edit, the very first call after it now gets the new rule.
  The warning that went with the old behaviour said the interceptors "held no
  cached answer to clear", which after this can only mean no cache was found
  at all, and it says that instead.

- A constructor the JVM will not redefine is said out loud when it costs a
  value. Once a class carries members added since startup, `redefineClasses`
  refuses it, so a field added by a later save reads its default even on
  objects created after the reload. That went to a verbose-only line, and the
  live suite is where the cost showed: an hour spent on a field reading 0 with
  nothing anywhere saying why. The case where the developer is about to see a
  wrong value now names the fields and the reason; the rest goes to the restart
  ledger, where it can be asked for instead of scrolled past.

### Changed

- The `WebSecurityConfigurerAdapter` message says what actually waits for a
  restart. An adapter builds its chains inside `WebSecurity` rather than as
  beans, so there is nothing to destroy and re-create, and taking that builder
  apart blind is not something to do to a live application's security rules
  with no version of the API left to verify against. So that stays a restart,
  deliberately. What was wrong was the scope: it claimed every security change
  needs one, while method security on that same generation is re-read like any
  other. The message now names the half that waits, the half that is already
  live, and the move to a `SecurityFilterChain` bean that makes both reloadable.

- Three messages that said something was impossible when it was not. The enum
  append notice claimed writing a final field "has no supported alternative"
  and that the flag "is what keeps this working on JDK 26", both now qualified
  by the fallback. The filter-chain rebuild's line about method security
  needing a restart is gone, because the refresh above runs before it. And
  `HierarchyRevert` read as though JetBrains Runtime refuses an interface
  change too: what was measured there is the superclass, and "attempted to
  change superclass or interfaces" is the JVM's one message for both halves,
  which is not the same as a measurement of the other one.

## [1.0.27] - 2026-08-21

### Added

- An edited `@Transactional` or `@Cacheable` annotation now takes effect on
  reload. Spring resolves a method's transaction attribute and cache operations
  once and files the answer under the method, which redefinition does not
  change, so a `readOnly` flipped to writable kept running read-only and a
  `@Cacheable` given a disabling condition kept caching, with nothing anywhere
  reporting it. After a reload the agent clears those metadata caches
  reflectively; measured live on Boot 3.3: the transaction definition the
  manager receives follows the annotation on the next call, and a
  `@Cacheable(condition = "false")` stops serving from the cache immediately.
  Found and fixed along the way: the cache source renamed its map in Spring
  Framework 6.1 (`attributeCache` to `operationCache`), and until that was
  handled the transaction half cleared while the cache half silently did not.
  SAP Commerce then measured two deeper layers the Boot proof never hit. The
  CGLIB proxy class captures its `Method` objects at startup, and a
  pre-change `Method` keeps its JDK-level annotation parse forever
  (`Executable`'s cache has no redefinition guard), so the sources are now
  refilled proactively with fresh post-redefinition `Method` objects, whose
  equal keys serve the stale lookups too. And Spring's static annotation
  scanner caches, keyed by an equals-equal `Method`, had to be reset BEFORE
  that refill, not after: measured in order on a live server, the refill
  parsed through the poisoned scanner, cached the stale answer, and the late
  reset changed nothing because nothing re-parses a cached operation. The
  integration scenario that held this red through three fixes is now green
  on the 23-scenario suite.

- A Spring Security configuration change is applied to the running filter
  chain. The `SecurityFilterChain` beans are rebuilt so the `@Bean` method
  re-runs with the reloaded code, `WebSecurityConfiguration` is rebuilt first
  because its builder throws `AlreadyBuiltException` on a second build, and the
  servlet layer's `DelegatingFilterProxy`, which caches the startup proxy in a
  field no bean reaches, has that cache cleared through Tomcat's internals so
  the next request resolves the rebuilt proxy. Measured live on Boot 3.3 with
  embedded Tomcat, both directions: a `permitAll` route answers 401 after the
  reload makes it `authenticated`, and 200 again after the reverse edit, other
  routes untouched. Where the pieces cannot be matched safely the old rules
  keep serving and the log says so; method security (`@PreAuthorize`) keeps its
  own metadata, is not rebuilt, and is named as needing a restart.

- A constructor-bound `@ConfigurationProperties` bean (a record, typically)
  now picks up a changed property. There is nothing to write a new value into,
  so the bean is destroyed and rebuilt through the same constructor binding
  startup used, against the already-updated Environment, and the fields that
  held the old instance are re-pointed at the new one. Measured live twice over
  on Boot 3.3: the endpoint reading the record served v1, then v2, then v3 as
  the property file was edited, no restart. When the rebuild fails the old
  instance keeps serving and the message says a restart applies the change,
  which is exactly what this path used to say always.

- A settings checkbox for the JPA mapping refresh, "Refresh JPA mapping when an
  entity field changes (opt-in)", under General. The feature shipped in 1.0.26
  as the agent argument `jpaRefresh=true` but nothing in the IDE wrote it, so it
  could only be turned on by editing agent arguments by hand. The checkbox is
  persisted like every other setting and flows through the one args builder all
  three injection paths share, run configurations, direct attach and the SAP
  Commerce wrapper.conf install, so switching it on reaches the agent wherever
  it starts. The comment states the requirement plainly: it rebuilds the
  persistence unit on JetBrains Runtime or DCEVM with `ddl-auto` at
  update/create/create-drop, names the field in the log otherwise, and closes
  persistence contexts open from before the rebuild.


- A brand-new component class becomes a live Spring bean on any JDK.
  Component scanning runs once at startup, so a class created afterwards
  loaded fine and its bean simply never existed; a fresh class is also the one
  place the stock-JDK wall does not stand, because nothing about it lives in a
  companion. When a never-loaded class file carries one of Spring's stereotype
  annotations, the agent registers its definition in the context whose
  classloader defines it and instantiates it through the full lifecycle,
  autowired constructors included; a new controller's mappings are registered
  the same moment. Measured live: two files dropped into a running
  application, "New bean registered" twice, and the new endpoint answered 200
  with its constructor-injected dependency wired. A failed creation removes
  the definition again and says so; a name collision defers to the existing
  bean's own reloader. Found and fixed along the way: the agent's
  find-loaded-class helper answered "loaded" by loading, which had hidden this
  whole class of features.

- A brand-new `@Entity` class is mapped without a restart, on a stock
  JDK, when `jpaRefresh=true`. The persistence unit's managed-class list is
  scanned once at startup and the rebuild reuses it (measured: the rebuild ran
  and the fresh metamodel still missed the class), so the new class is first
  added to the unit info, then the unit is rebuilt and verified to carry it.
  Measured live on Boot 3.3 with H2: "rebuilt persistence unit 'default' in
  44ms and the new mapping carries it. The column was created by
  hbm2ddl.auto=update". With several persistence units the agent declines and
  says which ambiguity stopped it; ddl-auto is read from the unit about to be
  rebuilt.

- Members a reload removes disappear from reflection. A stock JDK cannot take
  a member out of a loaded class, so removed fields and methods stayed visible
  to every scan and kept being acted on; measured: a removed getter kept being
  serialised into JSON responses. Removed names now join the same hiding the
  agent's own injected members use, at the reflection root where available
  (the JDK's filter maps are extended with a direct union write, past their
  once-per-class registration API, reached through VarHandles because
  Reflection filters its own fields out of core reflection) and at the
  call-site bridge everywhere else. Measured live: the response lost the
  removed getter's key on the next request. A method name is only hidden when
  no overload of it survives, and old code already holding the member still
  runs.

- A changed compile-time constant is named instead of silently half-applying.
  javac copies a `static final` ConstantValue into every use site, so after a
  reload every OTHER class keeps the old number, and no tool can fix that from
  the class that changed. The agent now diffs the ConstantValue attributes
  against the previous bytecode and warns with both values, stating that the
  class's own uses are current and inlined call sites keep the old value until
  their classes are rebuilt. Measured live: constant flipped 7 to 11, the
  warning named both, and the class's own endpoint served 11.

- A `@Value` placeholder field picks up a changed property. Spring resolves
  `@Value` once at injection and nothing re-reads it, so the Environment could
  hold the new value forever while the field kept the old one. On a property
  save the live singletons are swept, every field whose placeholder reads a
  changed key is re-resolved through the bean factory's own embedded-value
  resolver and written in place, AOP proxies unwrapped to their targets first.
  Measured live: the endpoint served the old value, the file was edited, and
  the next request served the new one, with `Re-injected 1 @Value field(s)` in
  the log. Left alone on purpose and stated: SpEL expressions (re-evaluating
  arbitrary code at a moment it did not choose) and `@Value` constructor
  parameters.

- The last enum constant can be removed on a running JVM. Removal was refused
  wholesale because taking a constant out renumbers everything after it; the
  tail has nothing after it, so the survivors keep their ordinals and the
  append's machinery runs in reverse: the private array shrinks, the caches
  clear, `values()` stops returning the constant and `valueOf` throws for its
  name, which is what removal means. Measured live both on a plain JVM and as
  an integration scenario on SAP Commerce; a middle removal is still refused
  with the ordinal explanation, a tail that does not match declines untouched,
  and an enum is never emptied. Stated where it is done: objects and
  collections already holding the constant keep it, and a database row storing
  the name now fails `valueOf`.

- A saved `*-backoffice-config.xml` resets the running backoffice's
  configuration caches. cockpitng reads the view configuration once and
  answers from the caches inside its configuration service; the agent now
  classifies the file, finds every `CockpitConfigurationService` implementing
  cockpitng's own `Resettable` contract and calls its `reset()`, never
  `resetToDefaults()`, which would erase the customisations users made.
  Measured live on SAP Commerce: "Backoffice configuration cache reset
  (4 service(s))" on save. The honest edge is stated in the log: where the
  running backoffice reads configuration from the packaged module archive
  rather than the extension folder, the packaged copy answers until the next
  build.

- Three integration scenarios hold the new ground on a live SAP Commerce
  server: a reloaded body full of lambdas (23-scenario suite, all green), an
  edited `@Cacheable` condition taking effect, and the enum tail removal
  round-tripping back through an append when the baseline is restored.

### Fixed

- A lambda edited into a reloaded method body now links. javac gives every
  lambda a synthetic `lambda$...` method plus an `invokedynamic` that names it,
  and on a stock JDK both halves broke: the synthetic cannot be added to the
  loaded class, and the companion, which carries every other body, skipped
  `lambda$` methods outright, so the first call answered
  `NoSuchMethodError: demo.Api.lambda$added1$0` out of a source line that
  looked perfectly ordinary. The companion now carries the lambda bodies as
  plain copies, the method-handle constants that name them are re-pointed at
  the companion, and because `LambdaMetafactory` then spins a proxy that calls
  the implementation by a name a hidden class does not have (measured:
  `ClassNotFoundException` at first call on JDK 21), those sites link through
  the agent's own factory, which uses the already-resolved handle and never a
  name. Resolving against the original class instead would be quietly wrong,
  not merely limited: javac numbers the synthetics per class in declaration
  order, so one added lambda renumbers the rest and a stale name can be a
  different lambda's body. Measured live on Boot 3.3: a body given a stream
  with two lambdas, a lambda capturing `this` that reads a field added by the
  same save, and a method reference to a method added by the same save, all
  answer correctly on the next request. The honest trade, stated: the object
  is a reflective proxy rather than a spun class, and a serializable lambda
  loses its serializability until restart.

- Adding a private helper method to a controller no longer prints "a handler
  method added by this reload is not visible to the mapping scan and needs a
  restart". Every added method was treated as a would-be handler, so a helper,
  or the `lambda$` synthetics an edited body brings along, ended in a restart
  warning about handlers that never existed; with the lambda fix above, that
  was every lambda edit in a controller. The added methods are now filtered by
  their mapping annotations read from the bytecode: no mapping annotation, no
  claim and no warning. Measured live: a helper-only add reloads without a
  word from the mapping step, and a real `@GetMapping` add in the same session
  is mapped and answers. (The suspected mapped-but-404 from the audit notes
  did not reproduce in five attempts; the 404s came from the measurement
  racing the reload, and the endpoints answered once the registration they
  raced had landed.)

## [1.0.26] - 2026-08-20

### Added

- An appended enum constant now round-trips through Jackson without a restart.
  Jackson builds an enum's serializer and deserializer once per ObjectMapper
  and keeps them sized to the constants that existed at first use; measured on
  Spring Boot 3.3.4 (stock JDK 21, Jackson via spring-boot-starter-web) after
  appending URGENT to a two-constant enum whose endpoints had already served
  traffic: serialising the new constant answered HTTP 500
  (`HttpMessageNotWritableException: Could not write JSON: Index 2 out of
  bounds for length 2`) and deserialising its name answered HTTP 400 (`not one
  of the values accepted for Enum class: [HIGH, LOW]`), while old constants
  kept working both ways. After a successful append the agent now flushes the
  serializer cache, the deserializer cache and the root-deserializer map of
  every ObjectMapper registered as a Spring bean, purely reflectively: Reclazz
  gains no Jackson dependency, and an application without Jackson or without
  Spring is measurably untouched (the plain-Java append run is byte for byte
  the same). Verified live after the fix: the same endpoints serialise
  `{"code":"T-URGENT","priority":"URGENT"}` and deserialise
  `deser:URGENT:ordinal=2`, old constants unchanged, an unknown name still
  400. A mapper is only counted, and only touched, when all three members are
  located first, so a Jackson that renames one is skipped rather than
  half-flushed; mappers that are not Spring beans stay stale and no message
  claims otherwise. The append success line reports the flush only when at
  least one mapper was actually flushed.

- The plugin now writes `--sun-misc-unsafe-memory-access=allow` where it
  writes JVM options, gated on the real version of the JVM that will start.
  The flag is what keeps enum constant appends working on JDK 26, which
  refuses the needed Unsafe access by default (JEP 471), and it silences the
  JVM's deprecation warning on 24 and 25; but the option only exists from JDK
  23, and starting an older launcher with it fails outright, measured on
  SapMachine 21: `Unrecognized option: --sun-misc-unsafe-memory-access=allow
  ... Could not create the Java Virtual Machine`. So the gate is detection,
  not guessing. For SAP Commerce installs the platform's own JDK is read from
  the generated `tomcat/conf/wrapper.conf` (`wrapper.java.command`, verified
  on a 2211-jdk21 project to name the server's real JDK binary) and that
  JDK's `release` file; a project that has never generated its wrapper config
  yields no answer and no flag, because a missing flag costs a declining enum
  append with a message naming it while a wrong one costs the server refusing
  to boot. For run configurations the gate is the configuration's own JVM
  (`params.jdk`, which may be an alternate JRE rather than the project SDK),
  and the flag is added only from feature version 24, where it starts having
  an effect.

- JPA mapping refresh, opt-in via the agent argument `jpaRefresh=true`. When a
  reload adds or removes a persistent field on a mapped class, and the VM has
  enhanced class redefinition (JBR/DCEVM), and `hbm2ddl.auto` is update, create
  or create-drop, and the entity's owning factory bean is Spring's
  `AbstractEntityManagerFactoryBean`, Reclazz rebuilds the persistence unit
  instead of only warning: it invokes the bean's protected
  `createNativeEntityManagerFactory()` (which runs the schema action, so the
  column is created), swaps the bean's private `nativeEntityManagerFactory`
  field, and closes the old factory. Spring resolves every injected
  EntityManagerFactory, `@PersistenceContext` EntityManager and Spring Data
  repository through that field at call time, so nothing else needs recreating.

  Measured before implementing, on Spring Boot 3.3.4 with Hibernate 6.5.3 and
  file-based H2, JBR 25 with `-XX:+AllowEnhancedClassRedefinition`,
  `ddl-auto=update`, adding a field `currency` to an entity: the rebuild took
  95ms scripted externally and 65ms through the agent path, the CURRENCY
  column appeared in the table, the new metamodel carried the field, and a
  persist-flush-clear-find round trip through both an EntityManager and a
  repository injected before the swap returned the written value ("EUR" and
  "GBP", previously null). A second ordinary request after the swap worked;
  the rebuild ran on a request thread and on the agent's reloader thread
  without deadlock. The stated scope is printed with the result: open
  persistence contexts from before the rebuild are closed.

  Every non-qualifying case keeps the existing warning byte for byte. The only
  addition is the sentence "Start the agent with jpaRefresh=true to rebuild
  the persistence unit automatically.", appended only when the flag is the one
  thing missing, verified live: JBR without the flag prints the warning plus
  that sentence, and a stock JDK (SapMachine 21) with the flag prints the old
  warning unchanged, because a rebuilt metamodel cannot see a field the loaded
  class never physically gained.

- A save that changes the superclass AND has a method body needing the new
  parent no longer costs the whole save. Every other edited body reloads;
  the entangled method is pinned to the implementation it had, and the
  warning names it with its reason: "The method bodies in this save were
  applied, except c (calls yalnizB2, which only Base2 provides), which keeps
  the implementation it had." Anything a pin cannot cover still refuses the
  whole class, which was the previous behaviour and stays the floor: a field
  typed as the new superclass, a constructor body needing it, a missing
  old-superclass constructor, a save that also removes members, or a class
  with no cached previous version.

  The first attempt at this crashed a live application, and the fix is built
  around that measurement. Skipping the entangled method in the companion
  was not enough: the redefine payload still carried the method's NEW body,
  the transformer renamed it over `__reclazz$v0$...`, and the trampoline's
  fallback dispatched into a body calling a member only the new superclass
  provides (`UnsupportedOperationException: Reclazz: method not found:
  Service.yalnizB2`, on the application's own thread). So pinning now means
  the OLD body is what the loaded class ends up holding: the transformer
  keeps its last emitted bytecode per class (deflated; the cache size is
  logged when the watcher starts, and measured at 3 classes / 2 KB on the
  plain-Java replay and 55 classes / 298 KB deflated on the live SAP
  Commerce install watching all extensions, nowhere near the 30 MB that
  would have forced restricting it to developer source roots),
  the reverted payload is transformed up front, the pinned methods' previous
  `__reclazz$v0$` bodies and trampolines are spliced in from that cache, and
  the spliced payload is what `redefineClasses` applies. The transformer
  became idempotent for this (its own output, recognised by the injected
  `__reclazz$lookup` field, passes through untouched), which is what makes
  an already-transformed payload safe to redefine with the transformer still
  registered. The pinned methods' MutableCallSites are left alone.

  Replayed live on SapMachine 21 with the exact crash scenario (Service
  moves from Base1 to Base2, a() and b() edited, c() calls yalnizB2()):
  a() and b() served their new bodies on the next tick, c() kept serving its
  old one, the warning named c with its reason, zero exceptions in the
  application, and both a further pinned save and an ordinary reload of the
  same class afterwards worked. When the cache has no entry for the class,
  the reload refuses the whole class up front and nothing is half-applied,
  which the unit suite holds. The cache is warm for every class the
  transformer emitted, because the transform runs at class load and the
  cache is written on its way out; the states without an entry (loaded
  before attach, never loaded, or the validation fallback that loads a class
  untransformed) never reach the salvage with something to pin.

- Reclazz's injected members are now hidden at the root of reflection, inside
  the JDK, not only at rewritten call sites. The existing bridge rewrites
  `Class.getDeclaredMethods()` call sites, and that can never be complete:
  invoking `getDeclaredFields` through a `Method` object
  (`Class.class.getMethod("getDeclaredFields").invoke(target)`) reaches the JDK
  with no call site to rewrite, and a `__reclazz$` field surfacing in a
  framework scan through such a route was observed once in the field and never
  reproduced. The agent now registers every `__reclazz$` member with the JDK's
  own filter (`jdk.internal.reflect.Reflection.registerFieldsToFilter` and
  `registerMethodsToFilter`, the mechanism that hides `IMPL_LOOKUP` from scans
  of `MethodHandles.Lookup`), reached via `Instrumentation.redefineModule`.

  Measured on SapMachine 21 and JBR 25, in a live app under the agent: before
  the first reload, meta-reflection listed `__reclazz$ext`, `__reclazz$lookup`
  and two `__reclazz$v0$` method copies; after it, direct scans, meta-reflection
  and `getDeclaredField` by name all answer as if the members did not exist,
  and `Method.invoke` on real methods is untouched. Registration happens per
  class on its first reload (the JDK accepts exactly one registration per
  class, so it carries every name at once), and everything the engine itself
  reads reflectively, the class's lookup and the ext field, is captured before
  the filter goes on; the second and later reloads were verified live on both
  JVMs. A JVM that refuses any part of the probe gets one info line and exactly
  the previous behaviour. Scans that a framework cached before the class's
  first reload are unaffected either way, which is why the call-site bridge
  stays.

### Evaluated and deferred

- Reordering or inserting enum constants without a restart, which today is
  refused outright. The in-memory side is mechanically repairable by
  name-based remapping (permute each EnumMap's value array, translate EnumSet
  bits, rebuild `$SwitchMap` tables from old name to new ordinal); the
  blocker has always been `@Enumerated(ORDINAL)` columns, where the database
  keeps the old numbers and no in-memory repair reaches them. What was
  measured is the gate, not the feature: whether the loaded JPA metamodel
  plus reflection can say reliably that a given enum is persisted ORDINAL
  somewhere. On Spring Boot 3.3.4 with Hibernate 6.5.3, walking
  `Metamodel.getManagedTypes()` and reading `@Enumerated` off each
  attribute's `javaMember` found every enum-typed attribute, including the
  `@ElementCollection` plural: an unannotated attribute reports as
  ORDINAL-by-default (which is what JPA makes it), `@Enumerated(STRING)` is
  visible, and `@Convert` is visible as its own category, whose storage
  format cannot be known without running the converter. Every blind spot
  (converters, Hibernate `@JdbcTypeCode`, XML mappings, custom UserTypes)
  degrades toward refusing, never toward allowing, so the gate is sound in
  the only direction that matters.

  Deferred with this design recorded: the remap would run only when (1) the
  developer opted in by agent argument, (2) the gate walked every reachable
  metamodel and found the enum only in STRING-mapped attributes, zero
  ORDINAL and zero converted, and (3) the report still warned that ordinals
  serialised outside the JVM's sight (native SQL, caches, other services
  sharing the database, files) cannot be seen by any gate. Applications
  without a reachable JPA metamodel, including SAP Commerce, fail the gate
  by construction and keep today's refusal. Not implemented: the remap
  machinery is heap-wide surgery an order beyond the append, and the
  measured gate is the part that had to be true before any of it is worth
  building.

- An Unsafe-free enum append on JetBrains Runtime, as JDK 26 insurance. The
  idea: enhanced redefinition might accept a redefinition that strips
  ACC_FINAL from the enum's static fields, at which point the constant can be
  built by injected bytecode with the enum's real constructor and stored with
  a plain PUTSTATIC, no sun.misc.Unsafe anywhere. Measured on JBR 25.0.2 with
  `-XX:+AllowEnhancedClassRedefinition`: the redefinition that definalises
  `$VALUES` and the constant fields, adds a SHIPPED field and adds a
  `__reclazz$` init method is accepted; the init method built
  `new CStatus("SHIPPED", 2)` through the constructor and grew `$VALUES`;
  after clearing the two Class caches with plain reflection
  (`--add-opens java.base/java.lang`, which the agent already requests),
  `values()=[NEW, PAID, SHIPPED]` and `valueOf("SHIPPED")` with ordinal 2 both
  answered correctly, and `Field.set` on the definalised `$VALUES` works for
  later appends. Stock SapMachine 21 refuses the same redefinition with
  "attempted to change the schema (add/remove fields)", so this is a JBR-only
  path, exactly as hoped.

  Deferred because the spike's clean result does not make the agent
  implementation small. The developer's new `<clinit>` builds every constant,
  old and new, and cannot be rerun without giving the old constants new
  identities; the injected initialiser therefore has to carry only the
  appended constants' construction, which for enums with constructor
  arguments means slicing each constant's argument expressions out of
  `<clinit>` bytecode, plus a second redefinition pass and its idempotency
  story in both reload engines. Meanwhile JDK 26 continuity is already
  covered on every JVM by `--sun-misc-unsafe-memory-access=allow`, which the
  plugin now writes where the JVM is measured to accept it. Worth reopening
  when that flag starts disappearing (its removal is scheduled after the
  Unsafe methods are gone), with the spike under scratchpad c2spike as the
  starting point.

- Throwing stubs for removed methods: the idea was to re-point a removed
  method's call sites at a handle that throws `NoSuchMethodError` naming the
  method, so stale calls fail loudly instead of running code the source no
  longer contains. The named kill condition was framework machinery invoking
  every visible method during normal operation, and it was measured to happen:
  on Spring Boot 3.3.4 (Java 21, Jackson via spring-boot-starter-web), a DTO
  whose getter was removed by a reload turned its JSON endpoint into
  `HTTP 500` with `HttpMessageNotWritableException: Could not write JSON:
  Reclazz: getRemovable was removed by a reload`. Jackson's serializer is
  built from a member scan and invokes every getter it found on every
  serialization, and neither route avoids the stub: the cached accessor
  dispatches through the same trampoline call site a re-scan would find,
  because the removed member stays in the loaded class (no JVM can take it
  out). So a throwing target fires on traffic that never names the removed
  method, and shipping it default-on would turn a getter removal into a broken
  endpoint. A CGLIB-proxied `@Cacheable` bean losing an unrelated method kept
  answering normally on its other methods, so proxies alone would not have
  killed it; Jackson did. Opt-in was ruled out in the proposal itself as
  halving the value, so nothing shipped.

  The same measurement recorded what happens today, and it is two different
  behaviours. When the class has no members added by an earlier reload, the
  constructor-body redefinition succeeds and carries the
  `AddedMemberStripper` stub for the removed method, whose renamed copy
  replaces the old implementation, so existing callers already meet
  `UnsupportedOperationException: Reclazz: <name> was removed by a reload`
  (measured on both the direct caller and the Jackson path above). When the
  class does carry added members, that redefinition is refused and existing
  callers really do keep the previous implementation, which is the only case
  the reloader's warning sentence describes correctly today.

### Changed

- The enum messages now carry the SAP Commerce half of the enumtype story.
  Read end to end from the platform's generated sources: a static enumtype
  compiles to a real Java enum (`public enum ImportStatus implements
  HybrisEnumValue`), so an items.xml save flows through the codegen reloader's
  `ant build`, the regenerated class reaches the class watcher, and Reclazz's
  append makes the JVM side whole; a dynamic enumtype (such as OrderStatus)
  compiles to a plain class whose values materialise through its own
  `valueOf` cache and never meet the enum append at all. In both cases the
  platform persists the value as a reference to its EnumerationValue item,
  and that row exists only after Update Running System or an ImpEx creates
  it. The append success path now says so when the appended enum implements
  `HybrisEnumValue` (detected by interface name, so no Hybris class is ever
  loaded and other platforms never see the line), and the codegen reloader's
  items.xml reminder now covers enumtype values alongside new attributes.

- The enum append success message now tells the measured truth about Java 21
  switches. What each switch shape does with an appended constant was measured
  on stock JDK 21 and JetBrains Runtime 25, with and without enhanced
  redefinition, all three agreeing: a classic switch with a written default
  takes it (the grown `$SwitchMap` slot is javac's "not one of my cases"); an
  exhaustive switch with no written default throws `MatchException` on the new
  constant, because javac plants a throwing default in every switch it proved
  exhaustive (`IncompatibleClassChangeError` when compiled at source levels
  before 21); and a pattern switch with a guard or type pattern, which
  compiles to `invokedynamic SwitchBootstraps.enumSwitch` and not to a table,
  needs no help at all: a call site linked before the append matched the new
  constant with its total type pattern and threw `MatchException` where
  exhaustive, never a wrong branch and never a stale answer. The suspected
  correctness bug, an indy call site caching a mapping sized to the old
  constant universe and misrouting the new one, does not exist on any tested
  JDK; `PatternSwitchAppendTest` pins all of this so a JDK that starts
  caching will be caught. The old message claimed switches "take their
  default branch instead of throwing", which is wrong for the exhaustive
  shape, where the default branch IS a throw.

- The log says which SAP Commerce line the server is: `Platform version:
  2211-jdk21.8`, read from the platform's own `build.number`. Two lines are in
  the field at once, because SAP moved the platform to Java 21 and Spring 6.2 in
  the 2211-jdk21 update and blocks new Java 17 builds after 31 August 2026, so
  every installation is migrating or has just migrated. It was the first
  question worth asking about any report, and the answer was two directories
  away from a log that said only "Platform: Hybris (auto-detected)".

- The verified matrix now says what it was actually measured on. The 20
  integration scenarios have been running against 2211-jdk21.8 with Spring
  6.2.12 on Java 21, and the table said "2211", which now reads as the Java 17
  line that is being retired. Spring 6.2 is listed too: it was covered through
  the SAP Commerce run and only Spring Boot's 5.3 and 6.1 were claimed.

### Fixed

- A memory leak in the reflection-root filter, the same shape 1.0.22 removed
  elsewhere. Hiding an injected member handed the class to the JDK's own
  `fieldFilterMap`/`methodFilterMap`, which keep a strong `Class` key with no
  removal API, so a class on a Tomcat webapp loader that a redeploy discards
  could never be collected and neither could its whole loader. Measured before
  the fix on a throwaway loader: not collectable. The filter now registers
  only for classes on the system classloader's permanent chain, which never
  unload anyway; a discardable loader's class keeps the call-site bridge cover
  it had before the filter existed. A throwaway-loader retention test holds it.

- The value of a static field added by a reload no longer pins the class or its
  loader. It was kept in a process-global map keyed by class name, and for an
  appended enum constant that value is an instance of the class itself, so the
  map held the value, the value held its class, and the class held its loader
  for the life of the JVM: on a webapp loader a redeploy discards, a leak of
  the whole application. The storage is now keyed by the owning class the way
  the instance-field store already was, so it is collected with the class. A
  retention test, and a spike that shows the old design uncollectable and the
  new one collectable, hold it. Live E2E on SAP Commerce after the change: 20
  of 20 reload scenarios pass with no `NoSuchFieldError`.

- The last-known-good bytecode cache, used by the superclass salvage, no longer
  grows with the size of the codebase. It kept one deflated class file for
  every watched class the server ever loaded and never evicted it, about 4000
  entries and roughly 20 MB deflated on a large SAP Commerce install. It is now
  an 8 MB least-recently-used cache. Its only consumer reads the class it is
  reloading right then, always the most recently touched entry, so the cap
  keeps everything the salvage asks for and drops the thousands of classes
  loaded once at startup and never edited; a miss falls to the whole-class
  refusal the salvage already uses, so it is never wrong, only occasionally
  less generous.

- An enum append published its grown `$VALUES` array and cleared reflection
  caches with plain non-volatile writes, so a thread calling `values()` or
  `valueOf()` at the same time saw them only by luck of the reload path's other
  fences. A release fence after the writes makes the publication safe, once per
  append and off any hot path.

- The README's two enum sentences now agree with each other and with the
  code. The features list still said "Adding an enum value still needs a
  restart", written before the append existed and contradicting the
  comparison table three screens up; it now states the shipped scope. And
  the one thing no repair can reach is stated where the capability is
  claimed: an array the application itself sized with `values().length`
  before the reload keeps its old length, and indexing it by the new
  constant's ordinal throws. Nothing can enumerate the heap for such arrays,
  so the sentence is the fix.

- The removed-method warning now says what actually happens to existing
  callers, which was measured to be three cases where one sentence claimed
  one. The old warning always said "existing callers will continue using the
  previous implementation". When the constructor-body redefinition lands, it
  installs the remover's stub over the removed method's renamed fallback, so
  a call site never retargeted to a companion throws
  `UnsupportedOperationException: Reclazz: <name> was removed by a reload`
  (measured on Spring Boot 3.3.4: a removed getter turned its JSON endpoint
  into HTTP 500 while the message said old code was still serving). A site
  that WAS retargeted by an earlier reload keeps dispatching to that
  companion body and never reaches the stub (measured on the SAP Commerce
  integration run: reload the method, then remove it, and callers keep the
  reloaded body). And when the redefinition is refused, every caller keeps
  what it had.

  The discriminator is knowable at warn time and is used: the warning moved
  to the redefinition site, where its outcome is in hand, and consults the
  dispatch table for whether each removed method's site was ever retargeted.
  Methods whose callers will throw are reported with "restore the method or
  restart"; methods whose callers keep serving are reported with "existing
  callers keep the previous implementation until restart". Writing the test
  for the refused case measured one more thing worth recording: the
  transformer rewrites the class's metadata record during every
  redefinition, so a healthy record re-detects an earlier-added member as
  added and the payload re-strips it, and the redefinition lands again; the
  refusal arises when the record still lists the added member as existing.
  Dispatch behaviour is unchanged, message only.

- The ImpEx integration scenario stopped failing at random. Importing an ImpEx
  is not synchronous with saving one: the agent hands the file to the platform's
  own cronjob, so "the agent reported the import" and "the data is readable" are
  different moments. The test slept for a fixed delay and read once, and on one
  run it reported `Expected 'Reclazz Test Title v2', got 'Reclazz Test Title v1'`
  while the log showed the import twice, five seconds apart, with the read
  landing between them.

  It now waits for the agent's own import event, the signal the rest of the
  suite is built on, and then polls the value instead of guessing when it will
  appear. Three consecutive runs after the change: 20/20 each, with the scenario
  taking 3.5 to 3.7 seconds, which is no slower than the sleep it replaced.

- Attaching to a JVM that was started with dynamic agent loading disabled now
  says what to do about it. JEP 451 warns from Java 21 and will disallow the
  attach in a future release; a server started with
  `-XX:-EnableDynamicAgentLoading` refuses today. The JVM's own sentence names
  the flag and stops there, and it was reaching the developer wrapped in two
  that added nothing: "Failed to attach to PID 1234: Failed to load agent
  library: Dynamic agent loading is not enabled...". The message now says where
  the flag goes, which differs by platform, and that a server started with the
  agent already on its command line never meets this at all.

- A JVM that refuses `sun.misc.Unsafe` no longer costs the whole class reload.
  JEP 471 is phasing those methods out, and JDK 26 refuses them by default;
  appending an enum constant needs them, because writing a final field has no
  supported alternative (a VarHandle from `unreflectVarHandle` answers
  `UnsupportedOperationException` for a final field, with or without
  `setAccessible`, instance and static alike).

  Tested by bringing JDK 26's behaviour forward with
  `--sun-misc-unsafe-memory-access=deny`. Before: `Hot-swap failed for Status:
  Structural reload failed: staticFieldBase`, with a method body changed in the
  same save lost along with the enum, and a JDK internal name presented as the
  reason. Now the enum declines with a sentence naming the policy and the flag
  that reproduces it, and everything else in the save reloads.

  On Java 24 and 25 the JVM prints its own deprecation warning for this, ending
  with a request to report it to the maintainers of a Reclazz class. Reclazz now
  answers that in the same breath, so nobody has to open an issue about a
  deliberate choice.

  Both messages name `--sun-misc-unsafe-memory-access=allow`, which was measured
  rather than assumed: it silences the warning on Java 25 and is what keeps the
  feature working on JDK 26. The claim in the comparison table now says JDK 17
  to 25 rather than any JDK 17+, with that flag as the way past it.


## [1.0.25] - 2026-08-18

### Changed

- The agent no longer ships Byte Buddy, and is 0.7 MB instead of 10.2 MB. It was
  there to emit two probe classes that ask the JVM whether it accepts a
  structural redefinition, and in one file only for the copy of ASM bundled
  inside it. Both are ASM's job and ASM was already shipped. The agent is loaded
  into the JVM that runs your application, so every library inside it is a
  library inside that application: this was 25 MB of classes to save sixty
  lines. Byte Buddy remains a test dependency, where it never reaches anyone.

- The file watcher starts when the application reports ready instead of after a
  fixed thirty seconds. Spring's context refresh is already instrumented, so the
  moment a context finishes is known exactly; the configured delay stays as the
  cap, because a plain Java application has no context to refresh and an
  application that fails to start must not leave the watcher waiting. Measured:
  a Spring Boot application starts watching after 4.2 seconds instead of 30, and
  SAP Commerce after 4.6, with all 20 integration scenarios still passing.

### Fixed

- A class the JVM has never loaded is no longer reported as having been "loaded
  before Reclazz could instrument it". Missing metadata has two causes and only
  one of them is worth telling anyone: a class that really did miss the
  load-time transform. The other is an ordinary new file, and the message was
  appearing every time one was compiled beside a changed one, describing a
  startup-ordering problem the reader did not have.

- The integration suite stopped under-reporting what the product does. Two
  scenarios checked an old endpoint and noted that a newly added one was
  "invisible (documented)", which stopped being true when handler methods added
  by a reload started being mapped. Both now ask for the new endpoint, and both
  pass on SAP Commerce with a stock JDK.

### Known limitation

- A documented limitation turned out not to exist, and two mechanisms for the
  remaining reflection gap were proven in spikes; both are recorded here so the
  next step starts from measurements.

  The companion generator's javadoc claimed intra-class calls were not
  retargeted, so a method changed together with its callee would keep invoking
  the old callee. Measured live across two generations (change A and B, then
  only B, for private and protected callees): A observes the newest B every
  time. The claim predates the trampoline transform and is now replaced by the
  measured behaviour.

  For hiding injected members from every reflective path at once: the JDK's own
  root-level filter (`jdk.internal.reflect.Reflection.registerFieldsToFilter`),
  reached via `Instrumentation.redefineModule` opening
  `jdk.internal.reflect`, was measured working on JDK 21 and 25. It hides
  `__reclazz$` members from direct scans, from meta-reflection (which no
  call-site rewrite can ever catch), and from `getDeclaredField` by name, with
  no `sun.misc.Unsafe` involved. This is the planned replacement for chasing
  reflective call sites one at a time, and the JDK-26-safe route for forged
  members.


- Adding an interface on a stock JDK stays refused, and a subclass-based
  workaround was evaluated, measured and deferred. The mechanics work: a
  generated nestmate subclass of the loaded class carries the new interface,
  and an instance of it answers `instanceof` true for both the original class
  and the interface, with inherited and default methods working. The honest
  blockers, for whoever picks this up, are not the ones that first come to
  mind. Split identity (`getClass()` returning a generated name, a
  `getClass()`-based `equals` treating old and new instances as foreign) is
  exactly what every CGLIB-proxied Spring bean already exhibits, so for
  container-managed instances it is a tolerated cost, not a new one. The real
  costs are: interface methods newly implemented on the class live in the
  companion engine behind invokedynamic, so the subclass would need bridge
  stubs kept consistent across later reloads; serialization and session
  persistence would see a class name that does not exist after a restart; final
  classes and constructor wiring need Spring's own bean instantiation rather
  than `newInstance()`. A viable shape exists (opt-in, Spring-beans-only,
  instantiated through the BeanFactory, refused for classes the application
  also instantiates via `new`), and the first real user request for this is the
  trigger to build it rather than re-deriving it from zero.


- Appending an enum constant costs about 1.5 seconds on a large server, and it
  is worth knowing why before anyone tries to shave it. Measured on SAP
  Commerce: the reload that appends takes 1673ms, the same enum reloaded again
  with nothing to append takes 135ms, and an ordinary class takes 334ms. The
  time is the switch-table scan, which asks every loaded class whether it holds
  a table for this enum, and a Hybris JVM has tens of thousands of them.

  Narrowing the scan by classloader visibility was tried and measured at
  1673ms, which is no gain: on that platform almost every class can see the
  enum, so the filter excludes nothing. It was reverted rather than kept as an
  unmeasured improvement. The cost is paid once per enum, since a constant that
  is already live is not appended again, and it buys a server restart of four
  to ten minutes.


- A superclass change still costs the whole class when one method body needs
  what the class is losing. The other methods edited in the same save are
  refused with it.

  Applying them per method was tried and reverted, because the first attempt
  crashed a running application, and the mechanics are worth recording so the
  next attempt does not rediscover them. A transformed class keeps its original
  body under a renamed method, `__reclazz$v0$<name>$<hash>`, and the method that
  keeps the original name becomes a pure trampoline: `aload_0`,
  `invokedynamic`, `areturn`. The real body is either in the companion or in
  that renamed method.

  So leaving an entangled method out of the companion is not enough. The
  redefinition payload still carries its new body, the transform renames that
  body over the old one, dispatch falls back to it, and the call it could not
  resolve throws `UnsupportedOperationException: method not found` in
  application code.

  Doing it properly needs the old body carried into the payload: capture the
  loaded class's bytes before redefining (a retransform-capture, which re-enters
  our own transformer, or storing last-known-good bytes, which costs memory per
  class), lift `__reclazz$v0$<name>$<hash>` out of them, and splice it in. The
  captured body is already transformed, with invokedynamic call sites of its
  own, so the second pass over it has to be measured rather than assumed.


## [1.0.24] - 2026-08-18

### Added

- An added static field now gets the value its initialiser would have given it,
  instead of reading as null or 0 until a restart.

  Two routes, because javac uses two. A compile-time constant such as
  `static final int MAX = 50` never reaches `<clinit>` at all: it is stored in a
  `ConstantValue` attribute on the field, so the value is read straight off it
  and no code runs. Everything else is a run of instructions in `<clinit>` that
  starts with an empty operand stack and ends at that field's `PUTSTATIC`, and
  that run is lifted out and executed on its own.

  What this deliberately does not do is re-run `<clinit>`. Doing that would
  reset every other static the application has been mutating since startup, and
  re-fire whatever side effects the static block has. So an initialiser that
  cannot be separated from the rest of the block, because it shares a computed
  value with another field, because it branches, or because it sits inside a
  try/catch, is left alone: the field reads as the type default exactly as
  before, and the log now names the field and says which of those it was.

  The field is initialised once. A field a reload adds never enters the loaded
  class's schema, since the JVM cannot add one, so every later reload of that
  class diffs it as added again; initialising it each time would have emptied a
  cache because somebody edited a method body in the same class.

- An enum constant added on the end is now applied to the running JVM, on any
  JDK 17 or newer. `values()` and `valueOf` return it, switches compiled before
  it existed take their default branch instead of throwing, and the EnumMap and
  EnumSet instances that were built before the reload accept it.

  Three pieces. The constant is built and the enum's private array grown, which
  the class initialiser would have done and will not do twice. The synthetic
  tables javac generates for a switch over an enum from another file are grown,
  with the new slot left at zero, which is the value javac uses for "not one of
  my cases". And EnumMap and EnumSet, which size their storage from the enum
  when they are built, are taught to notice that it grew: their instances cannot
  be found on the heap, so a repair call is injected at the head of their
  instance methods, installed on the first append and never before.

  Only an append. Inserting, removing or reordering renumbers every constant
  after the change, and nothing in memory or in a database survives that, so it
  is refused with its own message. Reordering counts even though no name moved,
  which a comparison by set would have called no change at all.

  Every JDK internal this reaches for is located and identified before anything
  is written, so a release that moves one makes Reclazz decline and print what
  it printed before this existed. It does not half-apply.

### Fixed

- Adding an interface to a class was reported as a successful reload and did not
  happen. The analyser never compared interfaces at all, so the reload took the
  ordinary path: the method bodies landed, the redefinition that would have
  carried the interface was refused by the JVM, and the refusal was swallowed by
  the handler written for a different and harmless case. What reached the
  developer was `Reloaded Service (19ms)` and a class whose `instanceof` was
  false against an interface their source clearly declares, which sends them
  looking for a bug in their own code.

  Interfaces are now compared. On a stock JDK the change is refused by the JVM,
  and Reclazz names the interface, says an `instanceof` or a cast still answers
  the old way, and records it in the restart ledger; everything else in the class
  still reloads. On JetBrains Runtime or DCEVM with
  `-XX:+AllowEnhancedClassRedefinition` the change is applied for real, including
  to objects created before the reload, and there is nothing to warn about.

- A field added to a JPA entity reloaded onto the class and was never persisted,
  and the log said only "Reloaded". Hibernate builds its metamodel and entity
  persisters once, when the SessionFactory is created, so the mapping keeps the
  old shape however well the class redefinition went. Measured on Spring Boot 3.3
  with Hibernate, on JetBrains Runtime with enhanced class redefinition, which is
  the most capable configuration this has: the class gained the field, the
  metamodel did not, the table had no column, and a value written and read back
  through a cleared persistence context came back null.

  Reclazz now names the field and says it is neither saved nor loaded, and reads
  the running persistence unit to say what to do about it, because one answer
  fits only one of the three configurations. At `ddl-auto=update` a restart is
  the whole fix and Hibernate writes the column itself. At `validate` a restart
  is the wrong move: the application refuses to start while a mapped column is
  missing, so the column has to come first. At `none`, or where the setting
  cannot be read, it says restart and add the column, which is the instruction
  that is always safe. It does not try to refresh the
  mapping: that means rebuilding the SessionFactory, which takes the persistence
  context, the open transactions and every repository proxy with it, and it would
  still leave the missing column, so on a project with `ddl-auto` at validate or
  none it would turn a working application into one that fails its next query.
  The same trade already applies on SAP Commerce, where a new items.xml attribute
  reloads the model class and prints a reminder to run Update Running System
  rather than writing to the database.

- Adding an enum value was reported as a plain success on JetBrains Runtime. The
  warning lived inside the companion engine, and that engine is switched off on
  a VM with enhanced class redefinition: the JVM accepted the redefinition,
  added the field, left it null, and the log read `Reloaded Status (61ms)` while
  `values()` returned the old set and `valueOf` still threw. The sentence now
  lives in one place that both engines use, and a removed value is reported the
  same way.

- A structural change that carried its own explanation printed the word `null`
  underneath it. Both places that print the extra advice did so without checking
  whether there was any.

### Changed

- A changed superclass no longer costs the rest of the save. The hierarchy is
  still not applied, because no JVM applies one to a loaded class, but the
  method bodies edited in the same file now are: the payload is rewritten to
  keep the superclass the JVM already has, and the `super()` call, which is the
  only place javac names the new one, is pointed back with it. An inherited call
  compiles to an invocation on the class itself, so it resolves against the
  hierarchy the class keeps.

  It refuses rather than half-applies when a body genuinely needs what it is
  losing: a call or field that only the new superclass provides, a cast to it, a
  member typed as it, or an old superclass without a matching constructor. The
  message names the method and the member that blocked it.

- A changed superclass now says why it cannot work rather than only that it
  cannot. It was measured on three VMs before the wording was written: a stock
  JDK, JetBrains Runtime, and JetBrains Runtime with enhanced class redefinition
  all reject it, because every existing object already has the old layout and
  identity. Changing the superclass and changing the interface list used to share
  one verdict, and they have different answers.

## [1.0.23] - 2026-08-17

### Added

- The release carries `LICENSE`, `NOTICE` and a new `THIRD-PARTY.md` beside the
  code, listing everything shipped inside the agent, its version, its licence
  and why it is there. Byte Buddy is Apache 2.0 and ASM is BSD 3-Clause, and
  both ask for their terms to travel with the distribution; keeping them in the
  repository served everyone except the person reviewing a downloaded zip on
  behalf of an employer.

### Fixed

- A class file built for a newer Java than the server runs is refused with an
  explanation instead of being reported as reloaded. The JVM cannot load it, and
  that rejection used to arrive as a passing warning in the middle of a reload
  that then announced success and a refreshed bean, while the application went
  on running the old code. A module left on a newer toolchain than the server is
  an ordinary mismatch, and a green log next to unchanged behaviour is the one
  failure that stops a developer from looking. The message now names both
  versions and which end to change. Found on a Spring Boot 2.7 application while
  verifying JDK 17.

## [1.0.22] - 2026-08-16

### Fixed

- The agent no longer keeps a class, or the classloader that defined it, alive
  after the application has dropped it. Three places held per-class state in a
  static map: the dispatch table (a WeakHashMap, which did nothing, because
  every value holds a call-site handle bound to the class that is its key), the
  field store's cache of the added-field array, and the reflection bridge's
  record of added members, whose forged Method objects hold their declaring
  class. All three now live on the class itself, through a ClassValue, so they
  die with it. Nothing shows in a reload loop, where the class stays loaded
  anyway; the cost lands on a discarded classloader, a redeployed web
  application being the usual one, whose entire loader was being held for the
  life of the server.

### Changed

- On SAP Commerce only the platform's own configuration files are snapshotted
  at startup, as before. Snapshotting every `.properties` file in an
  installation measured 434 files and 1.6 MB of retained strings for property
  paths that refuse them anyway. Outside SAP Commerce every file is still
  snapshotted, which is what makes a changed log level or a rebindable property
  distinguishable from the rest of an `application.properties`.

## [1.0.21] - 2026-08-16

### Added

- Spring Boot applies a changed property to the beans that read it. The values
  go into the running Environment and every `@ConfigurationProperties` bean
  whose prefix the save touched is put back through the binding post-processor,
  the same one that filled it in at startup, so a timeout or a feature flag
  takes effect on the next call. A bean bound through its constructor, a record
  being the common shape, cannot be rebound: Spring accepts the request and
  does nothing, so Reclazz names it instead of reporting it as applied, and it
  goes on the restart list. Verified on a Spring Boot 3.3 application.
- **Tools > What Still Needs a Restart?** lists what this session did that a
  restart would still change: a static field that reads null, an enum that
  gained a value, a superclass change, a Spring bean the XML reload could not
  apply, a property the platform refused, a handler method the mapping scan
  cannot see. Each is already announced as it happens, once, in a log that
  keeps moving, and an hour later there is no way back to it. The two usual
  endings are a long debugging session or a restart out of superstition, and
  both are what this tool exists to avoid. When there is nothing, it says so.
- A diagnosis for the question the log cannot answer: **Tools > Why Didn't My
  Class Reload?**, also on the editor's right-click menu. Nearly every time it
  is asked, no reload was ever attempted, and none of the reasons produce an
  error: the build did not reach the class, it is built somewhere Reclazz does
  not watch, the rebuilt bytes came out identical, the JVM has not loaded the
  class yet, or it was loaded before the agent arrived. The agent reports which
  of those it is, with the file it found, when that file was last built, and
  the outcome of the last attempt, into the reload log.
- Log levels take effect without a restart. On SAP Commerce they live in the
  property files rather than in a `log4j2.xml`, as a
  `log4j2.logger.<key>.name` and `.level` pair, and saving one now sets the
  level on the running Log4j2 context. Spring Boot's `logging.level.<logger>`
  works the same way, and a saved `logback.xml` or `log4j2.xml` is applied to
  the running context in full, appenders and patterns included. Only the
  loggers a save touched are set, so a level raised from the console is not
  pushed back by an unrelated property edit. Verified on a live SAP Commerce
  2211 server (`DEBUG` to `ERROR` and back, read from inside the JVM, with the
  untouched loggers unchanged) and on a Spring Boot application for the Logback
  path.

## [1.0.20] - 2026-08-16

### Added

- A Spring MVC endpoint added by a reload answers without a restart, on a stock
  JDK as well. The mapping scan reads the controller through reflection and a
  method the reload added is not there to be read, so Reclazz hands the scan a
  small class carrying a copy of that method, with its annotations and the
  controller's own, delegating to the implementation. Writing a new endpoint is
  the moment a reload is worth the most, and it was the one thing that still
  needed a restart. Verified on a Spring Boot application and on a live SAP
  Commerce server: add an endpoint, change its body, add a second one with a
  path variable, remove one; each takes effect on the next request, and the
  endpoints the reload did not touch keep serving.

## [1.0.19] - 2026-08-16

### Fixed

- Attaching to a running JVM can actually reload something. Classes loaded
  before the agent arrived have none of its infrastructure, and a redefinition
  cannot introduce it, so every swap failed with "attempted to change the
  schema (add/remove fields)": the entire point of attaching. Those classes are
  now left as they are and reload their method bodies, which is what attaching
  can offer.

- A Spring Boot application starts again on a JVM with native enhanced
  redefinition. The agent's bootstrap classes were installed only when its own
  companion engine was on, and that engine is switched off on such a JVM
  because the JVM does the work itself, so a rewritten template engine
  constructor called a class that was not there. An application using Thymeleaf
  failed to start at all, on the runtime this project recommends for structural
  work.
- A handler method added to a controller is mapped without a restart on a JVM
  with enhanced redefinition. The method really is on the class there, but
  nothing re-scanned the mappings, because the agent marks nothing structural
  in a mode where the JVM applies the change. Measured on JBR 25: the new
  endpoint went from 404 to serving.

## [1.0.18] - 2026-08-16

### Fixed

- A constructor change reaches newly created objects even when the same reload
  removed something. A redefinition has to hand the JVM exactly the members the
  loaded class has, and the payload was stripped of what the reload added but
  still missing what it removed, so the JVM refused all of it and the new
  constructor body went with it. Measured on a Spring Boot application: a field
  added by the reload and assigned in the constructor came back null on every
  new bean. Removed members are now handed back as stubs, which nothing calls:
  existing callers keep dispatching to the implementation they were linked to,
  as they already did.
- An added field is one field whichever way its class is spelled. The companion
  writes through the internal name and a constructor's assignment through the
  binary one, and they were separate keys, so the value was stored under one and
  read under the other.

- A call to a bean reaches its Spring proxy again. Reclazz dispatches calls to
  a renamed copy of the method so a reload can swap it, and that copy lives on
  the class being reloaded, so a receiver whose class overrides the method,
  which is exactly what a CGLIB proxy is, was walked straight past. Measured on
  a Spring Boot application: a `@Cacheable` method ran on every call with the
  agent attached and once in total without it, and an around advice never ran.
  The same applies to `@Transactional`, `@Async` and method security. The
  receiver now decides, at the first call and again after every reload.

## [1.0.17] - 2026-08-16

### Fixed

- Adding a method and calling it from an existing method of the same class
  works. The JVM will not accept a redefinition that adds a member, so an added
  method lives in the companion, and after a structural reload the original
  bodies are trampolines and the real code runs there. The call was resolved
  against the original class, which cannot have the method, and failed with a
  BootstrapMethodError. On a live SAP Commerce server, adding one helper to a
  servlet filter turned every request into an HTTP 500 while the reload was
  reported as successful.

- Spring XML reload works on files that use a namespace. Spring finds the
  handler for `context:`, `util:` and the rest by reading `META-INF/spring
  .handlers` from the classpath, and the parser was reading it through the
  agent's own classloader, which contains no Spring at all. Every file
  declaring a namespace failed to parse, which on a real project is nearly all
  of them. Measured on a live server: the same file went from
  `Unable to locate Spring NamespaceHandler` to 415 changes applied, and a bean
  added to it was resolvable in the running context.

## [1.0.16] - 2026-08-16

### Added

- The platform's own `config` directory is watched, so editing
  `config/local.properties` or a numbered file under `config/<env>/props`
  reaches the running server. Until now nothing watched the file a developer
  actually edits, and the property reloader could only ever fire on files that
  are not configuration.

### Fixed

- A saved property file is compared against its own previous content instead of
  against the running configuration, and a value still holding a `${...}`
  placeholder is never written. The configuration is not a copy of any one
  file: the platform expands placeholders as it loads, and layers files so the
  last one to define a key wins. Comparing against it made untouched lines look
  edited. On a live server, adding one line to a `config/dev/props` file
  reported nine keys applied, two of them the SSO keystore and metadata
  locations, whose working absolute paths were replaced by the literal
  characters `${HYBRIS_CONFIG_DIR}`.

### Changed

- Only the platform's own configuration files are applied to the running
  server: `local.properties`, `project.properties`, and the numbered files the
  platform keeps in a `props` directory. Everything else spelled `.properties`
  is left alone. On a mid-sized project 353 property files held 8,728 keys and
  350 of those files were message bundles for e-mails and OCC responses, so an
  e-mail subject line could end up in the configuration every component reads,
  and it took no edit to get there: checking out a branch writes the files.
- A localization file is read in a bounded way. It is streamed rather than read
  whole, and one over 8 MB is not read at all, so a stray file in a watched
  directory cannot take the heap out from under the server the agent is running
  inside.

- A localization file that is saved without its text changing no longer clears
  the caches. Clearing them is instant, but the next reader pays for the
  rebuild: measured on a 2211 server, 830ms for the platform's localizations
  and just under four seconds for ZK's labels. Saves that change nothing are
  common, because the platform's build re-copies resource files and one `ant
  build` touches every localization file in every extension. The file is now
  compared against what it held last time, which costs 0.002ms.

## [1.0.15] - 2026-08-15

### Added

- Editing a SAP Commerce localization file takes effect without a restart.
  Save an `<ext>-locales_<iso>.properties` and the type or enum name you
  changed is served on the next read, with no database write and no system
  update. Backoffice label files refresh the same way: reopen the view and the
  new text is there.

### Fixed

- Locales files are no longer mistaken for property files, which is what made
  saving one report a successful reload and change nothing on screen.

## [1.0.14] - 2026-08-15

### Added

- Editing a SAP Commerce property file applies the changed keys to the running
  server. The platform reads its property files at startup and never again, so
  an edit reached nothing; the keys whose value differs are now applied through
  the same call the HAC console uses. Only the differences are applied, and
  Reclazz notes that values consumed once at startup still need a restart.

## [1.0.13] - 2026-08-15

### Added

- Editing a Thymeleaf or Freemarker template takes effect without a restart.
  A template is data rather than code: the engine parsed it once and served
  that copy until something dropped it, which made the change that looks
  easiest to see the one that needed a restart. Engines register themselves
  from their constructor, because application code and Spring build them and
  keep them private, and a template change now clears their caches.

  Measured against both engines with caching configured the way production
  configures it: neither picked up an edited template, and both do now.
  Applications with no template engine hear nothing.

### Fixed

- A class referenced from instrumented bytecode is no longer skipped by the
  instrumentation itself. Computing stack map frames used ASM's default
  superclass resolver, which calls `Class.forName`, so transforming a class
  that contains `new Product()` loaded `Product` from inside the transform.
  The JVM does not re-enter transformers for a class loaded that way, and the
  infrastructure can only be added while a class loads, so that class could
  never be reloaded structurally afterwards.

  It failed quietly and asymmetrically, which is why it lasted: a class
  referenced from transformed bytecode lost, the same class named only in a
  string did not. JPA entities lost, because whatever builds the
  EntityManagerFactory references them, so adding a field to an entity failed
  with a JVM message about schemas that pointed nowhere near the cause. Entity
  classes now reload like any other.

  Hibernate's own mapping still describes the entity as it was at startup, so
  a field added to an entity is not persisted until a restart. That is the
  next piece of work, not this one.

- Adding a static field no longer kills the thread. The companion fell
  through to a plain `GETSTATIC` against a class whose schema does not have
  the field, on the reasoning that adding a static field was unusual. It is
  not, and the resulting `NoSuchFieldError` brought the application down
  after the reload had already reported success. Added static fields now go
  to the same store the companion already used for instance fields.

- A field added by a reload is initialised on objects created afterwards.
  Previously they came back with the default, because the loaded class kept
  the constructor compiled before the field existed, and because a write to
  an unresolvable field resolved to `MethodHandles.empty`: a call site that
  accepted the value and dropped it. The redefine payload now has the added
  members stripped, which is what makes the JVM accept it and lets the new
  constructor through, and unresolvable field access falls back to the
  companion store instead of a no-op.

  Objects that already existed keep the default. They were built before the
  field did, and no hot-reload tool can change that.

### Changed

- Two limits that used to be reported as one are now reported separately. An
  added static field reads as null or zero until a restart, because its
  initialiser lives in `<clinit>` and re-running that would reset every other
  static the class holds; that is now said out loud rather than looking like
  a null bug. Adding a value to an enum is still refused, for the same reason
  plus the ordinal-indexed structures across the application that would be
  sized for the old constant count.

## [1.0.12] - 2026-08-15

### Fixed

- Notifications can be dismissed again. A user reported one that would not
  delete and went away only after restarting the IDE. The platform starts a
  balloon's fade-out timer either immediately, when the IDE is the active
  application, or on the next activation event; a balloon posted while a
  project is still opening can fall between the two, never start its timer,
  and then never fade. While the balloon is still live its entry cannot be
  removed from the event log either, which is what made it look undeletable.
  Reclazz now waits for the IDE to be active before posting, which puts the
  platform on the branch that starts the timer straight away.

- The JDK capability message is written to the Reclazz tool window instead of
  arriving as a balloon. It says which JDK you are on and what that means for
  structural reload, which is context worth having where you are already
  looking rather than something to dismiss. A JDK that cannot hot-reload at
  all still warns.

## [1.0.11] - 2026-08-14

### Fixed

- The reload log no longer reports a failure that did not happen. Once a
  class has gained a member, the members live in a companion rather than in
  the loaded class, so the JVM refuses the constructor-body refresh with
  "attempted to add a method". That is the companion engine working as
  designed and the reload itself succeeds, but it was reported as a warning
  with the raw exception attached, on the tool window, every time you touched
  a class you had once added a method to. Genuine failures are still
  reported.

- Reconnecting to the agent says what happened rather than what was being
  attempted. It used to post "Reconnecting to agent..." and stop there, so
  anyone whose server was not running never learned that nothing had been
  found. It now names that case and points at Attach.

- The introduction no longer tells you Reclazz is switched off when it is on.
  It is shown once per installation rather than once per project, so anyone
  who had already enabled it somewhere met a notification contradicting their
  own IDE, offering a button to enable what was already enabled.

## [1.0.10] - 2026-08-14

### Fixed

- The agent no longer breaks SAP Commerce OCC. With Reclazz attached, every
  OCC response came back an empty 400, for as long as it was attached: one
  server's log carried the failure 210 times in a day, and the only known
  workaround was to comment out the `-javaagent` line.

  Reclazz writes members into the classes it transforms, an
  `__reclazz$ext` array, an `__reclazz$lookup` handle and `__reclazz$v0$...`
  copies of renamed methods, and reflection reported all of it as if the
  user had written it. SAP Commerce builds its JAXB context by walking every
  declared field of every DTO, with no filter on synthetic or static, and
  adding each field's type to the set of classes it hands to MOXy. So
  `__reclazz$lookup` put `MethodHandles$Lookup` into that set, MOXy followed
  it into JDK internals, and building the context failed. Any framework that
  walks members could hit this; OCC is simply the one that walks types
  recursively.

  Those members are now invisible to reflection, including when asked for by
  name. Members you add yourself and reload structurally are unaffected and
  still show up.

## [1.0.9] - 2026-08-14

### Fixed

- Switching Reclazz on in a project now brings up the tool window straight
  away. It used to appear only after an IDE restart, because the platform
  asks a tool window whether it belongs in a project when that project
  opens and never asks again. The status bar item had the same problem and
  is fixed by the same change; the two are now one decision rather than
  two that can drift apart.

## [1.0.8] - 2026-08-14

### Changed

- ImpEx auto-import refuses a file containing a `REMOVE` header instead of
  running it. Auto-import executes against your live database the moment
  the file is saved, with no confirmation step and nothing that undoes it,
  and saving a file is not the same act as asking for rows to be deleted.
  The refusal names the line so you can go and look at it. Set
  `impexAllowRemove=true` on the agent if deleting is what you meant.

  Insert and update files, which is what the edit-and-see-it loop is
  actually for, are unaffected.

- The status bar item appears only in projects where Reclazz is switched
  on, matching the tool window, which already scoped itself that way. It
  used to occupy the status bar of every project you opened. Ticking or
  unticking the setting now takes effect immediately rather than at the
  next restart.

### Fixed

- Clicking the status bar item opens the Reclazz tool window. It
  previously ignored clicks, so the one part of the plugin that is always
  on screen could report "Not connected" and offer no way to act on it.

## [1.0.7] - 2026-08-14

### Fixed

- Updating the plugin now updates the agent your SAP Commerce server
  loads. The server starts outside the IDE and reads a staged copy of the
  agent from your home directory, and that copy was only ever written
  during agent installation. So the plugin could report one version while
  the server's console printed the one it was first installed with, for
  as long as the installation lasted, with nothing anywhere saying they
  disagreed.

  The staged copy is refreshed when a project opens, and only when one is
  already there. Because a running server has the old agent in memory
  until it restarts, Reclazz says so rather than leaving you to wonder
  why a fix did not arrive.

## [1.0.6] - 2026-08-14

### Changed

- The Marketplace description leads with SAP Commerce. Reclazz competes
  with a free, bundled tool on plain Spring, and with nothing at all on
  Hybris, where a restart costs minutes and an items.xml change costs a
  rebuild. The listing described the second case seventh, in one line.
  Nothing about the plugin changed.

## [1.0.5] - 2026-08-13

### Fixed

- Changing an annotation now takes effect without a restart on any JDK
  17+, where it previously required JetBrains Runtime or DCEVM. Editing
  a `@RequestMapping` value moves the endpoint, and the old path stops
  responding.

  This was never a JVM limitation, which is what the earlier releases
  documented. A stock JVM accepts an annotation change and reflection
  reports it. Three things stood in the way, each hiding the next: the
  structural diff ignored annotations, so no framework was told anything
  had changed; three reflective lookups in the MVC reloader were wrong,
  so a re-scan could never run; and Spring caches its reflection per
  class, so once the re-scan did run it faithfully re-registered the
  methods it had parsed at startup. Those caches are cleared now.

- A failed MVC re-scan says so. Every one of the faults above was
  silent, which is why an annotation change looked like it was being
  ignored rather than like something was broken.

## [1.0.4] - 2026-08-13

### Changed

- Reclazz now installs on IntelliJ IDEA 2023.3 and later, down from
  2024.1. Nothing in the code required the higher floor; 2023.3 is the
  oldest platform the build tooling itself supports. It matters for SAP
  Commerce work in particular, where the IDE version is often set by
  corporate policy rather than by the developer.
- The plugin is now compiled against 2023.3 rather than 2024.1, so an
  API that only exists in a newer IDE cannot slip in unnoticed.

## [1.0.3] - 2026-08-12

### Changed

- The contact address on the Marketplace listing is now
  `onur@onurkat.com`, matching the one `SECURITY.md` gives for
  vulnerability reports. The two used to differ, so the two places
  people look for a way to reach the maintainer gave two answers.

## [1.0.2] - 2026-08-12

### Fixed

- The introduction shown after installing no longer opens as a dialog
  while the IDE is starting. A modal dialog on the startup path holds the
  event thread until someone clicks it, so the IDE was unusable until
  then. Marketplace automated review hit exactly that and timed out after
  ten minutes, and its second failure, about a missing trial widget, was
  the same stuck IDE rather than a separate fault.

  Reclazz now introduces itself with a sticky notification carrying the
  same two choices. The full introduction is still one click away, and it
  is a dialog again once you ask for it.

## [1.0.1] - 2026-08-12

Marketplace review fixes. No change to what the plugin does.

### Fixed

- Looks the plugin up through the public `PluginManager` API rather than
  an internal one. Marketplace review rejects the internal call; the
  public entry point returns the same descriptor, so behaviour is
  identical.
- The agent's thin and shaded jars were written to the same filename and
  overwrote each other, so the packaged agent was whichever task ran
  last. Released builds carried the shaded jar, but the thin one is
  missing the dependencies the agent loads at startup and would have
  failed on launch. The two are named apart now.

## [1.0.0] - 2026-08-10

First public release.

### Hot reload

- Redefines classes in a running JVM through the Instrumentation API,
  preserving application state.
- Adding and removing methods and fields works on any JDK 17+, through a
  companion-class engine (hidden nestmates plus invokedynamic
  rewriting). JetBrains Runtime and DCEVM additionally make the new
  members visible to reflection and to caches built at startup.
- Compiles changed sources in-process when asked to, batching a
  save-all into one compiler invocation per module.

### Spring

Bean refresh, MVC mapping re-scan, cache eviction, `@Scheduled`
re-registration, `@EventListener` refresh, AOP proxy cache clearing,
`@Async` re-processing, Spring Data repository refresh and Spring
Security change notification. Every live application context is covered,
not only the root one, and references still holding a replaced singleton
are re-pointed at the new instance.

### SAP Commerce

Extension-aware watching, interceptor reload, ImpEx auto-import
(opt-in), and regeneration for `*-items.xml` and `*-beans.xml`. The
agent is installed through the platform's documented append properties,
so it survives `ant clean all` rather than being wiped by it, and the
install verifies that it changed nothing but the agent.

### IntelliJ IDEA plugin

Ships switched off and asks once before enabling, since enabling means
putting an agent into the JVM that runs your code. Injects the agent
into run configurations, configures JVM flags for the detected JDK,
attaches to an already-running server, and reports reloads in a tool
window and status widget.

### Known limitations

- Superclass and interface changes require a restart. No tool can work
  around this.
- On a standard JDK, new members are reachable from code that calls them
  directly, but not from reflection on the original class or from caches
  built at startup, until a restart.
- Annotations can only be changed under enhanced redefinition (JetBrains
  Runtime or DCEVM).
- Attach mode cannot apply structural changes to classes that were
  already loaded, and does not yet discover Spring Boot embedded-Tomcat
  contexts.
- Windows is untested.
