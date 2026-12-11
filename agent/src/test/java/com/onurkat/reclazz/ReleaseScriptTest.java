/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The release script refuses what the release workflow would refuse later,
 * before anything is tagged or uploaded, and under --dry-run prints the
 * steps in the order docs/publishing.md prescribes. Run against a throwaway
 * repository shaped like this one.
 */
@DisabledOnOs(OS.WINDOWS)
class ReleaseScriptTest {

    @TempDir
    Path repo;

    private record Run(int exit, String out, String err) {}

    @BeforeEach
    void aRepositoryShapedLikeThisOne() throws Exception {
        Path root = AgentSources.root().getParent().getParent().getParent().getParent();   // java, main, src, agent
        Files.createDirectories(repo.resolve("scripts"));
        for (String script : List.of("release.sh", "check-release-main.sh", "changelog-section.sh", "release-checks.sh", "orika-test-classpath.sh", "release-evidence.py", "release-publish.init.gradle", "test-release-evidence.py")) {
            Path copy = repo.resolve("scripts").resolve(script);
            Files.copy(root.resolve("scripts").resolve(script), copy, StandardCopyOption.REPLACE_EXISTING);
            Files.setPosixFilePermissions(copy, Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        }
        Files.writeString(repo.resolve("gradle.properties"), "pluginVersion=1.2.3\n");
        Files.writeString(repo.resolve("CHANGELOG.md"), "# Changelog\n\n## [1.2.3] - 2026-09-08\n\n- A thing.\n\n## [1.2.2] - 2026-09-01\n\n- Older.\n");
        Files.createDirectories(repo.resolve("src/main/resources/META-INF"));
        Files.writeString(repo.resolve("src/main/resources/META-INF/plugin.xml"),
                "<idea-plugin><change-notes><![CDATA[<h3>1.2.3</h3><ul><li>A thing.</li></ul>]]></change-notes></idea-plugin>\n");
        Files.writeString(repo.resolve("gradlew"), "#!/bin/sh\nexit 0\n");
        Files.createDirectories(repo.resolve("bin"));
        Path mvn = repo.resolve("bin/mvn");
        Files.writeString(mvn, "#!/bin/sh\nexit 97\n"); // discovery only; dry-run must never execute it
        Files.setPosixFilePermissions(mvn, Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        Files.writeString(repo.resolve(".gitignore"), "build/\ntarget/\n.home/\n__pycache__/\n");
        Files.createDirectories(repo.resolve("maven-plugin"));
        Files.writeString(repo.resolve("maven-plugin/pom.xml"), "<project><version>1.2.3</version></project>\n");
        git("init", "-q", "-b", "main");
        git("config", "user.email", "test@example.com");
        git("config", "user.name", "Test");
        git("add", "-A");
        git("commit", "-q", "-m", "Release-shaped fixture");
    }

    @Test
    void aDryRunListsTheStepsInOrderAndTouchesNothing() throws Exception {
        Run run = release("1.2.3", "--dry-run");
        assertEquals(0, run.exit(), run.err());
        List<String> steps = run.out().lines().filter(l -> l.startsWith("would ")).toList();
        String commit = git("rev-parse", "HEAD").out().trim();
        assertEquals(List.of(
                "would run: bash scripts/release-checks.sh",
                "would run: ./gradlew signPlugin verifyPluginSignature --no-daemon",
                "would run: ./gradlew :agent:centralBundle :spring-boot-starter:centralBundle :gradle-plugin:centralBundle --no-daemon",
                "would run: mvn -q -f maven-plugin/pom.xml -Prelease clean deploy -DskipPublishing=true",
                "would run: ./gradlew :gradle-plugin:publishPlugins --validate-only --no-daemon",
                "would run: python3 scripts/release-evidence.py create 1.2.3 " + commit + " distribution",
                "would run: bash scripts/check-release-main.sh " + commit,
                "would run: python3 scripts/release-evidence.py verify",
                "would run: ./gradlew -I scripts/release-publish.init.gradle :publishPlugin --no-daemon --no-configuration-cache",
                "would run: python3 scripts/release-evidence.py verify",
                "would run: python3 scripts/release-evidence.py stage-maven",
                "would run: python3 scripts/release-evidence.py verify",
                "would run: ./gradlew -I scripts/release-publish.init.gradle :gradle-plugin:publishPlugins --no-daemon --no-configuration-cache",
                "would run: python3 scripts/release-evidence.py verify",
                "would run: git tag -a v1.2.3 " + commit + " -m Reclazz 1.2.3",
                "would run: python3 scripts/release-evidence.py verify",
                "would run: git push origin " + commit + ":refs/heads/main refs/tags/v1.2.3",
                "would write: build/release-notes/notes-1.2.3.md from CHANGELOG.md",
                "would run: python3 scripts/release-evidence.py verify",
                "would run: gh release create v1.2.3 build/release-gate/assets/reclazz-1.2.3.zip"
                        + " build/release-gate/assets/reclazz-agent-1.2.3.jar build/release-gate/assets/reclazz-agent-1.2.3.jar.sha256"
                        + " build/release-gate/assets/reclazz-agent.jar build/release-gate/assets/reclazz-agent.jar.sha256"
                        + " build/release-gate/assets/reclazz-mcp-1.2.3.jar build/release-gate/assets/reclazz-mcp-1.2.3.jar.sha256"
                        + " --title Reclazz 1.2.3 --draft --verify-tag --notes-file build/release-notes/notes-1.2.3.md",
                "would run: python3 scripts/release-evidence.py github-check",
                "would run: python3 scripts/release-evidence.py verify",
                "would run: gh release edit v1.2.3 --draft=false --verify-tag"), steps);
        assertTrue(run.out().contains("Dry run only: no channel was executed or completed."));
        assertFalse(run.out().contains("Release commands finished"));
        assertFalse(Files.exists(repo.resolve("build")), "dry run creates no gate/artifacts");
        assertEquals("", git("tag", "-l").out().trim(), "a dry run tags nothing");
    }

    @Test
    void aReleaseWithoutTheOrikaClasspathStopsBeforeAnyStep() throws Exception {
        Run run = releaseWith(Map.of("RECLAZZ_ORIKA_TEST_CLASSPATH", "",
                "RECLAZZ_SAP_HOME", repo.resolve("no-sap-install").toString()), "1.2.3", "--dry-run");
        assertNotEquals(0, run.exit(), run.out());
        assertTrue((run.out() + run.err()).contains("the Orika e2e tests need a local SAP Commerce install"),
                run.out() + run.err());
        assertFalse(run.out().contains("would run:"), "nothing is listed when a precondition fails");
    }

    @Test
    void skippingTheMarketplaceLeavesOutOnlyTheUpload() throws Exception {
        Run run = release("1.2.3", "--dry-run", "--skip-publish");
        assertEquals(0, run.exit(), run.err());
        assertFalse(run.out().lines().anyMatch(l -> l.contains(" :publishPlugin --no-daemon")));
        assertTrue(run.out().contains(" :gradle-plugin:publishPlugins --no-daemon"),
                "skipping Marketplace must preserve the Gradle Plugin Portal upload");
        assertTrue(run.out().contains("signPlugin"), "the signed zip is still built for the GitHub release");
    }

    @Test
    void skippingDistributionPreservesMarketplacePublication() throws Exception {
        Run run = release("1.2.3", "--dry-run", "--skip-distribution");
        assertEquals(0, run.exit(), run.err());
        assertTrue(run.out().lines().anyMatch(l -> l.contains(" :publishPlugin --no-daemon")));
        assertFalse(run.out().contains("centralBundle"));
        assertFalse(run.out().contains("mvn -q"));
        assertFalse(run.out().contains(":gradle-plugin:publishPlugins"));
    }

    @Test
    void everyMissingPreconditionIsNamedAtOnce() throws Exception {
        Files.writeString(repo.resolve("gradle.properties"), "pluginVersion=1.2.2\n");   // and the tree is now dirty
        git("tag", "v1.2.3");
        Run run = release("1.2.3", "--dry-run");
        assertNotEquals(0, run.exit());
        String err = run.err();
        assertTrue(err.contains("not clean"), err);
        assertTrue(err.contains("pluginVersion=1.2.2, not 1.2.3"), err);
        assertTrue(err.contains("tag v1.2.3 already exists"), err);
        assertFalse(run.out().contains("would run"), "nothing runs when a precondition fails: " + run.out());
    }

    @Test
    void theTwoReleaseNoteFilesAreBothRequired() throws Exception {
        Files.writeString(repo.resolve("CHANGELOG.md"), "# Changelog\n\n## [1.2.2] - 2026-09-01\n\n- Older.\n");
        Files.writeString(repo.resolve("src/main/resources/META-INF/plugin.xml"),
                "<idea-plugin><change-notes><![CDATA[<h3>1.2.2</h3>]]></change-notes></idea-plugin>\n");
        git("commit", "-q", "-am", "notes for the previous version only");
        Run run = release("1.2.3", "--dry-run");
        assertNotEquals(0, run.exit());
        assertTrue(run.err().contains("CHANGELOG.md has no '## [1.2.3]' section"), run.err());
        assertTrue(run.err().contains("<h3>1.2.3</h3>"), run.err());
    }

    @Test
    void offMainIsRefused() throws Exception {
        git("checkout", "-q", "-b", "feature");
        Run run = release("1.2.3", "--dry-run");
        assertNotEquals(0, run.exit());
        assertTrue(run.err().contains("on branch 'feature'"), run.err());
    }

    @Test
    void everyPreparationFailurePreventsAllPublications() throws Exception {
        publicationStubs();
        for (String stage : List.of("build", "npm", "verify", "consumer", "signPlugin", "centralBundle", "deploy", "validate-only")) {
            Files.deleteIfExists(repo.resolve("build/trace"));
            Run result = releaseWith(Map.of("RELEASE_FAIL", stage), "1.2.3");
            assertNotEquals(0, result.exit(), stage + ": " + result.out());
            assertFalse(trace().contains("UPLOAD"), stage + ": " + trace());
        }
    }

    @Test
    void missingDistributionCredentialFailsBeforePreparation() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of("RECLAZZ_CENTRAL_TOKEN", ""), "1.2.3");
        assertNotEquals(0, result.exit());
        assertTrue(result.err().contains("RECLAZZ_CENTRAL_TOKEN is required"), result.err());
        assertEquals("", trace());
    }

