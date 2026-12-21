# Reclazz MCP server

The [MCP](https://modelcontextprotocol.io) server connects to the Java agent's loopback status socket.
Use `reclazz_status`, `reclazz_doctor`, `reclazz_pending` and `reclazz_diagnose` to inspect the running agent.
The verification tools check class bytes. The event and wait tools observe reloads. Resources are read-only.

Four tools can act on the running agent. `reclazz_scan` asks the watcher to scan now.
`reclazz_build` signals build start, success or failure so the agent can hold or release pending changes.
`reclazz_reload_control` can report the current state, pause automatic reloads or resume them.
`reclazz_webapp_reload` lists applications when called without a path and reloads the selected application when given a path.

It lives in `:mcp-server`, not the Java agent jar, because the Java agent's own tests
forbid the shipped jar from opening a client socket.

The [client acceptance matrix](client-matrix.md) records independent SDK,
real build-tool and OS coverage, with runnable tests and explicit untested lanes.

For the developer workflow, read
[MCP for AI assistants: close the loop](mcp-for-coding-agents.md): each benefit
has a recorded example and a limit, from target discovery to byte receipts.

## Connect from IntelliJ

In **Settings | Tools | Reclazz**, choose **Connect AI assistant**. The plugin includes
its matching MCP jar; no separate download is needed. Select Claude Code, Cursor,
VS Code or Codex, preview the target file and the Reclazz entry, then choose **Connect**
to confirm. Existing files get a timestamped, uniquely named backup next to the original; the saved message shows its location. A file
changed after preview, invalid syntax or an ambiguous entry must be corrected before
registration. Other server entries and comments are preserved.

Project scope is the default and accepts only this IDE project or a directory inside it.
Symlinked config files and parent directories are refused. Cursor and Codex offer an explicit global choice;
review the previous project target before replacing a global Reclazz entry. Codex
project configuration requires a trusted project. VS Code setup uses its deprecated
editor-managed `servers` format, not Copilot-native configuration. Reconnect the client
and complete any client-side approval/trust prompt.

**Copy command / config** provides manual setup when optional JSON or TOML support
is unavailable. Its first click previews the setup without writing; **Create and copy**
explicitly confirms launcher/fallback publication and remembers the copied version.
Preview alone never creates or refreshes the MCP cache. Codex project scope copies TOML, while a global selection can copy
`codex mcp add`. The MCP launchers live under
`~/.reclazz/mcp/<version>-<digest>/`; the digest covers the MCP jar and both exact
launcher templates, so another launcher generation gets its own directory. Client
entries keep their version. Java selection
is `RECLAZZ_JAVA`, `JAVA_HOME`, PATH, then the IDE Java fallback refreshed at staging.
An invalid explicit Java choice reports an error. Java must be 17+; a running application
still needs its Java agent. Old unreferenced versions can be previewed and removed through
an explicit Settings action; the running plugin version, newest three version numbers,
known client references and copied setups are kept. Copied setups stay protected even
before paste. Cleanup cannot discover manually created, unregistered client configs;
check those before confirming deletion.

### Disconnect an assistant

In the same dialog, select the assistant and scope, then choose **Disconnect**. The first
click previews the config without the `reclazz` entry; **Remove entry** saves it with a
backup next to the original. Only the Reclazz entry is removed: other servers and comments
stay. The setup wizard offers **Disconnect** when this project's own config has the entry and
removes it from that file only; a global Cursor or Codex entry may belong to another
project, so remove it here, after its preview. Restart or reconnect the assistant
afterwards. Claude Code's `claude mcp remove reclazz` also works; `codex mcp remove reclazz`
edits only the global Codex config. Uninstalling the plugin does not edit assistant configs.

Windows automatic setup refuses paths containing `&`, `%`, `^`, `!`, quotes or line
separators because batch invocations reparse arguments. Copy also refuses dollar signs
and backticks, whose meaning differs between PowerShell and cmd. Use a safe project
and launcher directory for automatic setup. The UTF-8 IDE Java fallback is read under
a temporary UTF-8 code page; the previous code page is restored before Java starts.

## Running it

The server requires Java 17 or newer and speaks JSON-RPC over stdio. It is a
standalone jar containing its runtime dependencies; it does not need IntelliJ,
Gradle or a separately installed Gson at runtime.

### Build and install locally

From a source checkout, build matching Java agent and MCP jars and test the MCP package:

```sh
./gradlew :agent:shadowJar :mcp-server:test :mcp-server:mcpRelease
version=$(sed -n 's/^pluginVersion=//p' gradle.properties)
install_dir="$HOME/.local/share/reclazz/$version"
mkdir -p "$install_dir"
cp "mcp-server/build/distributions/mcp/reclazz-mcp-$version.jar" \
   "mcp-server/build/distributions/mcp/reclazz-mcp-$version.jar.sha256" "$install_dir/"
(cd "$install_dir" && shasum -a 256 -c "reclazz-mcp-$version.jar.sha256")
```

These are macOS/Linux shell commands; Linux can use `sha256sum -c` in place of
`shasum -a 256 -c`. On Windows copy the same two files to a permanent directory
and compare the SHA-256 from [Get-FileHash](https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.utility/get-filehash?view=powershell-5.1)
with the first field of the sidecar (ignoring hex letter case). The sidecar names only the jar, so relocation is supported.
Stop on a checksum mismatch. This stages/installs local files; it does not publish.

### Release assets

GitHub releases carry `reclazz-mcp-X.Y.Z.jar` and
`reclazz-mcp-X.Y.Z.jar.sha256` next to the matching Java agent jar. Older releases
were not changed retroactively. When a release contains these assets, download both from that same
tag, put them together in a permanent directory and verify the checksum as above.
Use matching Java agent and MCP builds for BUILD/VERIFY support. A checksum detects
file corruption; it is not a signature or proof of publisher identity.

### Configure a stdio client

For clients using an `mcpServers` JSON configuration, merge this entry into their
existing configuration. Replace the example paths and `X.Y.Z`; use the absolute
path to your Java 17+ executable if the client cannot find `java` on its PATH:

```json
{
  "mcpServers": {
    "reclazz": {
      "command": "/absolute/path/to/java",
      "args": ["-jar", "/absolute/path/to/reclazz-mcp-X.Y.Z.jar",
               "--project-dir", "/absolute/path/to/project"]
    }
  }
}
```

Keep each argument separate, even for paths with spaces. Do not include shell
quotes inside the JSON strings. On Windows use escaped backslashes or forward
slashes (for example `C:/Tools/Reclazz/reclazz-mcp-X.Y.Z.jar`). Client-specific
configuration file locations vary; this entry does not modify them automatically.
Clients with another configuration format need the same executable and arguments.
Restart/reconnect the MCP client after changing the entry.

The application must separately run with the Reclazz Java agent attached. The
`--project-dir` option makes startup independent of the client's working
directory. Discovery checks that directory's `.reclazz/agent.port` and
`.idea/reclazz/agent.port`, in that order. If neither exists, it checks fixed SAP Commerce
homes: the base, `hybris`, `core-customize/hybris`, `core-customize`, `commerce-suite`,
and `ccv2/hybris`. A home needs `bin/platform/build.xml` and `.reclazz/agent.port`,
with canonical paths inside the selected project. There is no recursive or upward scan;
multiple eligible files require an explicit choice. For a custom port file, also add
`"--port-file", "relative/or/absolute/agent.port"` to the argument array.
The port file may be absent at startup; the application can create it later.
An absent, unreadable, malformed or unreachable explicit target never causes
fallback to a different file or project.

### Claude Code

From the project whose application will run with Reclazz, register the packaged
server with [Claude Code's project scope](https://code.claude.com/docs/en/mcp):

```sh
claude mcp add --scope project --transport stdio reclazz -- \
  "/absolute/path/to/java" -jar "/absolute/path/to/reclazz-mcp-X.Y.Z.jar" \
  --project-dir "/absolute/path/to/project"
```

Replace all three paths first. This creates or updates the project's
`.mcp.json`. Inspect the existing file before merging an entry named `reclazz`;
do not overwrite other servers. The default `local` scope and the `user` scope
instead store entries in `~/.claude.json`. Project scope is not an installation
of the Java agent; start the application separately.

Reconnect Claude Code and approve the project MCP server if the client asks.
Use `/mcp` to inspect the connection, then ask it to call `reclazz_status` with
`{}` using only this server. For an isolated print-mode check, the installed
CLI also supports `--mcp-config /path/to/mcp.json --strict-mcp-config`; see the
[CLI reference](https://code.claude.com/docs/en/cli-reference). A configured
server or a model's description of it is not proof that the call ran.

### Codex

Merge this table into `~/.codex/config.toml`, preserving existing tables. Codex
uses [TOML MCP configuration](https://developers.openai.com/codex/mcp), so the
JSON `mcpServers` wrapper above is not a Codex configuration entry:

```toml
[mcp_servers.reclazz]
command = "/absolute/path/to/java"
args = ["-jar", "/absolute/path/to/reclazz-mcp-X.Y.Z.jar", "--project-dir", "/absolute/path/to/project"]
```

Replace the executable, jar and project paths. Keep each argument as one TOML
string, including paths with spaces. Do not add a second table with the same
name. This local stdio server needs no API key, HTTP URL or MCP OAuth login.
The Codex client can separately require its own provider authentication.

Restart/reconnect Codex, inspect `/mcp`, and request one `reclazz_status` call
with `{}`. `codex mcp list` lists configuration; it does not prove tool
discovery or execution. A temporary CLI verification can use explicit `-c`
overrides and `exec --ignore-user-config` where the installed version supports
them, without editing the user's persistent config. The matrix identifies
which route was actually exercised.

### Cursor

Create or merge the `reclazz` entry in the project's `.cursor/mcp.json`:

```json
{
  "mcpServers": {
    "reclazz": {
      "type": "stdio",
      "command": "/absolute/path/to/java",
      "args": ["-jar", "/absolute/path/to/reclazz-mcp-X.Y.Z.jar",
               "--project-dir", "/absolute/path/to/project"]
    }
  }
}
```

[Cursor's MCP guide](https://cursor.com/docs/mcp) also documents
`~/.cursor/mcp.json` for global configuration. Use the project file when this
server should target only that project. Reconnect the server in Cursor's MCP
settings, inspect its available tools and ask Cursor's Agent to call `reclazz_status`
with `{}`. Do not count a registered entry as a completed call.

The separate Cursor Agent CLI has its own installation. If it is already
installed, its documented `agent mcp list-tools reclazz` command lists tools;
see [Cursor CLI MCP](https://cursor.com/docs/cli/mcp). A desktop installation
alone does not establish that CLI's availability. Some Cursor launchers
automatically install or update it when `cursor agent` is invoked. Inspect
availability before invoking that route during a no-install check.

### Check the connection and target

The current server exposes twelve tools, including `reclazz_await_reload`,
`reclazz_events` and `reclazz_webapp_reload`. Compare the client's discovered tools with the table below.
Then inspect the actual `reclazz_status` tool result, rather than the model's
paraphrase. With a running, healthy target expect `attached:true` and health
data. `attached:false` is an explicit diagnostic result, not a successful
attachment. Even `attached:true` does not prove a reload or changed application
behavior; use DOCTOR, exact-byte verification and an application check for that.

If the client cannot start the server, check the absolute Java executable,
Java version, readable packaged jar and its checksum. If it starts but cannot
reach the application, check the selected project, the application's actual
port file, and whether its launch directory satisfies the project check below.
Client permission denial, missing provider authentication and an unreachable
provider are separate from a server or target failure. Preserve the error and
do not report an unexecuted tool call as verified. The
[client matrix](client-matrix.md) records observed versions and unverified lanes.

### Target selection and overrides

Startup accepts only `--project-dir PATH`, `--port-file PATH`, or `--help`.
Unknown/duplicate options and missing/blank/invalid values fail before stdio
starts (exit2, stderr only). The selected project must be an existing directory.
Help writes usage to stderr and exits0. There is no shared configuration file,
process search, parent-directory search or machine-global default.

Relative startup project paths resolve from the MCP process's startup directory.
A relative startup port file resolves from the selected project, or that startup
directory when no project is selected. Each server keeps its own defaults.
Per-tool selection works as follows:

- `projectDir` overrides the project for that call; relative values resolve from
  the startup project/directory. It resets the startup port-file default, so
  project-only overrides discover the new project's own files.
- Per-call `port`, then `portFile`, then `hybrisHome` take precedence over the
  startup port file. Relative `portFile`/`hybrisHome` paths use the effective
  project directory. An explicit `hybrisHome` uses only its `.reclazz/agent.port`;
  absence does not fall back to the project/client directory.
- Overrides affect only that call. Invalid input does not retry against defaults.
  A call selecting another project's port must also select its `projectDir`
  when a startup project is configured.

An **explicit project** opts into a launch-directory check: on the same Java agent
connection, before the requested command, MCP requires a valid correlated
DOCTOR result whose canonical absolute `workingDirectory` equals or is below
that project. Missing/unsupported/malformed evidence, a relative working
directory or another project's directory fails closed. This also applies to
status and batch verification. It prevents a stale port pointing to a Java agent
launched outside the selected tree from receiving BUILD/SCAN/reload commands.

Working directory is not proof of repository root, watched-output coverage or
which of two JVMs launched in the same project is intended. Inspect DOCTOR PID,
session and watch evidence for those distinctions. If the application launches
outside its project tree, use explicit `--port-file` alone (or per-call `portFile`)
without project selection; this selects an endpoint but does **not** validate its
project. No-argument startup retains discovery within the startup working
directory and has no project check. Old Java agents without DOCTOR cannot satisfy an
explicit project check; use matching Java agent and MCP builds.

### Smoke check without an attached application

Set `MCP_JAR` to the absolute installed jar path and run in a macOS/Linux shell:

```sh
printf '%s\n' \
  '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05"}}' \
  '{"jsonrpc":"2.0","method":"notifications/initialized"}' \
  '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' \
  | java -jar "$MCP_JAR"
```

Expect two JSON response lines: initialization reports `reclazz-mcp` and the
jar's version; the tools list contains the twelve tools below. The notification
has no response. EOF closes the server. If Java cannot open the jar, check the
absolute path; if it cannot load its classes, use the packaged jar from
`build/distributions/mcp`, not the plain development jar. A missing attached
application is a separate condition: `reclazz_status` reports `attached:false`.

## Tools

| Tool | What it does |
|---|---|
| `reclazz_doctor` | Read correlated target JVM, session, live watch registration and capability evidence, with next checks |
| `reclazz_status` | Whether the Java agent is attached and how it is doing (reloads, failures, latency, watched directories), as JSON |
| `reclazz_build` | Signal `started`, `ok` or `failed`; waits for the Java agent to acknowledge the signal, and returns a tool error if unconfirmed |
| `reclazz_verify_batch` | Read 1 to 32 unique class/hash pairs on one connection within a total timeout; cancellable through stdio |
| `reclazz_verify` | Structured exact-byte reload receipt; requires `className` and lower-case `sha256`; only `status:applied` is success |
| `reclazz_scan` | Wait for a correlated scan/enqueue receipt from the Java agent; reload completion remains separate |
| `reclazz_pending` | Restart-required changes plus manual-pause and pending counts |
| `reclazz_reload_control` | Pause/resume automatic reload admission or inspect its state; never releases BUILD holds |
| `reclazz_webapp_reload` | Reload one web application (for example a SAP Commerce storefront) instead of restarting the server; without `path`, list them |
| `reclazz_diagnose` | Why a given class did or did not reload last time (requires `className`) |
| `reclazz_await_reload` | Checkpoint received events before saving, then wait for an exact-owner event and same-session byte receipt; reports errors, holds and bounded timeouts |
| `reclazz_events` | List bounded received-event pages from that checkpoint with exact filters; observations never confirm a reload |

Each tool accepts optional `projectDir`, `portFile`, `port` and `hybrisHome` arguments to
locate the Java agent; `reclazz_diagnose` also requires `className`.

## Tool execution errors

`reclazz_scan`, `reclazz_pending` and `reclazz_diagnose` return `isError:true`
with a text explanation when the Java agent cannot be reached or its handshake is
invalid. Before sending a command, the client requires a JSON `CONNECTED` event
with a numeric status-socket `version` matching the port file (2 for an
authenticated port file since 1.12.0, 1 for a legacy one) and a nonblank string
`agent` release.
Malformed or unsupported handshakes do not terminate the MCP stdio session.

Pending/diagnose also return a tool error if the connection fails, a diagnostic
response is malformed, or no `INFO` answer arrives before disconnect/timeout.
Silence does not mean nothing needs a restart or no diagnosis exists. An explicit
empty-ledger answer from the Java agent remains a successful result. Invalid tool
arguments still return a JSON-RPC error rather than a tool execution result.

`reclazz_status` remains an attachment diagnostic: `attached:false` is a
successful observation. If the handshake succeeds but health cannot be read,
it reports `attached:true` with a `reason` describing the missing health data.

`reclazz_scan` waits for a token/session-matched SCAN_RESULT and returns
`queued` once the file events reached the Java agent, or `unavailable`
otherwise (see [Scan completion support](#scan-completion-support)). Reload
completion is still unconfirmed. Use `reclazz_verify` for exact-byte reload evidence.
The legacy pending/diagnose `INFO` stream is broadcast and has no request ID or
end marker. Collected lines are diagnostic observations, not proof that the
entire response was received or that every line belongs to this request.

## Protocol version negotiation

The server supports `2025-06-18` and `2024-11-05`. Send a nonblank string
`params.protocolVersion` with `initialize`; a missing, blank or non-string version
returns JSON-RPC `-32602`. Either supported requested version is returned unchanged.
Any other nonblank version receives `2025-06-18` as the supported alternative;
the server does not echo arbitrary versions. The selected version belongs to that
stdio session. An invalid initialization request does not change it.

Following the [MCP version negotiation rule](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle#version-negotiation),
a client that supports the returned version sends `notifications/initialized`
and continues. A client that cannot support it should disconnect. This server
advertises `tools:{}`, `resources:{}` and `prompts:{}` in both supported
versions. Existing tool definitions and negotiated result formats are unchanged.
Resource subscriptions and list-change notifications are not advertised. HTTP
transport, sampling and elicitation are not implemented. Full initialization-order
enforcement is not added here;
for compatibility, direct calls before initialization retain the legacy format.

## Structured tool contracts

Sessions negotiating `2025-06-18` receive `outputSchema` and `annotations` from
`tools/list`. Every tool execution result, including `isError:true`, has a JSON
object in `structuredContent` and the identical serialized JSON in its text
content block. Invalid requests/arguments remain JSON-RPC errors without a tool
result. Explicit `2024-11-05` sessions retain the existing text results and omit
these newer fields.

| Tool | Structured result |
|---|---|
| `reclazz_doctor` | `status:observed` with JVM/watch/capability evidence, or `unavailable`; separate `clientWorkingDirectory`, `nextActions`, `reloadConfirmed:false` |
| `reclazz_reload_control` | `status:acknowledged` with `action`, `paused`, pending counts and `buildHold`, or `unavailable`; `reloadConfirmed:false` |
| `reclazz_webapp_reload` | `status` `ok`, `failed`, `unknown`, `busy`, `refused` or `unavailable`, with `path`, `state`, `millis`, `cleared`, `sessionsEnded`, `detail`; a list answers `contexts` |
| `reclazz_status` | Existing `attached`, optional `agent`, `protocol`, `port`, `health`, `reason` fields |
| `reclazz_scan` | `status:queued` or `unavailable`, `enqueued` on success, `requestId`, `sessionId`, `detail`, `reloadConfirmed:false` |
| `reclazz_build` | `status:acknowledged` or `unavailable`, requested `state` and `owner`, `detail`, `reloadConfirmed:false` |
| `reclazz_pending` | `status:observed` or `unavailable`, `lines`, `detail`, `complete:false` |
| `reclazz_diagnose` | Same diagnostic fields plus requested `className` |
| `reclazz_verify_batch` | `status:applied`, `incomplete` or `unavailable`; ordered `results`, `requestedCount`, `sessionId`, `allApplied`, `atomic:false`, `reloadConfirmed:false` |
| `reclazz_verify` | Existing correlated receipt fields; `status:applied` alone is success, or the existing `unavailable` failure object |
| `reclazz_await_reload` | `ready`, `applied`, `compile_error`, `refused`, `restart_required`, `held`, `timeout` or `unavailable`; explicit received-event correlation limits and a byte receipt for `applied` |
| `reclazz_events` | `observed` with ordered event pages, `nextCursor`, `snapshotHead` and `hasMore`, or `unavailable`; always `reloadConfirmed:false` |

`queued` confirms a scan receipt, `acknowledged` confirms the BUILD signal, and
`observed` describes collected diagnostic lines. None proves reload completion.
The diagnostic `complete:false` reflects the lack of a response end marker in
the broadcast stream. VERIFY preserves its exact-byte checks, and application
behavior still needs its own test.

Status, doctor, pending, diagnose, verify, verify-batch, await-reload and events advertise `readOnlyHint:true` and
`openWorldHint:false`. Scan, build, reload-control and webapp-reload advertise `readOnlyHint:false`,
`destructiveHint:true`, `idempotentHint:false` and `openWorldHint:true`: live
reload can replace behavior and invoke application callbacks with external
effects. These conservative hints are metadata, not permission or safety proof.

The schemas use JSON Schema 2020-12. The contract tests export real responses to
`mcp-server/build/tool-contract-fixtures`. An independent check can be run with
an existing Python `jsonschema` 4.x installation after the tests:

```sh
./gradlew :mcp-server:test --rerun
python3 mcp-server/src/test/python/check_tool_contracts.py
```

The Python checker validates the schemas, successful and failed results, and
rejects deliberate missing fields, wrong types, invalid statuses and invented
completion flags. It is an optional development check, not a runtime dependency.

## Read-only resources

Clients can use `resources/list` to discover two fixed resources and
`resources/templates/list` to discover one parameterized event resource:

| Name | URI or URI template | Data |
|---|---|---|
| `status` | `reclazz://status` | Same JSON as `reclazz_status`, including `attached:false` and any diagnostic reason |
| `pending` | `reclazz://pending` | Same JSON as `reclazz_pending`, including `status`, `lines`, `detail` and `complete:false` |
| `events` | `reclazz://events/{session}/{subscription}?since={since}{&limit}` | Same bounded received-event page as `reclazz_events`, including unavailable reasons and non-proof flags |

All three use `application/json`. A `resources/read` result has one `contents`
entry with `uri`, `mimeType` and JSON serialized in `text`. Parse that text to
obtain the data object. A resource result has neither a tool `isError` flag nor
`structuredContent`. A successful JSON-RPC read can therefore contain
`attached:false` or `status:"unavailable"`; inspect the data before proceeding.

For example, these `resources/read` parameters were used in recorded packaged
SDK acceptance:

```json
{
  "uri": "reclazz://status"
}
```

Decoded `contents[0].text`, showing only the recorded attachment fields:

```json
{
  "attached": true,
  "agent": "1.5.0",
  "protocol": 1
}
```

The `protocol` field reports the agent status socket version. Authenticated connections use 2 and legacy connections use 1; this 1.5.0 recording predates authentication. The complete result also contains the target port and health observations.
This excerpt is not an application-behavior or reload receipt.

### Event resource selectors

First obtain a `reclazz_await_reload` checkpoint with `status:"ready"` on this
MCP server's startup target. Substitute its exact session, subscription and
cursor into the template. For example, this is a parameter template, not a
literal live identity:

```json
{
  "uri": "reclazz://events/SESSION/SUBSCRIPTION?since=0&limit=50"
}
```

Use the returned checkpoint cursor instead of `0` when it differs. Each session
and subscription segment accepts 1 to 64 ASCII letters, digits, `_` or `-`.
`since` is required: a nonnegative decimal cursor without leading zeros,
fitting a Java `long`. `limit` is optional, defaults to 50 and accepts 1 to 100
without leading zeros. Query order can vary. The URI is limited to 4,096 Java
characters; percent escapes, controls, fragments, userinfo, ports, extra path
segments and duplicate, unknown or empty query values are rejected.

Resource reads always use the server's startup target and the same existing
checkpoint history as the tools. A URI cannot override `projectDir`, `port`,
`portFile`, `hybrisHome` or a file path. Project evidence is checked as for the
corresponding tool. No resource URI is fetched as a filesystem or network URL.
A read does not create a checkpoint or reconnect a stale subscription. A
checkpoint made with a different tool target override is not silently retargeted.

Use `nextCursor` to continue through the shared history. Stale identities,
future or evicted cursors, target mismatch and transport failures retain the
existing unavailable event-page result; they do not become healthy empty pages.
The default event-read deadline is 5,000 ms. Filters and a custom timeout remain
available through `reclazz_events`, not the resource URI. Events still confirm
neither applied bytes, source paths/revisions nor application behavior.

Both discovery methods return one bounded page without `nextCursor`; a
continuation `cursor` is rejected. Listing them does not contact the Java agent.
Event resource reads use the existing cancellable observation worker. Ping and
pure tool/resource/prompt metadata remain responsive during that work; other
execution receives busy rather than being queued. Status and pending retain
their existing bounded synchronous socket behavior.

## Verification prompt

`prompts/list` advertises one prompt, `verify_my_last_change`. Retrieve it using
`prompts/get` with these parameters:

```json
{
  "name": "verify_my_last_change"
}
```

The result contains a description and one fixed `user` message with text
content. No arguments are accepted; an absent or empty `arguments` object is
valid. Listing or retrieving the prompt performs no Java agent query, build, edit,
model call or application action, and grants no additional permission.

The prompt guides the AI assistant through doctor identity checks, a checkpoint before
a new authorized edit, the real external BUILD lifecycle where applicable,
awaiting an exact-owner reload, exact-byte verification and the application's
own HTTP/UI/database check. A previously saved edit cannot gain retroactive
checkpoint or source-revision proof. BUILD `ok` is sent with the same owner only
after the complete build succeeds, never just to clear a hold. Automatic Java agent
compilation remains a separate path. Failed, held, refused, restart-required or
unavailable results must be reported instead of an automatic resume or restart.

### Resource and prompt errors

| Case | JSON-RPC result |
|---|---|
| Missing/wrongly typed parameters, malformed selectors, unknown fields, invalid prompt name or nonempty prompt arguments | `-32602` |
| Well-formed unknown resource URI, such as `reclazz://unknown` | `-32002` |
| Unexpected internal context-request failure | `-32603` |
| Another execution while the observation worker is active | `-32000` |
| Unsupported subscription or completion method | `-32601` |

New resource/prompt methods accept optional object `_meta` without interpreting
it as a selector. No-ID notifications remain silent. A known resource with
unavailable runtime evidence returns its diagnostic JSON, not an invented
success or a resource-not-found error.

### Recorded client coverage

Historical verification on **2026-11-10**, with matching locally built Java agent and MCP 1.5.0:

| Client/check | Observed | Explicit limit |
|---|---|---|
| Official TypeScript SDK 1.30.0, packaged real JVM | Two resources, one template, prompt list/get; status, pending, observed and unavailable event reads | Separate consumer acceptance, not an installed AI-client UI result |
| Claude Code 2.1.321, constrained print run against temporary Spring sample | Actual `resources/list` with both resources and `prompts/list` with the verification prompt | `resources/templates/list`, `resources/read` and `prompts/get` were not requested with built-in tools disabled; no read/UI claim |
| Independent protocol client against clean SAP Commerce | Two resources, one template, status/pending read, prompt list/get and expected URI errors | Protocol acceptance, not Claude Code or a new SAP Commerce operation receipt |

The client decides how resources/prompts appear. The earlier Codex/Claude
eleven-tool acceptance and documented Cursor setup do not establish these new
client lanes; see the [dated client matrix](client-matrix.md#installed-coding-clients).

Executable contracts: [resource tests](../mcp-server/src/test/java/com/onurkat/reclazz/mcp/McpResourcesTest.java),
[prompt tests](../mcp-server/src/test/java/com/onurkat/reclazz/mcp/McpPromptsTest.java)
and the [packaged SDK acceptance](../mcp-server/src/test/client/acceptance.test.mjs).
After `:mcp-server:test`, the optional independent JSON Schema check uses the
same existing tool output schemas against actual resource data:

```sh
python3 mcp-server/src/test/python/check_resource_contracts.py
```

## Input validation

Each stdio line carries one JSON-RPC 2.0 object. Requests have a string method,
a string or integer ID (not null), and optional object params. Notifications
have no ID and receive no response. Batch arrays are not supported by this server.
Malformed JSON returns `-32700`, invalid request envelopes return `-32600`, and
invalid method/tool parameters return `-32602`. When an ID cannot be determined,
the error has `id:null`. The process continues reading subsequent lines.

Frames are limited to 65,536 Java characters, excluding the newline; an oversized
line is drained and rejected before the next line is read. String arguments are limited to 4,096 Java characters and cannot contain control characters.
For `port`, `timeoutMs`, `limit`, `afterCursor` and `sinceCursor`, pass a JSON integer or a string of decimal digits. Returned cursors are decimal strings, so clients can preserve their exact values.
`className` for diagnose/verify must be a binary Java name of at most 256
characters (Unicode identifiers and `$` inner classes are supported).
`timeoutMs` ranges from 1 to 60,000, with defaults of 5,000 for build,
verify, doctor, reload_control, webapp_reload, verify_batch, await_reload and events, and 2,000 for status, scan,
pending and diagnose. A `reclazz_webapp_reload` call with `path` waits up to
130 s for its answer, independent of `timeoutMs`. Paths with spaces are supported.
Invalid numeric ports produce tool errors for scan/pending/diagnose; status
reports them as `attached:false`.

Diagnose rejects invalid names before connecting. The socket writer additionally
rejects commands containing control characters or exceeding 512 Java characters,
so a supplied name cannot insert a second line command.

## What it does not do

It opens one connection, to `127.0.0.1`, to the Java agent already running on this
machine. It sends no telemetry and reaches nothing off the machine, the same
promise the Java agent itself keeps.

## Protecting terminal builds

Build the current Java agent and MCP jars together from this source tree:
`./gradlew :agent:shadowJar :mcp-server:shadowJar`. This receipt protocol is new;
it is not a promise that an older published Java agent supports it. Attach the built
Java agent to your development app and use the resulting MCP jar as `MCP_JAR` below.
From the consuming project's directory, wrap the whole compile command:

```sh
java -cp "$MCP_JAR" com.onurkat.reclazz.mcp.BuildMain \
  --port-file .reclazz/agent.port -- ./gradlew classes

java -cp "$MCP_JAR" com.onurkat.reclazz.mcp.BuildMain \
  --port-file .reclazz/agent.port -- mvn compile
```

A numeric `--port N` alone selects a legacy protocol 1 agent. An updated agent requires its private `--port-file`. With neither option, the
usual port files are located in the current directory. `--timeout-ms N` changes
the receipt timeout (default 5000; range 1 to 60000). Command arguments after `--`
are passed directly, without a shell. Quote paths containing spaces. On Windows,
use your command interpreter explicitly for `.bat`/`.cmd` build launchers.

The wrapper generates a unique owner token and prints it to stderr before
connecting. Retain that token: `--owner TOKEN` reuses it for recovery after a
failed or disconnected build. Owner tokens are 1 to 64 ASCII letters, digits,
underscores or hyphens. A fresh token cannot take another outstanding hold.
The wrapper waits for an owner-correlated `started` receipt before launching the command.
It sends `ok` only after exit zero, and `failed` after a nonzero exit, launch
failure or interruption. A lost connection is never replaced mid-build. A
missing Java agent or missing start receipt prevents compilation; an unconfirmed
finish returns nonzero. A confirmed finish preserves the command's exit code.
The app keeps running. Class output from a failed build stays held until a
subsequent successful build by the same owner. If the wrapper is killed, the
installed hold stays in place. Run another complete wrapped build with the
printed `--owner TOKEN` to recover; do not send ok merely
to clear the warning. A lost ok receipt leaves an uncertain result, not proof
that no reload occurred.

Different named owners and unowned IDE commands cannot change an owned hold.
A named start cannot take an active legacy hold. Ownership releases after
successful output capture, asynchronously after the ok receipt. Lost owner
tokens require an application restart (which restarts the Java agent); no timeout or force unlock exists.
Tokens identify cooperating builds; they are not authentication and cannot
protect output from a compiler that bypasses the hold. Use a unique token for
each independent build and retain it until recovery is complete.
Use compile-only commands, not long-running `bootRun`/`spring-boot:run`. Normal
unwrapped builds retain legacy behavior. The Gradle/Maven attachment plugins
do not install this wrapper automatically. Receipt confirms the build signal,
not completion of live reload; exercise the endpoint/test to verify behavior.

## Protecting a build through MCP

For a client that launches its own compiler, call `reclazz_build` with
`{"state":"started","owner":"build-unique-id","portFile":"/absolute/path/.reclazz/agent.port"}` and
require `isError:false` **before** launching compilation. Afterwards call the
same tool against the same running Java agent with the same `owner` and `state:"ok"` only for exit zero,
or `state:"failed"` for failure/cancellation. Do not restart the app or run
another builder between those calls. If the target changes, stop the sequence;
the terminal wrapper is preferable when one persistent connection is required.
`reclazz_scan` alone provides no failed-build protection and cannot release a
hold. The MCP server signals states; it does not launch arbitrary build commands
or place compiler output into its JSON-RPC stream. The caller must choose and
retain a unique owner; it is required in both supported MCP protocol versions.
Missing or malformed owner is an invalid argument. Ownership rejection or an
old/wrong-owner receipt is a tool error. Use the retained owner for started,
failed and successful recovery; a disconnected MCP call does not release it.

## Verifying the compiled change

For a concrete first installation, use the [Maven verification recipe](../examples/maven-spring-boot/README.md#verify-the-installation):
it combines DOCTOR identity, class-file hashing, this receipt and an observable
response, with next steps for wrong targets, stale sessions and unwatched output.

Build and attach matching current Java agent and MCP jars; older published Java agents may not
support this tool's socket command. After a successful protected compilation,
compute SHA-256 of each changed `.class` file and call `reclazz_verify` with its
binary name (`com.acme.OrderService`, or `com.acme.OrderService$Nested`), `sha256`,
and the same `portFile`/`port` used for the build. It returns JSON text with
requestId, sessionId, className, expectedSha256, observedSha256, status, source,
detail and completedAt. Request IDs are generated and checked by the MCP client.

Require `isError:false` and `status:"applied"`, matching both hashes. All other
states have `isError:true`: `running`, `not_observed`, `mismatch`, `failed` or
`unverified`. Read the detail and poll with a bounded deadline for asynchronous
completion; do not infer success from an increasing global counter. Connection,
timeout and malformed-receipt failures return `status:"unavailable"` and
`isError:true`. Bad input returns JSON-RPC invalid params. Optional string
`timeoutMs` bounds each socket request (default 5000, range 1 to 60000).

A fresh session ID invalidates assumptions from the earlier app. The receipt is
bounded, latest-only evidence that the exact captured bytes finished the reload
batch, including deferred refresh; it is not a build job ID or an atomic result
for several classes. Warnings, ambiguous classloaders and never-loaded classes
cannot produce a positive receipt. See [the receipt contract](protocol.md#verifying-exact-compiled-bytes).
After verifying the relevant classes, exercise the live endpoint or test to
prove the intended application behavior.

<a id="check-the-target-before-an-agentic-build"></a>

## Check the target before an AI-assisted build

Call `reclazz_doctor` using the same endpoint arguments as the other tools.
Its default timeout is 5000 ms. The tool reads one correlated DOCTOR response and
validates its types and bounds. Missing, old, malformed, oversized or uncorrelated
responses produce `isError:true`, `status:unavailable`; capability support remains
unknown. Both supported MCP versions receive JSON text; 2025-06-18 also receives
the identical object as structured content.

Compare the target `pid`, `workingDirectory` and `sessionId` against the application
intended for the build. `clientWorkingDirectory` belongs to the MCP process;
neither directory is an inferred repository root. `sessionId` matches VERIFY for
this Java agent instance. Capability booleans reflect installed handlers; observation
can legitimately show incomplete startup. `watcherState`, live directory count,
refused registration count and a bounded path sample expose watcher evidence.
`watchSampleTruncated:true` means absence from the sample proves nothing about
coverage. The sample can include source and resource watches too.

Follow `nextActions` to inspect startup, output paths or a held build. `buildHold`
reports only the kind of hold, never its owner token, and doctor cannot release it.
Even a successful `status:observed` reports `reloadConfirmed:false`; follow the
owned-build, exact-byte VERIFY and application behavior checks for actual proof.

## Bounded batch verification and cancellation

`reclazz_verify_batch` takes `items`, an array of 1 to 32 objects containing only
`className` and lower-case `sha256`. Class names must be unique and follow the
single-VERIFY rules. The complete array is validated before opening a connection.
Endpoint arguments remain the same. `timeoutMs` ranges from 1 to 60000,
default `"5000"`, covering connect, handshake and every receipt together.

The tool composes existing VERIFY commands sequentially on one socket; it neither
builds nor polls automatically. `results` preserves input order. Validated earlier
receipts are retained when a timeout, disconnect, malformed receipt or changed
session makes the remaining entries unavailable. It does not reconnect or combine
proof from different Java agent sessions. Each socket reply is limited to 16384
characters, with at most 32 replies. `sessionId` is empty if none was validated.

`status:applied` and `allApplied:true` require every individual receipt to be
applied; `incomplete` means all receipts arrived but at least one was not applied.
`unavailable` means one or more receipts could not be validated. Both latter cases
return `isError:true`. Even all-applied is a sequence of point-in-time observations,
not a transactional reload or guarantee that earlier receipts remain current.
`atomic` and `reloadConfirmed` remain false. Test application behavior separately.
Both supported MCP versions return JSON text; 2025-06-18 also returns the identical
object as structured content with its output schema.

The stdio server accepts one batch at a time with no queued work. While it is
active, `ping` and `tools/list` remain responsive; other requests receive JSON-RPC
error -32000 and can be retried after completion/cancellation. Duplicate active IDs
are invalid. Initialization therefore cannot change a batch's negotiated output
version while it runs. Existing non-batch tools retain synchronous behavior.

For a pending batch, send a notification with the original request ID and no `id`:

```json
{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":42,"reason":"No longer needed"}}
```

Cancellation closes the batch socket, including during handshake or reply waits,
and suppresses its response if cancellation wins the completion race. Numeric and
string IDs are distinct. Unknown, completed and malformed cancellations are
ignored. Await-reload, events and webapp-reload use this same worker and cancellation mechanism;
initialize and other tools are not cancellable. End of stdin also
cancels the active batch and frees its socket; keep stdin open while awaiting a
batch result. Cancelling observation does not cancel application reload, undo
changes, release a build hold or reclaim its owner. A result already sent may
race with cancellation; clients should ignore such a late response, as described
in the [2025-06-18 cancellation specification](https://modelcontextprotocol.io/specification/2025-06-18/basic/utilities/cancellation)
and its [2024-11-05 counterpart](https://modelcontextprotocol.io/specification/2024-11-05/basic/utilities/cancellation).

### Build-plugin entrypoints

The Gradle plugin's explicit `reclazzSafeBuild` task and Maven plugin's standalone
`safe-build` goal reuse the local MCP jar's `BuildMain` for one owned connection
around a complete child build. See [Gradle safety](gradle-plugin.md#opt-in-whole-build-safety)
and [Maven safety](maven.md#opt-in-whole-reactor-safety). They do not change plain
compile/build invocations, add automatic `ok` finalizers, or imply a published
plugin release. Retain the owner for recovery and collect exact-byte VERIFY
receipts separately after a successful build.

A reproducible acceptance harness lives at `scripts/test-build-plugin-safety.py`.
Build local Java agent, MCP and Gradle plugin jars and package the Maven plugin, then run:

```text
python3 scripts/test-build-plugin-safety.py --work-dir /tmp/reclazz-safety-proof --gradle /absolute/path/to/gradle
```

It requires a fresh work directory, Java/Javac 17+, Gradle 8.10.2, Maven 3.9.x and
an already populated offline Maven cache. `--help` lists explicit artifact and
tool paths. It does not publish or install to the user's Maven repository; it
uses a temporary cache overlay. Each tool exercises two real modules and a live
Java agent: opt-out, partial failure, competing owner rejection, same-owner recovery,
exact-byte receipts, up-to-date barriers and offline refusal before output.
Logs and `evidence.json` stay in the work directory. A missing tool/dependency is
a failed prerequisite, never a silently skipped success. Mac/Linux local results
do not prove Windows compatibility.

## Reload one web application instead of the server

Some changes only take effect when a web application starts: its
`WEB-INF/web.xml`, or a class of that application whose shape the running JVM
cannot change, such as a new superclass. On SAP Commerce and other standalone
Tomcat servers, `reclazz_pending` then says which web application to reload,
for example `/yacceleratorstorefront`. See the
[SAP Commerce test](sap-commerce.md#reload-one-storefront-instead-of-the-server)
for the measured duration of one storefront reload.

```json
{"name":"reclazz_webapp_reload","arguments":{"path":"/yacceleratorstorefront"}}
```

The JVM keeps running and other web applications are not touched. The sessions
of the reloaded application end, so a logged-in shopper or a cart kept in its
session is gone. Only `status: "ok"` is success: the container returned and the
application is running again. `cleared` counts the restart notes it applied.
`unknown` means it was still reloading after 120 s; ask for the list before
retrying. HAC and Backoffice are never reloaded. Without `path`, the tool lists
the web applications and which of them can be reloaded. Reclazz never does this
on its own.

## Pause and resume automatic reload

`reclazz_reload_control` accepts `action: "pause"`, `"resume"` or `"status"`
and the same `port`/`portFile` endpoint options as other tools. For example:

```json
{"name":"reclazz_reload_control","arguments":{"action":"pause","portFile":"/project/.reclazz/agent.port"}}
```

Wait for `status: "acknowledged"`. The result reports `paused`,
`pendingClasses`, `pendingActions`, and `buildHold` (`none`, `named`, `legacy`)
as an admission-state snapshot. `reloadConfirmed` is always false. On
`unavailable`, the action may have reached the Java agent; inspect `status` before
retrying. Unsupported older Java agents time out instead of appearing successful.

Pause retains observed class/source/resource changes; SCAN does not apply them.
Resume schedules current output, but never clears an active or failed BUILD
hold. A successful BUILD does not clear manual pause. Already admitted work
may finish. The switch is shared by all clients of this Java agent, survives client
disconnect, and is not a per-client ownership lock. Repeated pause/resume does
not discard pending changes. See [the socket contract](protocol.md#pausing-automatic-reload)
for admission and count boundaries. No IDE control or automatic rollback is added.

## Waiting for a reload

`reclazz_await_reload` keeps a bounded event subscription in this MCP process.
Take a checkpoint **before** editing or compiling, retain the returned
`sessionId`, `subscriptionId` and `cursor`, then wait on that same target:

```json
{"name":"reclazz_await_reload","arguments":{"action":"checkpoint","timeoutMs":"5000"}}
```

After saving, copy the returned identities into the wait call. The following
identities are placeholders, not a receipt from a running application:

```json
{"name":"reclazz_await_reload","arguments":{"action":"wait","sessionId":"returned-session","subscriptionId":"returned-subscription","afterCursor":"0","filePath":"/project/src/main/java/com/example/Service.java","ownerClassName":"com.example.Service","timeoutMs":"10000"}}
```

Source mode accepts an absolute normalized `.java` path and requires an explicit
`ownerClassName` to produce a useful result. Without the owner it returns
`unavailable` with `reasonCode:owner_required`. It observes `Compiled <basename>`
followed by an exact-owner reload, excluding inner-class-only events. The Java agent
does not include the full source path in that compile event. Visible ambiguous
same-basename sequences fail closed; this does not detect every path collision.

Alternatively, select `className` instead of `filePath`/`ownerClassName` for
externally compiled output. Class mode requires a new exact binary-owner reload
event after the checkpoint, without inventing a COMPILE event. Both modes accept
optional lower-case compiled-owner `sha256`. Pass the expected compiled hash
when available. Without it, the tool discovers the latest observed hash with
one VERIFY query and checks that hash again; discovery alone never confirms a
reload. `hashSource:caller` distinguishes supplied bytes from `hashSource:receipt`.

| Field or result | Meaning |
|---|---|
| `correlationScope:received_events` | The cursor orders events received on this unbroken MCP subscription, not Java agent attempt starts |
| `sourcePathConfirmed:false` | The compile event cannot prove a full source path |
| `editRevisionConfirmed:false` | A previous in-flight attempt can finish after checkpoint; the tool does not prove an arbitrary source revision was compiled |
| `ready` | Checkpoint established; no reload is confirmed |
| `applied` | Exact-owner reload observed and a completed exact-byte VERIFY receipt validated in the same JVM session; `reloadConfirmed:true` |
| `compile_error` | A new compiler-error block names that source basename and line; bounded diagnostic lines retained |
| `refused` | Exact-owner hot-swap failure with a compatible failed byte receipt |
| `restart_required` | The observed owner reports a superclass change that was not applied; independently salvageable bodies may have changed |
| `held` | Pause of the whole Java agent or BUILD hold observed; it does not prove this target was pending, and admitted work may finish |
| `timeout` | No qualifying evidence within the total deadline; never success |
| `unavailable` | Missing owner, lost/foreign cursor, changed session/target, malformed or contradictory receipt, or unavailable connection; inspect `reasonCode` |

Only `ready` and `applied` return `isError:false`. All outcomes carry the three
correlation-limit fields above. `applied` proves a point-in-time completed byte
receipt, not application behavior, source revision, atomic reload or retained
bean state. Exercise the live endpoint/test afterward. Typed restart diagnosis
currently recognizes the Java agent's superclass-change warning; unknown failures
cannot become success through an unverified receipt. This is not an exhaustive
classifier for SAP Commerce resource operations.

BUILD ok acknowledges scheduling. A subsequent await can still report `held`
before the Java agent accepts the queued build output. Reuse the same checkpoint
and recheck after the caller's successful BUILD sequence; await never sends
BUILD, SCAN, pause, resume, compilation or restart commands.

Timeout covers the entire call, including connection, handshake, target checks
and receipt queries, with the usual 5000ms default and 60000ms maximum. This MCP
process retains at most two target subscriptions, each with at most 2,048 events
and 1,048,576 retained Java characters. Returned diagnostics contain at most 16 lines of
512 characters, with `diagnosticsTruncated` when clipped. After the shared window fills, await can still correlate Java outcomes using a
second chronological history capped at 16,384 events and 4 MiB of UTF-16 text per subscription. Results
from that history mark diagnostics as truncated and omit SAP annotations with
`sapOutcomesTruncated:true`. If correlation history also overflows the checkpoint,
await returns `unavailable` with `reasonCode:correlation_overflow`. A new connection has a new subscription identity even if
the application session is unchanged; obtain a new checkpoint instead of
silently reusing the old cursor.

Await, events and webapp-reload use the same bounded worker slot as verify-batch. Ping and tools/list
remain available during a wait. Cancellation closes the observation socket,
invalidates its cursor and suppresses a late response; it does not undo an
application reload. A later checkpoint can connect again. EOF closes all MCP
subscriptions, and idle target eviction never discards an active wait.


## Inspecting a batch of events

Call `reclazz_await_reload` with `action:checkpoint` before editing. Keep that
response's `sessionId`, `subscriptionId` and `cursor`. The read-only
`reclazz_events` tool lists received observations from this same persistent
subscription; it has no separate checkpoint action.

```json
{"name":"reclazz_events","arguments":{"sessionId":"COPY_SESSION","subscriptionId":"COPY_SUBSCRIPTION","sinceCursor":"0","limit":"50"}}
```

Replace `sinceCursor` with the checkpoint's cursor on the first call, then use
each page's `nextCursor`. Reuse the same target arguments. Pages contain at most
`limit` matching events, from `1` to `100`, default `50`.
An empty healthy page returns immediately. `timeoutMs` is the total call budget,
including target and session checks, default `5000`, maximum `60000`.

| Page field | Meaning |
|---|---|
| `events` | Received events in ascending local sequence order |
| `nextCursor` | Last inspected event, including excluded events; feed it into the next `sinceCursor` |
| `snapshotHead` | Head captured together with this page's input history; later arrivals belong to subsequent queries |
| `hasMore` | Uninspected events remain through that head; they may not match your filters |
| `correlationScope:received_events` | Local receive order, not a durable Java agent history or attempt identifier |
| `sourcePathConfirmed:false`, `editRevisionConfirmed:false` | No full source path or source revision attribution |
| `reloadConfirmed:false` | Listing an event never validates an applied byte receipt or application behavior |

For example, if events `2`, `4` and `6` match and `limit` is `2`, page one
returns `2` and `4`, with `nextCursor:"4"`. The next page can return `6`.
A page with no matches still advances through its inspected snapshot. Reading
the same input cursor again deliberately replays retained history; only
traversal through `nextCursor` avoids duplicates. If you change filters after
advancing, previously excluded events are not replayed. Keep an earlier valid
cursor for another view.

Optional filters are exact `level`, binary `ownerClassName`, and literal Java
`fileBasename`, for example `Service.java`. Levels are INFO, OK, WARN, ERROR,
COMPILE, RELOAD and STRUCTURAL_RELOAD. Filenames have no directory separators and are matched literally,
without glob or regular-expression matching. Filters combine with AND on **one event**. A COMPILE
usually has a filename but no owner; a RELOAD has an owner but no filename.
Combining these filters does not link adjacent events. Query them separately
from the same checkpoint when inspecting both kinds of evidence:

```json
{"name":"reclazz_events","arguments":{"sessionId":"COPY_SESSION","subscriptionId":"COPY_SUBSCRIPTION","sinceCursor":"0","fileBasename":"Service.java"}}
{"name":"reclazz_events","arguments":{"sessionId":"COPY_SESSION","subscriptionId":"COPY_SUBSCRIPTION","sinceCursor":"0","ownerClassName":"com.example.Service"}}
```

Each row carries `sequence`, `level`, `timestamp`, `message`, `messageTruncated`
and a parsed `type`. The timestamp comes from the Java agent's broadcast; missing
or invalid timestamps are explicit `null`. Sequence orders rows even when
clock times repeat or move backwards. Messages retain at most 512 Java
characters, with `messageTruncated:true` when clipped. Parsing uses the full
bounded received message, and optional filename/owner fields appear only when
that event explicitly admits them. An inner-class display folded to
`Outer (inner class)` cannot identify an exact binary owner.

Types are `compile`, `reload`, `structural_reload`, `compile_error`,
`compiler_diagnostic`, `refused`, `framework_failure`, `restart_required`, `sap_operation` and
`unknown`. These describe emitted text; even `reload` confirms no completed
receipt. A compiler diagnostic identifies a basename, not a full source path
or a reconstructed compile batch. Unknown events remain visible. Known SAP Commerce producer messages have the typed observations described below;
unrecognized messages remain `unknown`. Use `await_reload`/`verify` and
an endpoint or application test to confirm a change.

The two-target registry and each 2048-event/1,048,576-character ring are shared
with await. Timestamp characters count toward retention. Evicted input cursors
return `unavailable/cursor_evicted`; future cursors return `invalid_cursor`.
Disconnect, changed target/session, idle eviction or cancellation invalidates
the subscription. The tool returns no partial page or advanced cursor on
failure and never reconnects silently. Obtain an explicit new checkpoint;
it cannot recover history lost before connection or after eviction. An
unavailable result is a tool error, not a healthy empty page. Cancellation
closes the shared stream, invalidating its await cursors too; ping and tools/list
remain available during a blocked read. No BUILD, SCAN, pause, resume,
compilation or restart command is sent by event listing.


<a id="typed-sap-operation-observations"></a>

## Typed SAP Commerce operation observations

`reclazz_events` and the event resource expose recognized SAP Commerce messages as
`type:sap_operation` with a nested `sap` object. Each row is a **Java agent message,
not a request receipt**. Matching uses the complete received message and its
level before display clipping. Unknown or malformed formats remain `unknown`.

The nested fields `operation`, `reportedOutcome` and `reasonCode` describe that
single message. Every SAP Commerce observation has `evidenceScope:"agent_message"` and
`applicationBehaviorConfirmed:false`. Explicit resource basenames, counts or
anonymous Solr target tags appear only where the message supplies them. Rows
carry no operation request ID, edit revision or inferred link to adjacent events.

| Operation | Recognized reported outcomes | Observed live in recorded acceptance |
|---|---|---|
| `impex_import` | applied, refused, error, skipped, unavailable, warning | applied, refused, skipped |
| `codegen` | generated, error | generated |
| `items_schema` | applied, manual_required, unavailable, error | applied |
| `backoffice_reset` | applied, disabled, error | applied |
| `solr_reindex` | finished, finished_unverified, failed, skipped | finished, failed |

The remaining outcomes have unit and fake Java agent evidence only. Live acceptance used
synthetic fixtures on a clean SAP Commerce installation: real ImpEx data checks,
generated accessors and OCC responses, persisted schema/model checks, stored
Solr document checks, and Backoffice configuration media changes. Profile
restoration checks passed, followed by five default-suite runs on one boot and
one on a fresh boot, each 46/46 with no failures or skips. These are recorded
local acceptance results, not a claim that CI runs the native suite.

Interpret the families separately:

- Codegen `generated` reports regeneration/compilation. Verify the generated
  owners' applied bytes and then exercise the application.
- Items warnings can report manual work or an unavailable automatic update;
  the shared warning cannot distinguish every underlying disabled/error cause.
- ImpEx `warning/remove_allowed` means importing with REMOVE allowed, not a
  refusal. Check the import result separately.
- Backoffice `applied` includes `uiConfigurationReset:true`; it reports an F4
  configuration reset. Browser rendering and widget/socket behavior require
  their own checks.
- Solr keeps `finished_unverified` distinct from `finished`. Every Solr row
  has `fieldFreshnessConfirmed:false`; inspect actual stored documents. Mixed
  owner results remain separate observations, without an aggregate success.

`reclazz_await_reload` adds `sapOutcomes` containing the latest at most 16 SAP Commerce
rows after the supplied cursor, with `sapOutcomesTruncated` when older matching
rows are omitted. The returned cursor comes from the same checked snapshot.
Checkpoint results start empty; invalid history, session, target or transport
clears the annotations. These rows do not select a SAP Commerce wait target or change
Java await status: a SAP Commerce `applied` row alone cannot yield top-level `applied`
or `reloadConfirmed:true`. Use event pages to inspect retained observations
and the application's own tests to establish behavior.

See the [SAP Commerce observation benefit](mcp-for-coding-agents.md#read-sap-operation-outcomes-with-their-limits)
and the [parser contract tests](../mcp-server/src/test/java/com/onurkat/reclazz/mcp/SapOperationObservationTest.java).

### Scan completion support

`reclazz_scan` checks DOCTOR's additive `scanCompletionSupported` capability and
waits on that same connection for its token/session-matched SCAN_RESULT. It
returns queued only after file events were delivered to the Java agent callback.
Zero is a valid unchanged scan; coalesced requests share a pass count. This
neither clears BUILD/pause holds nor proves compilation or reload success.
Unsupported older Java agents, missing/malformed receipts, session changes, stopped
watchers, disconnects and timeouts return unavailable; no retry or reconnect
silently turns an unknown result into success. Older IDE/wire clients retain
bare SCAN behavior. Use matching Java agent and MCP versions for completion receipts.
