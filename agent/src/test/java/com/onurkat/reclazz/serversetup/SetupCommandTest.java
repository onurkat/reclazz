/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.serversetup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code java -jar reclazz-agent.jar install|check|uninstall} on synthetic SAP Commerce layouts that use the 2211
 * defaults: what it writes, where, what it refuses and what it tells the developer to do next.
 */
class SetupCommandTest {
    @TempDir Path root;

    private static final String DEBUG_DEFAULT = "-Djava.locale.providers=COMPAT,CLDR -Xdebug -Xnoagent "
            + "-Xrunjdwp:transport=dt_socket,server=y,address=8000,suspend=n";

    private Path hybris;
    private Path platform;
    private Path config;
    private Path home;
    private Path ownJar;
    private final Map<String, String> env = new HashMap<>();
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private void layout(String localProperties) throws IOException {
        hybris = root.resolve("hybris");
        platform = Files.createDirectories(hybris.resolve("bin/platform"));
        config = Files.createDirectories(hybris.resolve("config"));
        Files.writeString(platform.resolve("project.properties"),
                "tomcat.javaoptions=\ntomcat.debugjavaoptions=" + DEBUG_DEFAULT + "\n");
        Files.writeString(config.resolve("local.properties"), localProperties);
        home = Files.createDirectories(root.resolve("home"));
        ownJar = root.resolve("download/reclazz-agent.jar");
        Files.createDirectories(ownJar.getParent());
        Files.writeString(ownJar, "agent bytes");
    }

    private int run(String... args) {
        output.reset();
        return new SetupCommand(new PrintStream(output, true, StandardCharsets.UTF_8), env, home, false, ownJar).run(args);
    }

    private String out() {
        return output.toString(StandardCharsets.UTF_8);
    }

    private Path stable() {
        return home.resolve(".reclazz/agent/reclazz-agent.jar");
    }

    private String effective(String key) {
        return PropertyLayers.effectiveValue(platform, config, key, false, env.get("HYBRIS_OPT_CONFIG_DIR"));
    }

    @Test
    void installAppendsTheAgentToBothOptionsAndKeepsTheDebugFlags() throws IOException {
        layout("# my settings\n");
        assertEquals(0, run("install", hybris.toString(), "--auto-compile"), out());
        String agent = "-javaagent:" + stable().toString().replace('\\', '/') + "=autoCompile=true";
        assertEquals(agent, effective("tomcat.javaoptions"));
        assertEquals(DEBUG_DEFAULT + " " + agent, effective("tomcat.debugjavaoptions"));
        assertEquals("agent bytes", Files.readString(stable()), "the jar is staged at the fixed path");
        assertTrue(Files.readString(config.resolve("local.properties")).startsWith("# my settings\n"));
        assertTrue(Files.exists(config.resolve("local.properties.reclazz-bak")));
        assertTrue(out().contains("ant server"), out());
        assertTrue(out().contains("keep it out of version control"), out());
        assertTrue(AgentSetup.isInstalled(config, null), "the plugin sees the same managed block");
    }

    @Test
    void installWritesItsOwnFileInTheOptionalConfigDirectory() throws IOException {
        layout("hybris.optional.config.dir=${HYBRIS_CONFIG_DIR}/local-config\n");
        Path optional = Files.createDirectories(config.resolve("local-config"));
        Files.writeString(optional.resolve("10-local.properties"), "tomcat.javaoptions=-Xmx4g\n");
        assertEquals(0, run("install", hybris.toString()), out());
        assertTrue(Files.readString(optional.resolve("95-local.properties")).contains(AgentSetup.MARKER_BEGIN));
        assertEquals("-Xmx4g -javaagent:" + stable().toString().replace('\\', '/'), effective("tomcat.javaoptions"));
        assertEquals("hybris.optional.config.dir=${HYBRIS_CONFIG_DIR}/local-config\n",
                Files.readString(config.resolve("local.properties")), "the user's own file is untouched");
    }

    @Test
    void theEnvironmentVariableOptionalDirectoryWins() throws IOException {
        layout("hybris.optional.config.dir=${HYBRIS_CONFIG_DIR}/ignored\n");
        Path fromEnv = Files.createDirectories(root.resolve("env-config"));
        env.put("HYBRIS_OPT_CONFIG_DIR", fromEnv.toString());
        assertEquals(0, run("install", hybris.toString()), out());
        assertTrue(Files.exists(fromEnv.resolve("95-local.properties")), out());
        assertFalse(Files.exists(config.resolve("ignored/95-local.properties")));
    }

