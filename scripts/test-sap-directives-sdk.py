#!/usr/bin/env python3
"""Run synthetic SAP list directive acceptance using an installed SDK; never starts or writes SAP."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

parser = argparse.ArgumentParser()
parser.add_argument('hybris_home', type=Path)
parser.add_argument('--disable-guard', action='store_true', help='negative control: restart assertions must fail')
parser.add_argument('--scenario', choices=['all', 'existing', 'modify-target', 'merge', 'boundaries', 'shared-order', 'publish-no-empty', 'snapshot-mutation', 'shared-replay', 'converter-list', 'converter-replay', 'directive-undo', 'oracle'], default='all')
parser.add_argument('--update-oracle-baseline', action='store_true', help='rewrite the SAP restart oracle baseline')
args = parser.parse_args()
repo = Path(__file__).resolve().parents[1]
sdk = args.hybris_home.resolve()
classes = sdk / 'bin/platform/ext/platformservices/classes'
if not (classes / 'de/hybris/platform/converters/impl/ModifyPopulatorList.class').is_file():
    parser.error('SDK compiled platformservices classes are missing')
jars = sorted((sdk / 'bin/platform').rglob('*.jar'))
main = repo / 'agent/build/classes/java/main'
if not (main / 'com/onurkat/reclazz/spring/xml/SpringXmlReloader.class').is_file():
    parser.error('Run ./gradlew :agent:compileJava first')
classpath = os.pathsep.join(map(str, [main, classes, *jars]))
source = repo / 'integration-test/src/sapSdkTest/java/com/onurkat/reclazz/spring/xml/ListDirectiveSdkProbe.java'

def run(command):
    try:
        result = subprocess.run(command, capture_output=True, text=True, timeout=90)
    except subprocess.TimeoutExpired:
        raise SystemExit("SDK check exceeded the 90-second command limit") from None
    print((result.stdout + result.stderr).replace(str(sdk), '<SDK>'), end='')
    if result.returncode:
        raise SystemExit(result.returncode)

with tempfile.TemporaryDirectory(prefix='reclazz-directives-sdk-') as temporary:
    out = Path(temporary)
    sources = [str(source), str(source.with_name("R28DirectiveSdkProbe.java")), str(source.with_name("R28PublicationSdkProbe.java"))]
    if args.scenario in ('shared-replay', 'converter-replay', 'directive-undo', 'oracle', 'all'):
        # The packaged transformer uses the agent's relocated ASM, as in a live SAP JVM.
        properties = (repo / 'gradle.properties').read_text().splitlines()
        version = next(line.partition('=')[2].strip() for line in properties if line.startswith('pluginVersion='))
        jar = repo / 'agent/build/libs' / f'agent-{version}.jar'
        if not jar.is_file():
            parser.error(f'Build the shaded agent with :agent:shadowJar (missing {jar.name})')
        classpath = os.pathsep.join([str(jar), classpath])
        sources.append(str(source.with_name('R40SharedDirectivesProbe.java')))
        sources.append(str(source.with_name('SapRestartOracleProbe.java')))
    if args.scenario in ("converter-list", "all"):
        sources.append(str(source.with_name("ConverterListSdkProbe.java")))
    if args.disable_guard:
        production = repo / 'agent/src/main/java/com/onurkat/reclazz/spring/xml/XmlSafetyClassifier.java'
        text = production.read_text()
        hook = 'SapListDirectiveGuard.classify(liveFactory, tempFactory, beanName, existing, newBd, out)'
        if text.count(hook) != 1:
            parser.error('Expected exactly one directive guard for negative control')
        mutation = out / 'XmlSafetyClassifier.java'
        mutation.write_text(text.replace(hook, 'false'))
        sources.append(str(mutation))
    run(['javac', '-proc:none', '-cp', classpath, '-d', temporary, *sources])
    logging = out / 'log4j2.xml'
    logging.write_text('<Configuration><Appenders/><Loggers><Root level="off"/></Loggers></Configuration>')
    java = ['java',
            '-Dlog4j.configurationFactory=org.apache.logging.log4j.core.config.xml.XmlConfigurationFactory',
            '-Dlog4j.configurationFile=' + str(logging), '-cp', os.pathsep.join([temporary, classpath])]
    scenarios = ['existing', 'modify-target', 'merge', 'boundaries', 'shared-order', 'publish-no-empty', 'snapshot-mutation', 'converter-list'] if args.scenario == 'all' else [args.scenario]
    if args.scenario in ('all', 'oracle'):
        # The restart oracle runs with the agent's startup capture, as a real server does.
        oracle = 'com.onurkat.reclazz.spring.xml.SapRestartOracleProbe'
        manifest = out / 'ORACLE.MF'
        manifest.write_text('Premain-Class: ' + oracle + '\n')
        observer = out / 'oracle-observer.jar'
        run(['jar', 'cfm', str(observer), str(manifest), '-C', str(out), oracle.replace('.', '/') + '.class'])
        baseline = repo / 'integration-test/src/sapSdkTest/resources/sap-restart-oracle.tsv'
        reasons = repo / 'integration-test/build/sap-restart-oracle-reasons.tsv'
        reasons.parent.mkdir(parents=True, exist_ok=True)
        run([java[0], '-javaagent:' + str(observer), '-Doracle.reasons=' + str(reasons), *java[1:], oracle, str(out / 'oracle'), str(baseline),
             *(['update'] if args.update_oracle_baseline else [])])
        if args.scenario == 'oracle':
            scenarios = []
    if args.scenario in ('shared-replay', 'converter-replay', 'directive-undo'):
        probe = 'com.onurkat.reclazz.spring.xml.R40SharedDirectivesProbe'
        manifest = out / 'MANIFEST.MF'
        manifest.write_text('Premain-Class: ' + probe + '\n')
        observer = out / 'observer.jar'
        run(['jar', 'cfm', str(observer), str(manifest), '-C', str(out), probe.replace('.', '/') + '.class'])
        if args.scenario != 'directive-undo':
            run(java + [probe, str(out / 'late'), 'late', args.scenario])
        run([java[0], '-javaagent:' + str(observer), *java[1:], probe, str(out / 'startup'), 'startup', args.scenario])
        scenarios = []
    for scenario in scenarios:
        if scenario == "converter-list":
            run(java + ["com.onurkat.reclazz.spring.xml.ConverterListSdkProbe", str(out / scenario)])
            continue
        run(java + ['com.onurkat.reclazz.spring.xml.' + ('ListDirectiveSdkProbe' if scenario == 'existing' else 'R28PublicationSdkProbe' if scenario in ['shared-order', 'publish-no-empty', 'snapshot-mutation'] else 'R28DirectiveSdkProbe'),
                    str(out / scenario), *([] if scenario == 'existing' else [scenario])])
