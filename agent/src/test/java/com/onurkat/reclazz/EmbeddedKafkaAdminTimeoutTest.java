/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbeddedKafkaAdminTimeoutTest {
    private static final Pattern CONSTRUCTOR = Pattern.compile(
            "\\bnew\\s+(?:org\\.springframework\\.kafka\\.test\\.)?EmbeddedKafka\\w*Broker\\s*\\(");
    private static final Pattern CONFIGURED = Pattern.compile("\\)\\s*\\.adminTimeout\\(\\s*60\\s*\\)\\s*;");

    @Test void allEmbeddedBrokersSetTheAdminTimeoutAtConstruction() throws Exception {
        Path src = AgentSources.root().getParent().getParent();
        var missing = new ArrayList<Path>();
        for (String sourceSet : List.of("test", "rabbitTest", "modernMessagingTest")) {
            try (var files = Files.walk(src.resolve(sourceSet).resolve("java"))) {
                for (Path path : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String source = Files.readString(path);
                    var constructor = CONSTRUCTOR.matcher(source);
                    while (constructor.find()) {
                        int end = source.indexOf(';', constructor.end());
                        if (end < 0 || !CONFIGURED.matcher(source.substring(constructor.end(), end + 1)).find()) {
                            missing.add(src.relativize(path));
                        }
                    }
                }
            }
        }
        assertTrue(missing.isEmpty(), () -> "Embedded brokers missing a 60 s admin timeout: " + missing);
    }
}