    @Test
    void aLineWrittenByHandStopsInstallUntilReplaceManualMovesIt() throws IOException {
        String manual = "tomcat.javaoptions=-Xmx2g -javaagent:\"/old place/reclazz-agent-1.14.0.jar=autoImpex=true,verbose=true\" -Dfoo=bar\n";
        layout(manual);
        assertEquals(0, run("install", hybris.toString(), "--replace-manual", "--dry-run"), out());
        assertTrue(out().contains("tomcat.javaoptions=-Xmx2g -Dfoo=bar -javaagent:" + stable().toString().replace('\\', '/')
                        + "=autoImpex=true,verbose=true\n"),
                "the dry run shows the value after the manual option is moved: " + out());
        assertEquals(1, run("install", hybris.toString()), out());
        assertTrue(out().contains("--replace-manual"), out());
        assertEquals(manual, Files.readString(config.resolve("local.properties")), "nothing changed");
        assertFalse(Files.exists(stable()), "nothing staged either");

        assertEquals(0, run("install", hybris.toString(), "--replace-manual", "--auto-compile"), out());
        assertEquals("-Xmx2g -Dfoo=bar -javaagent:" + stable().toString().replace('\\', '/')
                + "=autoImpex=true,verbose=true,autoCompile=true", effective("tomcat.javaoptions"),
                "the options of the line written by hand are carried over");
        assertEquals(manual, Files.readString(config.resolve("local.properties.reclazz-bak")), "the original is kept");
        assertEquals(List.of(), AgentSetup.manualAgentOptions(platform, config, null, null));
    }

    @Test
    void theManualTokenIsRemovedAndEveryOtherOptionKeepsItsText() {
        assertEquals("tomcat.javaoptions=-Xmx1g \"-Dpath=a b\" --sun-misc-unsafe-memory-access=allow",
                AgentSetup.withoutReclazzAgent("tomcat.javaoptions=-Xmx1g -javaagent:\"C:/Program Files/reclazz-agent.jar=x=y\" "
                        + "\"-Dpath=a b\" --sun-misc-unsafe-memory-access=allow"));
        assertEquals("tomcat.javaoptions=-javaagent:/opt/other-agent.jar",
                AgentSetup.withoutReclazzAgent("tomcat.javaoptions=-javaagent:/opt/other-agent.jar -javaagent:/x/reclazz-agent.jar"));
        assertEquals("tomcat.javaoptions=\r", AgentSetup.withoutReclazzAgent("tomcat.javaoptions=-javaagent:/x/reclazz-agent.jar\r"));
    }

    @Test
    void anAgentInThePlatformsOwnFileIsNeverEdited() throws IOException {
        layout("");
        String platformFile = "tomcat.javaoptions=-javaagent:/x/reclazz-agent.jar\ntomcat.debugjavaoptions=\n";
        Files.writeString(platform.resolve("project.properties"), platformFile);
        assertEquals(1, run("install", hybris.toString(), "--replace-manual"), out());
        assertTrue(out().contains("project.properties"), out());
        assertEquals(platformFile, Files.readString(platform.resolve("project.properties")));
    }

    @Test
    void dryRunChangesNothing() throws IOException {
        layout("");
        assertEquals(0, run("install", hybris.toString(), "--dry-run"), out());
        assertTrue(out().contains("tomcat.debugjavaoptions=" + DEBUG_DEFAULT + " -javaagent:"), out());
        assertEquals("", Files.readString(config.resolve("local.properties")));
        assertFalse(Files.exists(stable()));
    }

