"""Locate the ASM libraries used by the agent's installed-SDK probes."""
import os
from pathlib import Path
import re


def jars(repo):
    build = (repo / "agent/build.gradle.kts").read_text()
    modules = re.findall(r'implementation\("org\.ow2\.asm:([\w-]+):([\d.]+)"\)', build)
    if not modules:
        raise SystemExit("Cannot determine the agent's ASM dependencies")
    cache = Path(os.environ.get("GRADLE_USER_HOME") or Path.home() / ".gradle")
    group = cache / "caches/modules-2/files-2.1/org.ow2.asm"
    found = []
    for module, version in modules:
        matches = sorted((group / module / version).glob(f"*/{module}-{version}.jar"))
        if not matches:
            raise SystemExit(f"Missing {module} {version} in the Gradle cache")
        found.append(matches[0])
    return found
