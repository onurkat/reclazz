#!/usr/bin/env python3
"""Opt-in real installed SAP SDK regression; no installation mutation or native boot."""
from pathlib import Path
import argparse, os, subprocess, tempfile
import re as _re
from pathlib import Path as _Path

# Built artifact names follow pluginVersion, so a version bump needs no edit here.
_VERSION = _re.search(r'^pluginVersion=(\S+)$', (_Path(__file__).resolve().parents[1] / 'gradle.properties').read_text(), _re.M).group(1)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--agent-jar", type=Path)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    sdk = Path(os.environ.get("RECLAZZ_SAP_HOME", str(repo.parent / "reclazz-sap"))) / "hybris/bin"
    source = sdk / "modules/core-accelerator/acceleratorservices/src"
    java_home = os.environ.get("JAVA_HOME")
    if not java_home:
        parser.error("JAVA_HOME must point to the JDK used for the SAP Commerce SDK check")
    java = Path(java_home) / "bin"
    jar = args.agent_jar or repo / "agent/build/libs" / f"agent-{_VERSION}.jar"
    classpath = os.pathsep.join([str(p) for p in sorted((sdk / "platform").rglob("*.jar"))] + [str(jar)])
    native = source / "de/hybris/platform/acceleratorservices/dataimport/batch"
    names = ["BatchHeader.java", "HeaderTask.java", "converter/ImpexConverter.java", "converter/ImpexRowFilter.java", "converter/impl/DefaultImpexConverter.java", "converter/mapping/ConverterMapping.java", "converter/mapping/impl/DefaultConverterMapping.java", "task/ImpexTransformerTask.java", "task/CleanupHelper.java", "util/BatchDirectoryUtils.java"]
    with tempfile.TemporaryDirectory(prefix="reclazz-hotfolder-sdk-") as temporary:
        out = Path(temporary)
        logging = out / "log4j2.xml"
        logging.write_text('<Configuration><Appenders/><Loggers><Root level="off"/></Loggers></Configuration>')
        subprocess.run([str(java / "javac"), "-proc:none", "-cp", classpath, "-sourcepath", str(source), "-d", str(out), *[str(native / n) for n in names], str(repo / "integration-test/src/sapSdkTest/hotfolder/com/example/XmlHotFolderApp.java")], check=True)
        subprocess.run([str(java / "java"), "-Dlog4j.configurationFactory=org.apache.logging.log4j.core.config.xml.XmlConfigurationFactory", "-Dlog4j.configurationFile=" + str(logging), "-cp", str(out) + os.pathsep + classpath, "com.example.XmlHotFolderApp", str(out / "files")], check=True)

if __name__ == "__main__":
    main()