    @Test
    void checkNamesEachMissingStepAndPassesOnceTheWrapperCarriesTheAgent() throws IOException {
        layout("");
        assertEquals(1, run("check", hybris.toString()));
        assertTrue(out().contains("FIX  tomcat.javaoptions has no Reclazz Java agent"), out());

        assertEquals(0, run("install", hybris.toString()), out());
        assertEquals(1, run("check", hybris.toString()));
        assertTrue(out().contains("FIX  wrapper.conf does not exist yet. Run: cd "), out());

        Path conf = Files.createDirectories(platform.resolve("tomcat/conf"));
        Path jdk = Files.createDirectories(root.resolve("jdk21"));
        Files.writeString(jdk.resolve("release"), "JAVA_VERSION=\"21.0.5\"\n");
        Files.writeString(conf.resolve("wrapper.conf"), "wrapper.java.command=" + jdk.resolve("bin/java") + "\n"
                + "wrapper.java.additional.1=-javaagent:" + stable() + "\n");
        Files.writeString(conf.resolve("wrapper-debug.conf"), "wrapper.java.additional.5=-javaagent:" + stable() + "\n");
        assertEquals(0, run("check", hybris.toString()), out());
        assertTrue(out().contains("Ready."), out());
        assertTrue(out().contains("server JDK 21"), out());

        Files.delete(stable());
        assertEquals(1, run("check", hybris.toString()));
        assertTrue(out().contains("does not exist, and the server will not start without it"), out());
    }

    @Test
    void jdk24GetsTheUnsafeFlagWhenTheWrapperNamesIt() throws IOException {
        layout("");
        Path conf = Files.createDirectories(platform.resolve("tomcat/conf"));
        Path jdk = Files.createDirectories(root.resolve("jdk25"));
        Files.writeString(jdk.resolve("release"), "JAVA_VERSION=\"25\"\n");
        Files.writeString(conf.resolve("wrapper.conf"), "wrapper.java.command=" + jdk.resolve("bin/java") + "\n");
        assertEquals(0, run("install", hybris.toString()), out());
        assertTrue(effective("tomcat.javaoptions").endsWith(" " + AgentSetup.UNSAFE_ACCESS_FLAG));
        assertTrue(out().contains("The server's JDK is 25"), out());
    }

    @Test
    void uninstallRemovesOnlyTheManagedBlock() throws IOException {
        layout("# mine\n");
        assertEquals(0, run("install", hybris.toString()), out());
        assertEquals(0, run("uninstall", hybris.toString()), out());
        assertEquals("# mine\n", Files.readString(config.resolve("local.properties")));
        assertTrue(out().contains("ant server"), out());
    }

    @Test
    void hybrisHomeIsFoundFromBelowItOrFromSetantenv() throws IOException {
        layout("");
        SetupCommand command = new SetupCommand(new PrintStream(output), Map.of("HYBRIS_BIN_DIR",
                hybris.resolve("bin").toString()), home, false, ownJar);
        assertEquals(hybris.toAbsolutePath().normalize(), command.findHybrisHome(null));
        assertEquals(hybris.toAbsolutePath().normalize(), command.findHybrisHome(hybris.toString()));
        assertNull(command.findHybrisHome(platform.toString()), "a given path must be the hybris directory itself");
        assertEquals(1, run("install", root.resolve("nowhere").toString()));
        assertTrue(out().contains("is not a SAP Commerce hybris directory"), out());
    }

