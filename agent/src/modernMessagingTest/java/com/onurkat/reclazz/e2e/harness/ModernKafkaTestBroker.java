/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e.harness;

import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.EmbeddedKafkaZKBroker;

public final class ModernKafkaTestBroker {
    private ModernKafkaTestBroker() {}

    public static EmbeddedKafkaBroker create(int partitions, String... topics) {
        // Topic creation also waits for the controller on a busy CI host.
        return new EmbeddedKafkaZKBroker(1, false, partitions, topics).adminTimeout(60);
    }
}
