/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.spring.xml;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The committed record of which generated saves apply live and which report a restart. Any
 * change fails until the record is updated on purpose: a save that stops applying live is a
 * regression, one that starts applying live is progress to keep. Update with
 * {@code RECLAZZ_UPDATE_ORACLE_BASELINE=1 ./gradlew :agent:unitTest --tests '*RestartOracle*'}.
 */
final class RestartBaseline {
    private RestartBaseline() { }

    static final Path DIRECTORY = Path.of("src", "test", "resources", "restart-oracle");

    static void compare(String kind, String inventory) throws Exception {
        Path file = DIRECTORY.resolve(kind + ".tsv");
        if ("1".equals(System.getenv("RECLAZZ_UPDATE_ORACLE_BASELINE"))) {
            Files.createDirectories(DIRECTORY);
            Files.writeString(file, inventory);
            return;
        }
        if (!Files.isRegularFile(file)) fail("No restart-oracle baseline at " + file.toAbsolutePath() + "; create it with RECLAZZ_UPDATE_ORACLE_BASELINE=1");
        Map<String, String> before = parse(Files.readString(file)), now = parse(inventory);
        List<String> regressions = new ArrayList<>(), progress = new ArrayList<>(), unknown = new ArrayList<>();
        for (var entry : now.entrySet()) {
            String was = before.get(entry.getKey());
            if (was == null) unknown.add(entry.getValue() + "  " + entry.getKey());
            else if (!was.equals(entry.getValue())) (was.equals("LIVE") ? regressions : progress).add(was + " -> " + entry.getValue() + "  " + entry.getKey());
        }
        for (String name : before.keySet()) if (!now.containsKey(name)) unknown.add("removed  " + name);
        if (regressions.isEmpty() && progress.isEmpty() && unknown.isEmpty()) return;
        fail("The " + kind + " restart inventory changed; update the baseline if this is intended.\n"
                + (regressions.isEmpty() ? "" : "No longer live:\n  " + String.join("\n  ", regressions) + "\n")
                + (progress.isEmpty() ? "" : "Changed verdict:\n  " + String.join("\n  ", progress) + "\n")
                + (unknown.isEmpty() ? "" : "Cases not in the baseline:\n  " + String.join("\n  ", unknown) + "\n"));
    }

    static Map<String, String> parse(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            if (line.isBlank()) continue;
            int tab = line.indexOf('\t');
            out.put(line.substring(tab + 1), line.substring(0, tab));
        }
        return out;
    }
}