    @Test
    void windowsRefusesAJarPathTheStartupOptionsCannotCarry() throws IOException {
        layout("");
        SetupCommand command = new SetupCommand(new PrintStream(output, true, StandardCharsets.UTF_8), env, home,
                true, ownJar);
        assertEquals(1, command.run(new String[]{"install", hybris.toString(), "--jar", root.resolve("Kullanıcı/reclazz-agent.jar").toString()}));
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("--jar C:/Tools/Reclazz/reclazz-agent.jar"));
        assertEquals("", Files.readString(config.resolve("local.properties")));
    }

    @Test
    void reinstallKeepsOneAgentAndUnknownOptionsAreRefused() throws IOException {
        layout("");
        assertEquals(0, run("install", hybris.toString()), out());
        assertEquals(0, run("install", hybris.toString(), "--auto-compile"), out());
        assertEquals(1, AgentSetup.jvmOptions(effective("tomcat.javaoptions")).stream()
                .filter(o -> o.startsWith("-javaagent:")).count());
        assertEquals(1, run("install", hybris.toString(), "--force"));
        assertTrue(out().contains("Unknown option --force"), out());
        assertEquals(2, run());
        assertTrue(out().contains("Usage:"), out());
    }

    @Test
    void aFailedReplaceManualPutsTheLineWrittenByHandBack() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.getFileStore(root).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class));
        String manual = "hybris.optional.config.dir=${HYBRIS_CONFIG_DIR}/opt\ntomcat.javaoptions=-javaagent:/x/reclazz-agent.jar\n";
        layout(manual);
        Path optional = Files.createDirectories(config.resolve("opt"));
        // The managed file cannot be written, so the install fails after the hand-written line was removed.
        Files.setPosixFilePermissions(optional, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertEquals(1, run("install", hybris.toString(), "--replace-manual"), out());
            assertTrue(out().contains("The line written by hand was put back."), out());
            assertEquals(manual, Files.readString(config.resolve("local.properties")));
            assertFalse(Files.exists(optional.resolve("95-local.properties")));
        } finally {
            Files.setPosixFilePermissions(optional, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void aManualLineReadAfterTheManagedFileIsRefusedUpFront() throws IOException {
        layout("hybris.optional.config.dir=${HYBRIS_CONFIG_DIR}/opt\n");
        Path later = Files.createDirectories(config.resolve("opt")).resolve("99-local.properties");
        String text = "tomcat.javaoptions=-javaagent:/x/reclazz-agent.jar\ntomcat.debugjavaoptions=\n";
        Files.writeString(later, text);
        assertEquals(1, run("install", hybris.toString(), "--replace-manual", "--dry-run"), out());
        assertTrue(out().contains("read after 95-local.properties"), out());
        assertEquals(1, run("install", hybris.toString(), "--replace-manual"), out());
        assertEquals(text, Files.readString(later));
        assertFalse(Files.exists(stable()), "nothing staged when install stops");
    }

    @Test
    void anOlderBackupIsKeptAndTheLineGetsAFreshOne() throws IOException {
        String manual = "tomcat.javaoptions=-javaagent:/x/reclazz-agent.jar\n";
        layout(manual);
        Files.writeString(config.resolve("local.properties.reclazz-bak"), "older\n");
        assertEquals(0, run("install", hybris.toString(), "--replace-manual"), out());
        assertEquals("older\n", Files.readString(config.resolve("local.properties.reclazz-bak")));
        assertEquals(manual, Files.readString(config.resolve("local.properties.reclazz-bak.1")));
    }

    @Test
    void checkCountsGeneralOptionsAndACustomJarName() throws IOException {
        layout("tomcat.generaloptions=-javaagent:/opt/reclazz-agent.jar\n");
        Path conf = Files.createDirectories(platform.resolve("tomcat/conf"));
        Files.writeString(conf.resolve("wrapper.conf"), "wrapper.java.additional.1=-javaagent:/opt/reclazz-agent.jar\n");
        Files.writeString(conf.resolve("wrapper-debug.conf"), "wrapper.java.additional.1=-javaagent:/opt/reclazz-agent.jar\n");
        run("check", hybris.toString());
        assertFalse(out().contains("has no Reclazz Java agent"), out());

        layout("");
        Path custom = root.resolve("tools/rz.jar");
        assertEquals(0, run("install", hybris.toString(), "--jar", custom.toString()), out());
        String path = custom.toString().replace('\\', '/');
        Files.writeString(conf.resolve("wrapper.conf"), "wrapper.java.additional.1=-javaagent:" + path + "\n");
        Files.writeString(conf.resolve("wrapper-debug.conf"), "wrapper.java.additional.1=-javaagent:" + path + "\n");
        assertEquals(0, run("check", hybris.toString()), out());
    }

    @Test
    void aLaterFileThatSetsTheOptionsStopsInstallAndDryRunAlike() throws IOException {
        layout("hybris.optional.config.dir=${HYBRIS_CONFIG_DIR}/opt\n");
        Path later = Files.createDirectories(config.resolve("opt")).resolve("99-local.properties");
        Files.writeString(later, "tomcat.javaoptions=-Xmx4g\n");
        assertEquals(1, run("install", hybris.toString(), "--dry-run"), out());
        assertTrue(out().contains("is read after 95-local.properties"), out());
        assertEquals(1, run("install", hybris.toString()), out());
        assertFalse(Files.exists(later.resolveSibling("95-local.properties")));
    }

    @Test
    void checkFailsOnTwoReclazzAgents() throws IOException {
        layout("tomcat.generaloptions=-javaagent:/opt/reclazz-agent.jar\n");
        assertEquals(0, run("install", hybris.toString(), "--replace-manual"), out());
        Files.writeString(config.resolve("local.properties"),
                Files.readString(config.resolve("local.properties")) + "tomcat.generaloptions=-javaagent:/opt/reclazz-agent.jar\n");
        assertEquals(1, run("check", hybris.toString()));
        assertTrue(out().contains("Reclazz Java agents; exactly one is needed"), out());
    }
}
