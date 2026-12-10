#!/usr/bin/env python3
"""Check deprecated and experimental findings for one plugin version across the supported IDE matrix."""
import argparse
from pathlib import Path

BUILDS = ("IC-233", "IC-241", "IC-251", "IC-252", "IU-253", "IU-261", "IU-262", "IU-263")
ENABLED_CHECK = (
    "Deprecated method com.intellij.openapi.extensions.PluginDescriptor.isEnabled() : boolean "
    "is invoked in com.onurkat.reclazz.plugin.PluginPresence.enabledDescriptor(String) : IdeaPluginDescriptor"
)


def findings(path):
    if not path.exists():
        return []
    return [line.strip() for line in path.read_text().splitlines() if line.strip()]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports", type=Path)
    parser.add_argument("version")
    args = parser.parse_args()
    for build in BUILDS:
        matches = list(args.reports.glob(f"{build}.*/plugins/com.onurkat.reclazz/{args.version}"))
        if len(matches) != 1:
            raise SystemExit(f"{build}: expected exactly one report for {args.version}, found {len(matches)}")
        report = matches[0]
        verdict = (report / "verification-verdict.txt").read_text().strip()
        if verdict != "Compatible" and not verdict.startswith("Compatible."):
            raise SystemExit(f"{build}: {verdict}")
        deprecated = findings(report / "deprecated-usages.txt")
        experimental = findings(report / "experimental-api-usages.txt")
        expected = [ENABLED_CHECK] if int(build.split("-")[1]) >= 252 else []
        if deprecated != expected or experimental:
            raise SystemExit(f"{build}: unexpected API report: deprecated={deprecated}, experimental={experimental}")
        print(f"{build}: {len(deprecated)} deprecated, {len(experimental)} experimental")


if __name__ == "__main__":
    main()
