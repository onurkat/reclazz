# Security Policy

## Supported versions and scope

Use the newest published release applicable to your environment. The repository's
source version does not establish publication or an ongoing maintenance promise
for an older branch. No separate LTS or enterprise support window is declared.
See the [installation and version requirements](docs/installation.md#versions-and-requirements)
and [changelog](CHANGELOG.md) for version-specific scope. This is a local development
tool; do not attach it to production servers.

## Reporting a Vulnerability

If you discover a security vulnerability, please report it responsibly:

1. **Do not** open a public GitHub issue
2. Email: onur@onurkat.com
3. Include a description of the vulnerability and steps to reproduce

You can expect an initial response within 48 hours.

## Security Design

Reclazz is designed with security in mind:

- **100% local** - No outbound network requests, no telemetry, no analytics
- **Local status access** - The agent binds its listener to the loopback interface. Every client
  authenticates with the credential from the agent owner's private port file
  before receiving events or issuing commands. Processes running as that OS
  user share this access. Protect the directory and keep the file out of
  shared logs, source control and support bundles. The agent generates a fresh
  credential on startup. See the [status protocol](docs/protocol.md).
- **What the agent writes** - Class redefinition happens in memory. For IDE
  launches the port and credential are stored in the project's
  `.idea/reclazz/agent.port`. The default for standalone launches is
  `.reclazz/agent.port` under the working directory, or under the platform
  home on SAP Commerce. The bootstrap JAR is extracted into a fresh,
  randomly named, owner-only temporary directory.
- **Local caches and diagnostics** - On SAP Commerce the extension index
  is cached under `~/.reclazz/extension-index`. During a slow startup
  the watchdog can write diagnostic dumps under `.reclazz/startup-dumps`.
  The IDE stages the bundled agent at `~/.reclazz/agent/reclazz-agent.jar`
  and, when configuring an MCP client, stages its launcher under
  `~/.reclazz/mcp/<version>-<hash>`.
- **Optional writes** - `autoCompile` writes compiled class files. SAP
  Commerce code generation invokes the platform's own `ant build`. ImpEx
  auto-import applies files saved in a watched directory to the development
  database.
- **XML parsing** - All XML parsing uses hardened `DocumentBuilderFactory` with XXE prevention
- **File validation** - Extension names are validated against safe patterns
- **File size limits** - ImpEx auto-import enforces file size limits to prevent resource exhaustion
