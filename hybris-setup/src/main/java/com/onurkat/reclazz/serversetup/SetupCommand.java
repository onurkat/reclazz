/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.serversetup;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * {@code java -jar reclazz-agent.jar install|uninstall|check [HYBRIS_HOME]}: the SAP Commerce setup that IntelliJ
 * IDEA's Install Java Agent does, for a terminal, a server without IntelliJ, or an AI assistant. It writes the same
 * managed block through the same code ({@link AgentSetup}), so the plugin recognizes and manages the result.
 */
public final class SetupCommand {
    private final PrintStream out;
    private final Map<String, String> env;
    private final Path userHome;
    private final boolean windows;
    private final Path ownJar;

    SetupCommand(PrintStream out, Map<String, String> env, Path userHome, boolean windows, Path ownJar) {
        this.out = out;
        this.env = env;
        this.userHome = userHome;
        this.windows = windows;
        this.ownJar = ownJar;
    }

    public static void main(String[] args) {
        Path own;
        try {
            own = Path.of(SetupCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException | RuntimeException e) {
            own = null;
        }
        SetupCommand command = new SetupCommand(System.out, System.getenv(), Path.of(System.getProperty("user.home")),
                java.io.File.separatorChar == '\\', own);
        System.exit(command.run(args));
    }

    static final String USAGE = String.join("\n",
            "Reclazz Java agent for SAP Commerce development servers.",
            "",
            "Usage:",
            "  java -jar reclazz-agent.jar install [HYBRIS_HOME] [--auto-compile] [--replace-manual] [--ant]",
            "  java -jar reclazz-agent.jar check [HYBRIS_HOME]",
            "  java -jar reclazz-agent.jar uninstall [HYBRIS_HOME]",
            "",
            "HYBRIS_HOME is your installation's hybris directory. Without it, the current directory and the",
            "HYBRIS_BIN_DIR variable set by setantenv are searched.",
            "",
            "install         copies this jar to ~/.reclazz/agent/reclazz-agent.jar and appends the Java agent to",
            "                tomcat.javaoptions and tomcat.debugjavaoptions in the properties file the server reads",
            "                last, keeping their current values. The file is backed up first.",
            "  --auto-compile  compile each saved Java file, so a Java edit needs no ant build",
            "  --replace-manual  move a -javaagent line you wrote by hand into the managed block, keeping its options",
            "  --ant           run ant server afterwards, which copies the options into wrapper.conf",
            "  --jar PATH      keep the Java agent jar at PATH instead of ~/.reclazz/agent/reclazz-agent.jar",
            "  --dry-run       print what install would write and change nothing",
            "check           reports whether the server will start with the Java agent, and what to do if not",
            "uninstall       removes the managed block; run ant server and restart afterwards",
            "",
            "Development servers only. Guide: https://reclazz.com/docs/reference/sap-commerce/");

    int run(String[] args) {
        List<String> rest = new ArrayList<>(Arrays.asList(args));
        if (rest.isEmpty() || rest.contains("--help") || rest.contains("-h") || rest.get(0).equals("help")) {
            out.println(USAGE);
            return rest.isEmpty() ? 2 : 0;
        }
        String action = rest.remove(0);
        boolean autoCompile = rest.remove("--auto-compile");
        boolean replaceManual = rest.remove("--replace-manual");
        boolean runAnt = rest.remove("--ant");
        boolean dryRun = rest.remove("--dry-run");
        Path jarOverride = null;
        int jarFlag = rest.indexOf("--jar");
        if (jarFlag >= 0) {
            if (jarFlag + 1 >= rest.size()) return fail("--jar needs a path.");
            jarOverride = Path.of(rest.remove(jarFlag + 1)).toAbsolutePath().normalize();
            rest.remove(jarFlag);
        }
        for (String unknown : rest) {
            if (unknown.startsWith("-")) return fail("Unknown option " + unknown + ". Run with --help for the usage.");
        }
        if (rest.size() > 1) return fail("Expected one HYBRIS_HOME, got " + rest + ".");
        Path hybrisHome = findHybrisHome(rest.isEmpty() ? null : rest.get(0));
        if (hybrisHome == null) {
            return fail(rest.isEmpty()
                    ? "No SAP Commerce installation found from here. Pass your hybris directory: "
                      + "java -jar reclazz-agent.jar " + action + " /path/to/hybris"
                    : rest.get(0) + " is not a SAP Commerce hybris directory (no bin/platform and config inside).");
        }
        String override = optOverride();
        if (override != null) {
            out.println("Using HYBRIS_OPT_CONFIG_DIR=" + override + ". IntelliJ IDEA sees the same file only when it "
                    + "is started with that variable too.");
        }
        try {
            return switch (action) {
                case "install" -> install(hybrisHome, autoCompile, replaceManual, runAnt, dryRun, jarOverride);
                case "uninstall" -> uninstall(hybrisHome);
                case "check" -> check(hybrisHome);
                default -> fail("Unknown command " + action + ". Run with --help for the usage.");
            };
        } catch (RuntimeException e) {
            return fail("Stopped: " + e.getMessage());
        }
    }

    /** The {@code hybris} directory: given, or found from the working directory or setantenv's HYBRIS_BIN_DIR. */
    Path findHybrisHome(String given) {
        List<Path> starts = new ArrayList<>();
        if (given != null) starts.add(Path.of(given));
        else {
            starts.add(Path.of("").toAbsolutePath());
            String bin = env.get("HYBRIS_BIN_DIR");
            if (bin != null && !bin.isBlank()) starts.add(Path.of(bin));
        }
        for (Path start : starts) {
            for (Path dir = start.toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
                if (Files.isDirectory(dir.resolve("bin/platform")) && Files.isDirectory(dir.resolve("config"))) return dir;
                if (given != null) break;
            }
        }
        return null;
    }

    private String optOverride() {
        String value = env.get("HYBRIS_OPT_CONFIG_DIR");
        return value == null || value.isBlank() ? null : value;
    }

    // ---- install ----------------------------------------------------------------------------------------------

    private int install(Path hybrisHome, boolean autoCompile, boolean replaceManual, boolean runAnt, boolean dryRun,
                        Path jarOverride) {
        Path platform = hybrisHome.resolve("bin/platform");
        Path config = hybrisHome.resolve("config");
        String override = optOverride();
        Path jar = jarOverride != null ? jarOverride : userHome.resolve(".reclazz/agent/reclazz-agent.jar");
        if (windows && needsAsciiPath(jar)) {
            return fail("The Java agent path " + jar + " contains a character the server's startup options cannot "
                    + "carry (non-ASCII or '='). Choose another place: --jar C:/Tools/Reclazz/reclazz-agent.jar");
        }
        String malformed = AgentSetup.malformedBlock(config, override);
        if (malformed != null) return fail(malformed);
        List<AgentSetup.ManualOption> manual = AgentSetup.manualAgentOptions(platform, config, null, override);
        // A line moved into the managed block keeps the Java agent options it was written with.
        String carried = replaceManual ? carriedOptions(manual) : "";
        String agentArg = agentArgument(jar, carried, autoCompile, platform);
        String stop = AgentSetup.laterLayerOverride(config, override);
        if (stop != null) {
            // Checked first: no install, with or without --replace-manual, can win over that file.
        } else if (!manual.isEmpty() && !replaceManual) {
            stop = "A Reclazz -javaagent is already written by hand at " + manual.get(0).location() + ".\n"
                    + "Add --replace-manual to move it into the managed block, or remove it yourself. "
                    + "No files were changed.";
        } else if (!manual.isEmpty()) {
            stop = AgentSetup.cannotTakeOver(platform, config, override, manual);
        }
        if (dryRun) {
            out.println("Dry run, nothing changed.");
            out.println("Java agent jar: " + jar);
            if (stop != null) return fail("Install would stop: " + stop);
            if (!manual.isEmpty()) {
                out.println("Install would first remove the Java agent written by hand at " + manual.get(0).location() + ".");
            }
            out.println(AgentSetup.preview(platform, config, agentArg, override, replaceManual));
            return 0;
        }
        if (stop != null) return fail(stop);
        try {
            stageJar(jar);
        } catch (IOException e) {
            return fail("Could not put the Java agent jar at " + jar + ": " + e.getMessage());
        }
        String remedy = "Remove the manual Java agent option, or rerun with --replace-manual; no files were changed.";
        AgentSetup.Result result = manual.isEmpty()
                ? AgentSetup.installConfiguration(platform, config, agentArg, override, remedy, null)
                : AgentSetup.replaceManualAndInstall(platform, config, agentArg, override, remedy);
        if (!result.ok()) return fail(result.message());
        if (!manual.isEmpty()) out.println(result.message());
        AgentSetup.removeLegacyWrapperBlocks(platform);
        Path target = PropertyLayers.targetFile(config, override);
        out.println("Java agent jar: " + jar);
        out.println("Wrote the Java agent to " + target
                + (PropertyLayers.writesIntoUserFile(config, override)
                ? " (backup: " + target.getFileName() + ".reclazz-bak). It holds a path specific to this machine, "
                  + "so keep it out of version control."
                : "."));
        out.println("  " + AgentSetup.JAVA_OPTIONS + "="
                + PropertyLayers.effectiveValue(platform, config, AgentSetup.JAVA_OPTIONS, false, override));
        out.println("  " + AgentSetup.DEBUG_JAVA_OPTIONS + "="
                + PropertyLayers.effectiveValue(platform, config, AgentSetup.DEBUG_JAVA_OPTIONS, false, override));
        Integer jdk = AgentSetup.platformJdkFeature(platform);
        if (jdk == null && !runAnt) {
            out.println("The server's JDK is not known yet (no tomcat/conf/wrapper.conf). If it is JDK 24 or newer, "
                    + "run install again after ant server so the flag that JDK needs is added.");
        } else if (jdk >= 24) {
            out.println("The server's JDK is " + jdk + ", so " + AgentSetup.UNSAFE_ACCESS_FLAG
                    + " was added too: appending an enum constant needs it.");
        }
        if (runAnt) {
            int ant = runAntServer(platform);
            if (ant != 0) return fail("ant server failed (exit " + ant + "). The properties are written; fix the "
                    + "build and run ant server again.");
            // The first ant server names the server's JDK; when that JDK needs the Unsafe flag, add it now.
            Integer known = AgentSetup.platformJdkFeature(platform);
            if (jdk == null && known != null && known >= 24) {
                out.println("The server's JDK is " + known + ", so " + AgentSetup.UNSAFE_ACCESS_FLAG
                        + " is added and ant server runs once more.");
                AgentSetup.Result again = AgentSetup.installConfiguration(platform, config,
                        agentArgument(jar, carried, autoCompile, platform), override, remedy, null);
                if (!again.ok()) return fail(again.message());
                ant = runAntServer(platform);
                if (ant != 0) return fail("ant server failed (exit " + ant + "). Run it again after fixing the build.");
            }
            out.println();
            return check(hybrisHome);
        }
        out.println();
        out.println("Next:");
        out.println("  1. Regenerate the wrapper configuration: " + antCommand(platform));
        out.println("  2. Start the server: " + (windows ? "hybrisserver.bat" : "./hybrisserver.sh")
                + " and wait for \"Reclazz is active. Watching for changes...\"");
        out.println("  Check at any time: " + selfCommand(jar) + " check " + quote(hybrisHome.toString()));
        return 0;
    }

    /** The options of the hand-written Java agent, preferring the normal start's line. */
    static String carriedOptions(List<AgentSetup.ManualOption> manual) {
        for (AgentSetup.ManualOption option : manual) {
            if (option.key().equals(AgentSetup.JAVA_OPTIONS)) return option.options();
        }
        return manual.isEmpty() ? "" : manual.get(0).options();
    }

    private static String quote(String text) {
        return "\"" + text + "\"";
    }

    /** How to run this jar again, with its real path. */
    private String selfCommand(Path jar) {
        Path self = ownJar != null && Files.isRegularFile(ownJar) ? ownJar : jar;
        return self == null ? "java -jar reclazz-agent.jar" : "java -jar " + quote(self.toString());
    }

    private String agentArgument(Path jar, String carried, boolean autoCompile, Path platform) {
        String path = AgentSetup.propertiesPath(jar);
        List<String> options = new ArrayList<>();
        for (String option : carried.split(",")) {
            if (!option.isBlank() && !(autoCompile && option.startsWith("autoCompile="))) options.add(option);
        }
        if (autoCompile) options.add("autoCompile=true");
        String arg = AgentSetup.agentArgument(options.isEmpty() ? path : path + "=" + String.join(",", options));
        Integer jdk = AgentSetup.platformJdkFeature(platform);
        return jdk != null && jdk >= 24 ? arg + " " + AgentSetup.UNSAFE_ACCESS_FLAG : arg;
    }

    static boolean needsAsciiPath(Path path) {
        return path.toString().chars().anyMatch(c -> c >= 128 || c == '=');
    }

    /**
     * Copy this jar to {@code target} unless it is already there with the same bytes. Through a temporary file and a
     * move, so a server running against the old jar keeps its own file.
     */
    void stageJar(Path target) throws IOException {
        if (ownJar == null || !Files.isRegularFile(ownJar)) {
            if (Files.isRegularFile(target)) return;
            throw new IOException("run this command from the reclazz-agent.jar file");
        }
        if (Files.isRegularFile(target) && (Files.isSameFile(ownJar, target) || sameBytes(ownJar, target))) return;
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.copy(ownJar, temporary, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (java.nio.file.AccessDeniedException e) {
            throw new IOException(windows
                    ? "the file is in use. Stop the SAP Commerce server that runs with it, then try again."
                    : "no permission to write there. Choose another place with --jar.", e);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static boolean sameBytes(Path first, Path second) throws IOException {
        return Files.size(first) == Files.size(second) && Arrays.equals(digest(first), digest(second));
    }

    private static byte[] digest(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int read; (read = in.read(buffer)) > 0; ) md.update(buffer, 0, read);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private String antCommand(Path platform) {
        return windows ? "cd /d \"" + platform + "\" && setantenv.bat && ant server"
                : "cd \"" + platform + "\" && . ./setantenv.sh && ant server";
    }

    /** {@code ant server} the way SAP Commerce documents it: the platform's setantenv first. */
    private int runAntServer(Path platform) {
        out.println("Running ant server in " + platform + " ...");
        List<String> command = windows ? List.of("cmd.exe", "/c", "setantenv.bat && ant server")
                : List.of("/bin/bash", "-c", ". ./setantenv.sh && ant server");
        try {
            Process process = new ProcessBuilder(command).directory(platform.toFile()).inheritIO().start();
            return process.waitFor();
        } catch (IOException e) {
            out.println("Could not start ant: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }

    // ---- uninstall --------------------------------------------------------------------------------------------

    private int uninstall(Path hybrisHome) {
        Path platform = hybrisHome.resolve("bin/platform");
        AgentSetup.Result result = AgentSetup.uninstall(platform, hybrisHome.resolve("config"), optOverride());
        if (!result.ok()) return fail(result.message());
        out.println(result.message().replace("Restart the server to apply.",
                "Run " + antCommand(platform) + ", then restart the server."));
        return 0;
    }

    // ---- check ------------------------------------------------------------------------------------------------

    /** Every problem that would keep the Java agent out of the next server start, with its fix. */
    int check(Path hybrisHome) {
        Path platform = hybrisHome.resolve("bin/platform");
        Path config = hybrisHome.resolve("config");
        String override = optOverride();
        List<String> problems = new ArrayList<>();
        out.println("SAP Commerce: " + hybrisHome);
        out.println("Properties file read last: " + PropertyLayers.managedFile(config, override));
        String malformed = AgentSetup.malformedBlock(config, override);
        if (malformed != null) problems.add(malformed);
        boolean managed = AgentSetup.isInstalled(config, override);
        List<AgentSetup.ManualOption> manual = AgentSetup.manualAgentOptions(platform, config, null, override);
        // The jar the managed block names counts whatever its file name (install --jar), like the plugin's own check.
        String managedValue = managed ? PropertyLayers.readProperty(PropertyLayers.managedFile(config, override),
                AgentSetup.JAVA_OPTIONS, false) : null;
        String managedJar = managedValue == null ? null : AgentSetup.parseAgentJarPath(managedValue);
        String jarPath = null;
        for (String key : List.of(AgentSetup.JAVA_OPTIONS, AgentSetup.DEBUG_JAVA_OPTIONS)) {
            // Both starts carry tomcat.generaloptions, so an agent written there starts too (as the plugin's check reads it).
            String general = PropertyLayers.effectiveValue(platform, config, "tomcat.generaloptions", false, override);
            String value = general + " " + PropertyLayers.effectiveValue(platform, config, key, false, override);
            String jar = null;
            int agents = 0;
            for (String option : AgentSetup.jvmOptions(value)) {
                String found = AgentSetup.reclazzAgentJar(option, managedJar);
                if (found != null) { jar = found; agents++; }
            }
            if (agents > 1) {
                problems.add(key + " starts " + agents + " Reclazz Java agents; exactly one is needed. Remove the one "
                        + "written by hand, or run install with --replace-manual.");
            }
            if (jar == null) {
                problems.add(key + " has no Reclazz Java agent. Run: " + selfCommand(null) + " install "
                        + quote(hybrisHome.toString()));
            } else {
                jarPath = jar;
                out.println("ok   " + key + " starts the Java agent " + jar);
            }
        }
        if (managed) out.println("ok   written by Reclazz (managed block)");
        else if (!manual.isEmpty()) out.println("ok   written by hand at " + manual.get(0).location());
        if (jarPath != null && !Files.isRegularFile(Path.of(jarPath))) {
            problems.add("The Java agent jar " + jarPath + " does not exist, and the server will not start without it. "
                    + "Download it there: curl -fL --create-dirs -o \"" + jarPath + "\" "
                    + "https://github.com/onurkat/reclazz/releases/latest/download/reclazz-agent.jar");
        }
        for (String drifted : AgentSetup.driftedProperties(platform, config, override)) {
            problems.add(drifted + " changed in your own files after Reclazz copied it, and the managed block "
                    + "still overrides it with the old value. Run install again to pick up the new value.");
        }
        Path conf = platform.resolve("tomcat/conf");
        for (String name : List.of("wrapper.conf", "wrapper-debug.conf")) {
            Path file = conf.resolve(name);
            try {
                if (!Files.isRegularFile(file)) {
                    problems.add(name + " does not exist yet. Run: " + antCommand(platform));
                } else if (!mentionsAgent(Files.readString(file), jarPath)) {
                    problems.add(name + " has no Java agent: it was generated before the properties changed. Run: "
                            + antCommand(platform));
                } else {
                    out.println("ok   " + name + " starts the Java agent");
                }
            } catch (IOException e) {
                problems.add("Cannot read " + file + ": " + e.getMessage());
            }
        }
        Integer jdk = AgentSetup.platformJdkFeature(platform);
        if (jdk != null) {
            out.println("ok   server JDK " + jdk);
            if (jdk >= 24 && jarPath != null && !PropertyLayers.effectiveValue(platform, config,
                    AgentSetup.JAVA_OPTIONS, false, override).contains(AgentSetup.UNSAFE_ACCESS_FLAG)) {
                problems.add("The server runs JDK " + jdk + " and its options lack " + AgentSetup.UNSAFE_ACCESS_FLAG
                        + ", which appending an enum constant needs. Run install again.");
            }
        }
        if (problems.isEmpty()) {
            out.println("Ready. Start the server and wait for \"Reclazz is active. Watching for changes...\".");
            return 0;
        }
        for (String problem : problems) out.println("FIX  " + problem);
        return 1;
    }

    /** Whether a generated wrapper config starts this Java agent: by its path, or by the usual file name. */
    static boolean mentionsAgent(String wrapperConf, String jarPath) {
        String text = wrapperConf.replace('\\', '/');
        return text.contains("reclazz-agent") || jarPath != null && text.contains(jarPath.replace('\\', '/'));
    }

    private int fail(String message) {
        out.println(message);
        return 1;
    }
}
