/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.hybris;

import com.onurkat.reclazz.ui.StatusReporter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ImpexHeaderCheckTest {
    @Test void validHeadersAreCheckedWithoutGivingHacAnyRows() throws Exception {
        List<String> headers = new ArrayList<>();
        String result = ImpexHeaderCheck.firstError("INSERT_UPDATE Title;code[unique=true]\n;private-row\nUPDATE User;uid",
                header -> { headers.add(new String(header, StandardCharsets.UTF_8)); return null; });
        assertNull(result);
        assertEquals(List.of("INSERT_UPDATE Title;code[unique=true]\n", "UPDATE User;uid\n"), headers);
    }

    @Test void unknownQualifierUsesPhysicalLineAndNativeMessage() throws Exception {
        String text = "# change\r\nUPDATE Title;code\r\n;row\r\nUPDATE Title;missing";
        assertEquals("line 4: unknown attribute 'missing'", ImpexHeaderCheck.firstError(text,
                header -> new String(header, StandardCharsets.UTF_8).contains("missing") ? "unknown attribute 'missing'" : null));
    }

    private List<String> scripts(String file) throws Exception {
        var sent = new ArrayList<String>();
        assertNull(ImpexHeaderCheck.firstError(file, bytes -> {
            sent.add(new String(bytes, StandardCharsets.UTF_8));
            return null;
        }));
        return sent;
    }

    @Test void nativeValidatorReceivesOnlyPrecedingDefinitionsAndHeader() throws Exception {
        String first = "$type=Title\n$key=code[unique=true]\n";
        String header = "INSERT_UPDATE $type;$key\n";
        assertEquals(List.of(first + header, first + "$next=name\nUPDATE Title;$next\n"),
                scripts(first + header + ";\"quoted data\"\n$next=name\nUPDATE Title;$next"));
    }

    @Test void continuedDefinitionsAndHeadersKeepOriginalErrorLine() throws Exception {
        String file = "$key=co\\\r\nde\r\n;row\r\nUPDATE Title;$key;\\\r\nmissing\r\n";
        assertEquals("line 4: unknown attribute", ImpexHeaderCheck.firstError(file, bytes -> {
            assertEquals("$key=code\nUPDATE Title;$key;missing\n", new String(bytes, StandardCharsets.UTF_8));
            return "unknown attribute";
        }));
    }

    @Test void unresolvedAndCustomHeadersDoNotSuppressOtherChecks() throws Exception {
        for (String header : List.of("UPDATE Title;$missing", "UPDATE Title;@custom",
                "UPDATE Title;foo[translator=example.Adapter]", "UPDATE Title;\"name\"")) {
            assertEquals(List.of("UPDATE Title;code\n"), scripts(header + "\nUPDATE Title;code"));
        }
        assertTrue(scripts("$a=$b\n$b=$a\nUPDATE Title;$a").isEmpty());
        assertTrue(scripts("$unsafe=translator\nUPDATE Title;code[$unsafe=example.Adapter]").isEmpty());
    }

    @Test void ignoresRowsAndScriptsAndResumesAfterConditionalBlock() throws Exception {
        String file = "#% impex.setLocale(locale)\nUPDATE Title;code\n;\"multi\nUPDATE Fake;fake\ncell\"\n"
                + "#% if: condition\nUPDATE Conditional;fake\n#% if: nested\n$u=uid\n#% endif:\n#% endif:\n"
                + "UPDATE User;$u\nUPDATE User;uid";
        assertEquals(List.of("UPDATE Title;code\n", "UPDATE User;uid\n"), scripts(file));
    }

    @Test void strictHacCheckBindsFreshWorkerToTenantAndReportsOnlyBadHeader(@TempDir Path dir) throws Exception {
        var sources = java.util.Map.of(
                "de.hybris.platform.impex.enums.ImpExValidationModeEnum", "public enum ImpExValidationModeEnum { IMPORT_STRICT }",
                "de.hybris.platform.core.Registry", """
                        public class Registry {
                            private static final ThreadLocal<Boolean> active = new ThreadLocal<>();
                            public static boolean hasCurrentTenant() { return Boolean.TRUE.equals(active.get()); }
                            public static void activateMasterTenant() { active.set(true); }
                        }
                        """,
                "de.hybris.platform.hac.facade.HacImpexFacade", """
                        public class HacImpexFacade {
                            public record Result(boolean isValid, String getMessage) {}
                            public Result validateScript(byte[] bytes, String encoding,
                                    de.hybris.platform.impex.enums.ImpExValidationModeEnum mode, boolean code) {
                                if (!de.hybris.platform.core.Registry.hasCurrentTenant() || code ||
                                    !encoding.equals("UTF-8") || !mode.name().equals("IMPORT_STRICT") ||
                                    Thread.currentThread().getContextClassLoader() != getClass().getClassLoader())
                                    throw new IllegalStateException();
                                String header = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                                return new Result(!header.contains("absent"), "unknown attribute 'absent'");
                            }
                        }
                        """);
        var args = new ArrayList<>(List.of("-proc:none", "-d", dir.toString()));
        for (var entry : sources.entrySet()) {
            int dot = entry.getKey().lastIndexOf('.');
            Path source = dir.resolve(entry.getKey().substring(dot + 1) + ".java");
            Files.writeString(source, "package " + entry.getKey().substring(0, dot) + "; " + entry.getValue());
            args.add(source.toString());
        }
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{dir.toUri().toURL()}, null)) {
            Object context = loader.loadClass("de.hybris.platform.hac.facade.HacImpexFacade").getConstructor().newInstance();
            Path file = Files.writeString(dir.resolve("example.impex"), "UPDATE Title;code\n;row\nUPDATE Title;absent");
            var warnings = new java.util.concurrent.CopyOnWriteArrayList<String>();
            StatusReporter.StatusListener listener = (level, text) -> { if (level.equals("WARN")) warnings.add(text); };
            StatusReporter.addListener(listener);
            try { new ImpexHeaderCheck().check(file, () -> context); }
            finally { StatusReporter.removeListener(listener); }
            assertEquals(List.of("ImpEx header example.impex, line 3: unknown attribute 'absent'"), warnings);
        }
    }

    @Test void missingFacadeHasNoUserReceipt(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("probe.impex"), "UPDATE Title;code");
        var messages = new ArrayList<String>();
        StatusReporter.StatusListener listener = (level, message) -> messages.add(level + ":" + message);
        StatusReporter.addListener(listener);
        try { new ImpexHeaderCheck().check(file, Object::new); }
        finally { StatusReporter.removeListener(listener); }
        assertTrue(messages.stream().noneMatch(line -> line.startsWith("WARN:") || line.startsWith("ERROR:")), messages.toString());
    }
}