    @Test
    void changedSourceDuringPreparationPreventsAllPublications() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of("RELEASE_DRIFT", "source"), "1.2.3");
        assertNotEquals(0, result.exit(), result.out());
        assertTrue(result.err().contains("source changed"), result.err());
        assertFalse(trace().contains("UPLOAD"), trace());
    }

    @Test
    void aDivergentRemoteMainStopsBeforeAnyPublication() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of("RELEASE_DRIFT", "remote"), "1.2.3");
        assertNotEquals(0, result.exit());
        assertTrue(result.err().contains("fetched origin/main"), result.err());
        assertFalse(trace().contains("UPLOAD"), trace());
    }

    @Test
    void movedHeadDuringPreparationPreventsAllPublications() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of("RELEASE_DRIFT", "head"), "1.2.3");
        assertNotEquals(0, result.exit(), result.out());
        assertTrue(result.err().contains("source changed"), result.err());
        assertFalse(trace().contains("UPLOAD"), trace());
    }

    @Test
    void missingSignedArtifactPreventsAllPublications() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of("RELEASE_DRIFT", "missing"), "1.2.3");
        assertNotEquals(0, result.exit(), result.out());
        assertFalse(trace().contains("UPLOAD"), trace());
    }

    @Test
    void changedArtifactBeforeGithubUploadStopsThatUpload() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of("RELEASE_DRIFT", "artifact"), "1.2.3");
        assertNotEquals(0, result.exit(), result.out());
        assertTrue(result.err().contains("artifact changed"), result.err());
        assertFalse(trace().contains("UPLOAD gh"), trace());
    }

    @Test
    void successfulPublicationUsesCheckedBytesAfterEveryPreparation() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of(), "1.2.3");
        assertEquals(0, result.exit(), result.out() + result.err());
        List<String> lines = trace().lines().toList();
        int firstUpload = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("UPLOAD")) { firstUpload = i; break; }
        }
        assertTrue(firstUpload > 0, trace());
        assertTrue(lines.subList(0, firstUpload).stream().anyMatch(l -> l.contains("-DskipPublishing=true")), trace());
        assertTrue(lines.subList(0, firstUpload).stream().anyMatch(l -> l.contains("verifyPluginSignature")), trace());
        assertTrue(lines.subList(0, firstUpload).stream().anyMatch(l -> l.equals("PREP npm test")), trace());
        assertFalse(lines.subList(firstUpload, lines.size()).stream().anyMatch(l -> l.startsWith("PREP")), trace());
        assertEquals(7, lines.stream().filter(l -> l.startsWith("UPLOAD")).count(), trace());
        assertTrue(result.out().contains("Marketplace: completed"), result.out());
        assertTrue(result.out().contains("Maven Central: awaiting manual action"), result.out());
        assertTrue(result.out().contains("Gradle Plugin Portal: completed"), result.out());
        assertTrue(result.out().contains("GitHub: completed"), result.out());
        assertTrue(result.out().contains("Remote availability remains unverified"), result.out());
        assertTrue(trace().lastIndexOf("CHECK gh assets") < trace().indexOf("UPLOAD gh release edit"), trace());
        assertTrue(trace().lastIndexOf("CHECK gh assets") > trace().indexOf("UPLOAD gh release create"), trace());
        assertFalse(trace().contains("WAIT"), "the GitHub release must not wait for any workflow");
        assertTrue(Files.readString(repo.resolve("build/release-notes/notes-1.2.3.md")).contains("reclazz-mcp-1.2.3.jar"));
        assertEquals(Files.readString(repo.resolve("build/distributions/reclazz-1.2.3-signed.zip")),
                Files.readString(repo.resolve("build/uploaded.zip")), "GitHub receives the checked signed ZIP");
        assertEquals("", git("tag", "-l").out().trim(), "publication commands are stubs");
    }

    @Test
    void receiptAndHttpBoundaryTestsRunWithoutPublication() throws Exception {
        Run result = run(List.of("python3", "scripts/test-release-evidence.py"));
        assertEquals(0, result.exit(), result.out() + result.err());
        assertTrue(result.err().contains("Ran 16 tests"), result.err());
    }

    @Test
    void incompleteDraftAndFailedUploadNeverPublishAndRetainEarlierOutcomes() throws Exception {
        publicationStubs();
        for (String fault : List.of("missing-asset", "create", "edit", "public", "read")) {
            Files.deleteIfExists(repo.resolve("build/trace"));
            Files.deleteIfExists(repo.resolve("build/uploaded.zip"));
            Run result = releaseWith(Map.of("RELEASE_FAIL", fault), "1.2.3");
            assertNotEquals(0, result.exit(), fault + result.err());
            assertTrue(result.out().contains("GitHub: awaiting manual action"), result.out());
            assertFalse(result.out().contains("GitHub: completed"), result.out());
            assertTrue(result.out().contains("Marketplace: completed"), result.out());
            assertTrue(result.out().contains("Gradle Plugin Portal: completed"), result.out());
            assertFalse(trace().contains("UPLOAD gh release edit"), trace());
        }
    }

    @Test
    void intentionalSkipsAreReportedAndStillCompleteGithub() throws Exception {
        publicationStubs();
        Run result = releaseWith(Map.of("RECLAZZ_PUBLISH_TOKEN", "", "RECLAZZ_CENTRAL_TOKEN", ""),
                "1.2.3", "--skip-publish", "--skip-distribution");
        assertEquals(0, result.exit(), result.err());
        assertTrue(result.out().contains("Marketplace: skipped"), result.out());
        assertTrue(result.out().contains("Maven Central: skipped"), result.out());
        assertTrue(result.out().contains("Gradle Plugin Portal: skipped"), result.out());
        assertTrue(result.out().contains("GitHub: completed"), result.out());
        assertFalse(trace().contains("UPLOAD gradle"), trace());
        assertFalse(trace().contains("UPLOAD maven"), trace());
    }

    @Test
    void missingCredentialsAndToolDoNotBecomeSkippedOrCompleted() throws Exception {
        publicationStubs();
        for (String credential : List.of("RECLAZZ_CENTRAL_TOKEN", "RECLAZZ_PUBLISH_TOKEN", "RECLAZZ_SIGNING_PASSWORD")) {
            Run result = releaseWith(Map.of(credential, ""), "1.2.3");
            assertNotEquals(0, result.exit());
            assertTrue(result.err().contains(credential), result.err());
            assertTrue(result.out().contains("GitHub: awaiting manual action"));
            assertFalse(result.out().contains(": completed"));
            assertFalse(result.out().contains(": skipped"));
            assertEquals("", trace());
        }
        // Simulate a missing gh at the command-discovery boundary; no actual tool is removed.
        Files.createDirectories(repo.resolve("build"));
        Files.writeString(repo.resolve("build/missing-tool.sh"), """
                command() {
                    if [[ "$*" == '-v gh' ]]; then return 1; fi
                    builtin command "$@"
                }
                """);
        Run result = releaseWith(Map.of("BASH_ENV", repo.resolve("build/missing-tool.sh").toString()), "1.2.3");
        assertNotEquals(0, result.exit());
        assertTrue(result.err().contains("gh is required"), result.err());
        assertFalse(result.out().contains(": completed"));
        assertEquals("", trace());
    }

    private String trace() throws IOException {
        Path path = repo.resolve("build/trace");
        return Files.exists(path) ? Files.readString(path) : "";
    }

    private void executable(String path, String text) throws IOException {
        Path file = repo.resolve(path);
        Files.writeString(file, text);
        Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
    }

    private void publicationStubs() throws Exception {
        String realGit = run(List.of("sh", "-c", "command -v git")).out().trim();
        String realPython = run(List.of("sh", "-c", "command -v python3")).out().trim();
        Files.createDirectories(repo.resolve(".home/.gradle"));
        Files.writeString(repo.resolve(".home/.gradle/gradle.properties"),
                "signing.keyId=test\ngradle.publish.key=test\ngradle.publish.secret=test\n");
        Files.writeString(repo.resolve("scripts/fixture-artifacts.py"), """
                from pathlib import Path
                import zipfile
                def write(name):
                    p = Path(name)
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text('checked:' + name)
                for name in ['agent/build/libs/agent-1.2.3.jar',
                    'mcp-server/build/distributions/mcp/reclazz-mcp-1.2.3.jar',
                    'build/distributions/reclazz-1.2.3-signed.zip',
                    'gradle-plugin/build/libs/gradle-plugin-1.2.3.jar',
                    'gradle-plugin/build/publications/pluginMaven/pom-default.xml',
                    'gradle-plugin/build/publications/pluginMaven/module.json']:
                    write(name)
                for module, artifact in [('agent', 'reclazz-agent'),
                        ('spring-boot-starter', 'reclazz-spring-boot-starter'), ('maven-plugin', 'reclazz-maven-plugin')]:
                    name = f'{module}/build/{artifact}-1.2.3-central-bundle.zip' if module != 'maven-plugin' else 'maven-plugin/target/central-publishing/central-bundle.zip'
                    write(name)
                    with zipfile.ZipFile(name, 'w') as archive:
                        for suffix in ['.jar', '-sources.jar', '-javadoc.jar', '.pom']:
                            for ending in [suffix, suffix + '.asc']:
                                archive.writestr(f'com/onurkat/reclazz/{artifact}/1.2.3/{artifact}-1.2.3{ending}', ending)
                name = 'gradle-plugin/build/reclazz-gradle-plugin-1.2.3-central-bundle.zip'
                write(name)
                with zipfile.ZipFile(name, 'w') as archive:
                    for artifact, suffixes in [('gradle-plugin', ['.jar', '-sources.jar', '-javadoc.jar', '.pom']),
                            ('com.onurkat.reclazz.gradle.plugin', ['.pom'])]:
                        for suffix in suffixes:
                            for ending in [suffix, suffix + '.asc']:
                                archive.writestr(f'com/onurkat/reclazz/{artifact}/1.2.3/{artifact}-1.2.3{ending}', ending)
                """);
        executable("gradlew", """
                #!/usr/bin/env bash
                set -eu
                mkdir -p build
                if [[ "$*" == *release-publish.init.gradle* ]]; then
                    python3 scripts/release-evidence.py verify
                    echo "UPLOAD gradle $*" >> build/trace
                    exit 0
                fi
                echo "PREP gradle $*" >> build/trace
                [[ -z "${RELEASE_FAIL:-}" || "$*" != *"$RELEASE_FAIL"* ]] || exit 29
                python3 scripts/fixture-artifacts.py
                if [[ "$*" == *validate-only* ]]; then
                    case "${RELEASE_DRIFT:-}" in
                        source) echo '# changed' >> gradle.properties ;;
                        head) git commit --allow-empty -qm 'changed HEAD' ;;
                        missing) rm build/distributions/reclazz-1.2.3-signed.zip ;;
                    esac
                fi
                """);
        executable("bin/mvn", """
                #!/usr/bin/env bash
                set -eu
                echo "PREP mvn $*" >> build/trace
                [[ -z "${RELEASE_FAIL:-}" || "$*" != *"$RELEASE_FAIL"* ]] || exit 29
                """);
        executable("bin/npm", """
                #!/usr/bin/env bash
                set -eu
                echo "PREP npm ${*: -1}" >> build/trace
                [[ "${RELEASE_FAIL:-}" != npm ]] || exit 29
                """);
        executable("bin/gh", """
                #!/usr/bin/env bash
                set -eu
                if [[ "$*" == *'release view'* ]]; then
                    if [[ "$*" == *--json* ]]; then
                        [[ "${RELEASE_FAIL:-}" != read ]] || exit 31
                        echo 'CHECK gh assets' >> build/trace
                        python3 scripts/fixture-github.py
                    else
                        echo 'WAIT gh release view' >> build/trace
                    fi
                    exit 0
                fi
                if [[ "$*" == *'release create'* ]]; then
                    [[ "${RELEASE_FAIL:-}" != create ]] || exit 32
                    cp "$4" build/uploaded.zip
                fi
                if [[ "$*" == *'release edit'* ]]; then
                    [[ "${RELEASE_FAIL:-}" != edit ]] || exit 33
                fi
                echo "UPLOAD gh $*" >> build/trace
                """);
        Files.writeString(repo.resolve("scripts/fixture-github.py"), """
                import json, os
                from pathlib import Path
                assets = []
                for path in Path('build/release-gate/assets').iterdir():
                    if path.suffix == '.zip' and not Path('build/uploaded.zip').exists(): continue
                    if os.environ.get('RELEASE_FAIL') == 'missing-asset' and path.name.endswith('mcp-1.2.3.jar'): continue
                    assets.append(dict(name=path.name, state='uploaded', size=path.stat().st_size))
                print(json.dumps(dict(tagName='v1.2.3', isDraft=os.environ.get('RELEASE_FAIL') != 'public', assets=assets)))
                """);
        executable("bin/git", """
                #!/usr/bin/env bash
                set -eu
                if [[ "${RELEASE_STUBS:-}" == 1 && "$*" == 'fetch --no-tags origin refs/heads/main' ]]; then exit 0; fi
                if [[ "${RELEASE_STUBS:-}" == 1 && "$*" == 'merge-base --is-ancestor FETCH_HEAD '* ]]; then
                    [[ "${RELEASE_DRIFT:-}" != remote ]]
                    exit
                fi
                if [[ "${RELEASE_STUBS:-}" == 1 && ( "$*" == 'tag -a '* || "$*" == 'push '* ) ]]; then
                    echo "UPLOAD git $*" >> build/trace
                    if [[ "$*" == 'push '* && "${RELEASE_DRIFT:-}" == artifact ]]; then
                        echo 'modified' >> build/distributions/reclazz-1.2.3-signed.zip
                    fi
                    exit 0
                fi
                exec '%s' "$@"
                """.formatted(realGit));
        executable("bin/python3", """
                #!/usr/bin/env bash
                set -eu
                if [[ "$*" == 'scripts/test-maven-consumer.py' ]]; then
                    echo 'PREP consumer' >> build/trace
                    [[ "${RELEASE_FAIL:-}" != consumer ]] || exit 29
                    exit 0
                fi
                if [[ "$*" == 'scripts/release-evidence.py stage-maven' ]]; then
                    '%s' scripts/release-evidence.py verify
                    echo 'UPLOAD maven checked bundle' >> build/trace
                    exit 0
                fi
                exec '%s' "$@"
                """.formatted(realPython, realPython));
        git("add", "-A");
        git("commit", "-qm", "offline publication stubs");
    }

    private Run releaseWith(Map<String, String> extra, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("bash", repo.resolve("scripts/release.sh").toString()));
        command.addAll(List.of(args));
        Map<String, String> env = new java.util.HashMap<>();
        env.put("HOME", repo.resolve(".home").toString());
        env.put("RELEASE_STUBS", "1");
        env.put("RECLAZZ_SIGNING_PASSWORD", "test");
        env.put("RECLAZZ_PUBLISH_TOKEN", "test");
        env.put("RECLAZZ_CENTRAL_TOKEN", "test");
        env.putAll(extra);
        return run(command, env);
    }

    private Run release(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("bash", repo.resolve("scripts/release.sh").toString()));
        command.addAll(List.of(args));
        return run(command);
    }

    private Run git(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        Run run = run(command);
        assertEquals(0, run.exit(), "git " + String.join(" ", args) + ": " + run.err());
        return run;
    }

    private Run run(List<String> command) throws Exception {
        return run(command, Map.of());
    }

    private Run run(List<String> command, Map<String, String> environment) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).directory(repo.toFile());
        // Releases require the Orika e2e classpath; the fixture repository has no SAP install.
        builder.environment().remove("RECLAZZ_SAP_HOME");
        builder.environment().put("RECLAZZ_ORIKA_TEST_CLASSPATH", "fixture-orika.jar");
        builder.environment().putAll(environment);
        if ("".equals(environment.get("RECLAZZ_ORIKA_TEST_CLASSPATH"))) builder.environment().remove("RECLAZZ_ORIKA_TEST_CLASSPATH");
        builder.environment().put("PYTHONDONTWRITEBYTECODE", "1");
        builder.environment().put("PATH", repo.resolve("bin") + java.io.File.pathSeparator
                + builder.environment().getOrDefault("PATH", ""));
        Process p = builder.start();
        byte[] out = p.getInputStream().readAllBytes();
        byte[] err = p.getErrorStream().readAllBytes();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "timed out: " + command);
        return new Run(p.exitValue(), new String(out, StandardCharsets.UTF_8), new String(err, StandardCharsets.UTF_8));
    }
}
