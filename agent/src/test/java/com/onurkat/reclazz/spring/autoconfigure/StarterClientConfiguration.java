/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.spring.autoconfigure;

import com.onurkat.reclazz.spring.ImmutablePropertiesBootTwoTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * An application's own starter: its package says "autoconfigure", but it is
 * not Spring's, so a bean it built from changed properties is still named.
 */
@Configuration(proxyBeanMethods = false)
public class StarterClientConfiguration {

    public static class StarterClient {
        final String url;
        StarterClient(String url) { this.url = url; }
    }

    @Bean
    public StarterClient starterClient(ImmutablePropertiesBootTwoTest.Mutable properties) {
        return new StarterClient(properties.getUrl());
    }
}
