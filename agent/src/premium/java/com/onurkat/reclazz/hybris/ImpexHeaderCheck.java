/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.hybris;

import com.onurkat.reclazz.ui.StatusReporter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Calls HAC on individual headers and their preceding macro definitions, without giving it data rows or executable directives. */
final class ImpexHeaderCheck {
    private static final int MAX_BYTES = 256 * 1024;
    private static final Pattern OPERATION = Pattern.compile("(?i)^(?:INSERT_UPDATE|INSERT|UPDATE|REMOVE)\\s+.+");
    private static final Pattern EXTENSION = Pattern.compile("(?i)(?:^|[\\[,;])\\s*(?:translator|cellDecorator|processor)\\s*=");
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean missingReported = new AtomicBoolean();

    void check(Path file, Supplier<Object> context) {
        if (!Files.isRegularFile(file) || !active.compareAndSet(false, true)) return;
        FutureTask<String> call = new FutureTask<>(() -> {
            if (Files.size(file) > MAX_BYTES) return null;
            byte[] bytes;
            try (var input = Files.newInputStream(file)) { bytes = input.readNBytes(MAX_BYTES + 1); }
            if (bytes.length > MAX_BYTES) return null;
            String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            Object owner = context.get();
            if (owner == null) return null;
            ClassLoader loader = owner.getClass().getClassLoader();
            try {
                Class<?> facade = Class.forName("de.hybris.platform.hac.facade.HacImpexFacade", false, loader);
                Class<?> mode = Class.forName("de.hybris.platform.impex.enums.ImpExValidationModeEnum", false, loader);
                var validate = facade.getMethod("validateScript", byte[].class, String.class, mode, boolean.class);
                Object strict = mode.getField("IMPORT_STRICT").get(null);
                Object hac = facade.getConstructor().newInstance();
                // Each worker is fresh and non-inheriting. Use the same master tenant as
                // native ImpEx import; the first observed Spring context can be global.
                Thread.currentThread().setContextClassLoader(loader);
                if (!com.onurkat.reclazz.platform.PlatformTenant.ensureActive(loader)) return null;
                return firstError(content, header -> {
                    Object result = validate.invoke(hac, header, "UTF-8", strict, false);
                    if ((boolean) result.getClass().getMethod("isValid").invoke(result)) return null;
                    return (String) result.getClass().getMethod("getMessage").invoke(result);
                });
            } catch (ClassNotFoundException missing) {
                if (missingReported.compareAndSet(false, true))
                    StatusReporter.detail("ImpEx header checks unavailable: HAC validation classes are absent.");
                return null;
            }
        });
        // The watcher already debounces saves by path. Even a native call that ignores an
        // interrupt can occupy at most one worker and cannot publish a late warning.
        Thread worker = new Thread(null, () -> {
            try { call.run(); } finally { active.set(false); }
        }, "reclazz-impex-headers", 0, false);
        worker.setDaemon(true);
        try {
            worker.start();
            String error = call.get(2, TimeUnit.SECONDS);
            if (error != null) StatusReporter.warn("ImpEx header " + file.getFileName() + ", " + error);
        } catch (TimeoutException timeout) {
            call.cancel(true);
            StatusReporter.detail("ImpEx header check timed out.");
        } catch (InterruptedException interrupted) {
            call.cancel(true);
            Thread.currentThread().interrupt();
        } catch (ExecutionException unavailable) {
            StatusReporter.detail("ImpEx header check unavailable: " + unavailable.getCause().getClass().getSimpleName());
        }
    }

    @FunctionalInterface
    interface Validator { String validate(byte[] header) throws Exception; }

    private static final Pattern MACRO = Pattern.compile("\\$[A-Za-z_][A-Za-z0-9_.-]*");
    private static final Pattern DEFINITION = Pattern.compile("^(" + MACRO.pattern() + ")[ \\t]*=(.*)$");
    private static final Pattern CONDITION = Pattern.compile("(?i)^#%\\s*(if|endif)\\s*:.*$");

    static String firstError(String content, Validator validator) throws Exception {
        String[] lines = content.split("\\r\\n|\\r|\\n", -1);
        StringBuilder definitions = new StringBuilder();
        Map<String, String> values = new HashMap<>();
        boolean quoted = false;
        int depth = 0;
        for (int i = 0; i < lines.length; i++) {
            if (Thread.currentThread().isInterrupted()) return null;
            int lineNumber = i + 1;
            String line = lines[i].strip();
            if (i == 0 && line.startsWith("\uFEFF")) line = line.substring(1).stripLeading();
            if (!quoted && (line.startsWith("#%") || line.startsWith("\"#%"))) {
                String directive = line.startsWith("\"") ? line.substring(1) : line;
                var condition = CONDITION.matcher(directive);
                if (condition.matches()) {
                    if (condition.group(1).equalsIgnoreCase("if")) depth++;
                    else if (depth > 0) depth--;
                }
                continue;
            }
            if (!quoted && line.startsWith("#")) continue;
            StringBuilder logical = new StringBuilder(line);
            while (!logical.isEmpty() && logical.charAt(logical.length() - 1) == '\\') {
                if (++i == lines.length) return null;
                logical.setLength(logical.length() - 1);
                logical.append(lines[i].stripTrailing());
            }
            line = logical.toString();
            boolean inCell = quoted;
            if ((line.chars().filter(c -> c == '"').count() & 1) != 0) quoted = !quoted;
            if (inCell) continue;
            var definition = DEFINITION.matcher(line);
            if (definition.matches()) {
                String name = definition.group(1);
                if (depth == 0 && line.indexOf('"') < 0) {
                    values.put(name, definition.group(2));
                    definitions.append(line).append('\n');
                } else {
                    // A conditional or quoted redefinition makes the previous value uncertain.
                    values.remove(name);
                }
                continue;
            }
            if (depth != 0 || !OPERATION.matcher(line).matches() || line.indexOf('"') >= 0) continue;
            String expanded = checkableHeader(line, values);
            if (expanded == null || expanded.indexOf('@') >= 0 || EXTENSION.matcher(expanded).find()) continue;
            String error = validator.validate((definitions.toString() + line + "\n").getBytes(StandardCharsets.UTF_8));
            if (error != null) {
                String message = error.replaceAll("[\\p{Cntrl}]+", " ").strip();
                return "line " + lineNumber + ": " + message.substring(0, Math.min(message.length(), 240));
            }
        }
        return null;
    }

    // Only preflight the safety boundary here. HAC receives the original definitions and
    // references and does the actual expansion and validation. Cycles and unknowns stay quiet.
    private static String checkableHeader(String line, Map<String, String> values) {
        for (int round = 0; line.indexOf('$') >= 0; round++) {
            if (round == 32 || Thread.currentThread().isInterrupted()) return null;
            var references = MACRO.matcher(line);
            StringBuilder next = new StringBuilder();
            int last = 0;
            while (references.find()) {
                String value = values.get(references.group());
                if (value == null || next.length() + references.start() - last + value.length() > MAX_BYTES) return null;
                next.append(line, last, references.start()).append(value);
                last = references.end();
            }
            if (last == 0 || next.length() + line.length() - last > MAX_BYTES) return null;
            line = next.append(line, last, line.length()).toString();
        }
        return line;
    }
}
