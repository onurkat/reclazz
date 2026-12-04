/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The published agent jar itself, run with {@code java -jar}: the manifest's Main-Class must reach the SAP Commerce
 * setup, and install must copy that very jar to the fixed path the server's properties name.
 */
class AgentJarSetupCommandTest {
    @TempDir Path root;

    private String run(Path home, String... args) throws Exception {
        Path jar = Path.of(System.getProperty("reclazz.agent.jar"));
        List<String> command = new java.util.ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-jar", jar.toString()));
        command.addAll(List.of(args));
        Path log = root.resolve("out-" + System.nanoTime() + ".log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "java -jar did not finish");
        String output = Files.readString(log, StandardCharsets.UTF_8);
        return process.exitValue() + "\n" + output;
    }

    @Test
    void javaDashJarInstallsTheJarItIsRunFrom() throws Exception {
        Path hybris = root.resolve("hybris");
        Path platform = Files.createDirectories(hybris.resolve("bin/platform"));
        Path config = Files.createDirectories(hybris.resolve("config"));
        Files.writeString(platform.resolve("project.properties"), "tomcat.javaoptions=\ntomcat.debugjavaoptions=-Xdebug\n");
        Files.writeString(config.resolve("local.properties"), "");
        Path home = Files.createDirectories(root.resolve("home"));

        String help = run(home, "--help");
        assertTrue(help.startsWith("0\n") && help.contains("java -jar reclazz-agent.jar install"), help);

        String install = run(home, "install", hybris.toString(), "--auto-compile");
        assertTrue(install.startsWith("0\n"), install);
        Path staged = home.resolve(".reclazz/agent/reclazz-agent.jar");
        assertArrayEquals(Files.readAllBytes(Path.of(System.getProperty("reclazz.agent.jar"))), Files.readAllBytes(staged));
        String local = Files.readString(config.resolve("local.properties"));
        assertTrue(local.contains("tomcat.debugjavaoptions=-Xdebug -javaagent:" + staged.toString().replace('\\', '/')
                + "=autoCompile=true"), local);

        String check = run(home, "check", hybris.toString());
        assertTrue(check.startsWith("1\n") && check.contains("wrapper.conf does not exist yet"), check);
    }
}
