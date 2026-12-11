/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Map;

final class NumericOptions {
    private record Range(long min, long max) { }
    private static final Range CURSOR = new Range(0, Long.MAX_VALUE);
    private static final Map<String, Range> RANGES = Map.of(
            "port", new Range(1, 65535), "timeoutMs", new Range(1, 60000),
            "limit", new Range(1, 100), "afterCursor", CURSOR, "sinceCursor", CURSOR);

    private NumericOptions() { }

    static boolean recognizes(String key) { return RANGES.containsKey(key); }

    static String decimal(String key, JsonElement input) {
        if (!input.isJsonPrimitive() || !input.getAsJsonPrimitive().isNumber()
                || input.getAsString().length() > 4096) return null;
        try {
            long value = input.getAsBigDecimal().longValueExact();
            Range range = RANGES.get(key);
            return value >= range.min() && value <= range.max() ? Long.toString(value) : null;
        } catch (NumberFormatException | ArithmeticException invalid) {
            return null;
        }
    }

    static void describe(JsonObject properties) {
        for (var entry : RANGES.entrySet()) {
            String name = entry.getKey();
            if (!properties.has(name)) continue;
            var text = properties.getAsJsonObject(name);
            var union = new JsonObject();
            union.add("description", text.remove("description"));
            if (!text.has("pattern")) text.addProperty("pattern",
                    name.equals("port") ? "^ *[+]?[0-9]+ *$" : "^[+]?[0-9]+$");
            var integer = new JsonObject();
            integer.addProperty("type", "integer");
            integer.addProperty("minimum", entry.getValue().min());
            integer.addProperty("maximum", entry.getValue().max());
            var choices = new JsonArray();
            choices.add(integer);
            choices.add(text);
            union.add("oneOf", choices);
            properties.add(name, union);
        }
    }
}
