package com.onurkat.reclazz.config;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class BackofficeConfigResetConfigTest {
    @Test void nativeF4ResetIsDefaultOnAndRecognizedBesideExistingKeys() {
        assertTrue(AgentConfig.parse(null).isBackofficeConfigReset());
        var disabled=AgentConfig.parse("autoCompile=true,backofficeConfigReset=false,verbose=true");
        assertFalse(disabled.isBackofficeConfigReset());assertTrue(disabled.isAutoCompile());assertTrue(disabled.isVerbose());assertTrue(disabled.getUnknownKeys().isEmpty());
        assertTrue(AgentConfig.parse("backofficeConfigReset=true").isBackofficeConfigReset());
    }

    @Test void malformedOptionsRetainDefaultsAndExplainEachWarning() {
        var warnings = new java.util.ArrayList<String>();
        com.onurkat.reclazz.ui.StatusReporter.StatusListener listener = (level, line) -> {
            if (level.equals("WARN")) warnings.add(line);
        };
        com.onurkat.reclazz.ui.StatusReporter.addListener(listener);
        try {
            var options = AgentConfig.parse("backofficeConfigReset=yes,verbose=on,debounceMs=bad,mavenCompiler=missing");
            assertTrue(options.isBackofficeConfigReset());
            assertFalse(options.isVerbose());
            assertFalse(options.hasFixedDebounce());
            assertFalse(options.isAutoCompile());
            for (String part : java.util.List.of("backofficeConfigReset", "yes", "verbose", "on",
                    "debounceMs", "adaptive", "Maven compiler settings unavailable")) {
                assertTrue(warnings.stream().anyMatch(line -> line.contains(part)), warnings.toString());
            }
            assertTrue(AgentConfig.parse("verbose=TrUe").isVerbose());
        } finally {
            com.onurkat.reclazz.ui.StatusReporter.removeListener(listener);
        }
    }
}
