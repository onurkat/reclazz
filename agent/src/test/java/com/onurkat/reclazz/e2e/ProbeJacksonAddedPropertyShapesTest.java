/*
 * Copyright 2026 Onur Kat
 * SPDX-License-Identifier: Apache-2.0
 */
package com.onurkat.reclazz.e2e;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import static com.onurkat.reclazz.e2e.ProbeMvcApp.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Probe P3: a new property added to a request DTO that Jackson builds through
 * a {@code @JsonCreator} constructor, through a builder
 * ({@code @JsonDeserialize(builder=...)}, the shape Lombok's {@code @Builder
 * @Jacksonized} generates), through a record, and, as the control, through
 * plain setters. The
 * request body carries the new property; the user expects it to arrive.
 */
class ProbeJacksonAddedPropertyShapesTest {
    @TempDir Path tmp;

    /**
     * Works like after a restart: plain setters, a hand-written builder that
     * passes itself to a private copy constructor, and a record whose
     * canonical constructor gains a component.
     */
    @ParameterizedTest(name = "addedPropertyArrives [{0}]")
    @ValueSource(strings = {"plain", "builder", "builder-allargs", "record"})
    void addedPropertyArrives(String shape) throws Exception { exercise(shape); }

    /**
     * Current behaviour for a class with an explicit {@code @JsonCreator}
     * constructor: the constructor edit is named as waiting on a restart, and
     * meanwhile the endpoint answers 415 for the new and the old body shape.
     */
    @Test void creatorConstructorEditIsNamedAsWaitingOnRestart() throws Exception {
        try (var app = builder(tmp).with("Dto", dto("creator", false)).with("Controller", CONTROLLER).start()) {
            int port = port(app);
            assertEquals("name=a", postJson(port, "/echo", "{\"name\":\"a\",\"note\":\"early\"}").body(), app.tail());
            app.rewrite("Dto", dto("creator", true));
            awaitReload(app, "Dto", 1);
            app.awaitOrFail("Constructor bodies not refreshed for app.Dto", "constructor edit was not named");
            app.awaitOrFail("restart to apply the constructor edit", "constructor edit did not ask for a restart");
            app.awaitOrFail("now wait on a restart", "the save did not report pending restart work");
            var response = postJson(port, "/echo", "{\"name\":\"b\",\"note\":\"hello\"}");
            var oldShape = postJson(port, "/echo", "{\"name\":\"c\"}");
            System.out.println("[probe P3 creator] new-shape=" + response.statusCode() + " old-shape=" + oldShape.statusCode()
                    + " log=" + lines(app, "restart", "Conflicting property-based creators"));
            // Current, unwanted side effect, recorded so a fix flips this test:
            // the endpoint that worked before the save now rejects every body.
            // Delete these two lines when addedCreatorPropertyArrives is enabled.
            assertEquals(415, response.statusCode(), response.body());
            assertEquals(415, oldShape.statusCode(), oldShape.body());
        }
    }

    /**
     * Expected behaviour (after a restart this works). Currently the old
     * one-argument {@code @JsonCreator} constructor stays next to the new one,
     * Jackson fails with "Conflicting property-based creators", and the
     * endpoint answers 415 Unsupported Media Type for every request, old shape
     * included, until the restart Reclazz asked for.
     */
    @Disabled("probe: @JsonCreator constructor gains a parameter -> restart named, but endpoint returns 415 for every body (Conflicting property-based creators) until restart")
    @Test void addedCreatorPropertyArrives() throws Exception { exercise("creator"); }

    private void exercise(String shape) throws Exception {
        try (var app = builder(tmp).with("Dto", dto(shape, false)).with("Controller", CONTROLLER).start()) {
            int port = port(app);
            String nonce = get(port, "/nonce").body();
            // Warm Jackson's deserializer cache with the old shape first, as a running app would have.
            var warm = postJson(port, "/echo", "{\"name\":\"a\",\"note\":\"early\"}");
            assertEquals(200, warm.statusCode(), warm.body() + app.tail());
            assertEquals("name=a", warm.body());
            app.rewrite("Dto", dto(shape, true));
            awaitReload(app, "Dto", 1);
            HttpResponse<String> response = settle(() -> postJson(port, "/echo", "{\"name\":\"b\",\"note\":\"hello\"}"),
                    r -> r.statusCode() == 200 && r.body().equals("name=b;note=hello"));
            assertEquals(200, response.statusCode(), response.body() + "\n" + app.tail());
            assertEquals("name=b;note=hello", response.body(), app.tail());
            var without = postJson(port, "/echo", "{\"name\":\"c\"}");
            assertEquals("name=c;note=null", without.body(), app.tail());
            assertEquals(nonce, get(port, "/nonce").body(), "context was restarted");
        }
    }

    private static String dto(String shape, boolean added) {
        String note = added ? "private %s String note;" : "";
        String show = added ? "\"name=\" + name + \";note=\" + note" : "\"name=\" + name";
        return switch (shape) {
            case "plain" -> """
                    package app;
                    public class Dto {
                        private String name;
                        %s
                        public String getName() { return name; }
                        public void setName(String value) { name = value; }
                        %s
                        @Override public String toString() { return %s; }
                    }
                    """.formatted(note.formatted(""), added ? "public String getNote() { return note; } public void setNote(String value) { note = value; }" : "", show);
            case "creator" -> """
                    package app;
                    import com.fasterxml.jackson.annotation.*;
                    public class Dto {
                        private final String name;
                        %s
                        @JsonCreator public Dto(@JsonProperty("name") String name%s) { this.name = name; %s }
                        public String getName() { return name; }
                        %s
                        @Override public String toString() { return %s; }
                    }
                    """.formatted(note.formatted("final"), added ? ", @JsonProperty(\"note\") String note" : "",
                    added ? "this.note = note;" : "", added ? "public String getNote() { return note; }" : "", show);
            case "builder" -> """
                    package app;
                    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(builder = Dto.Builder.class)
                    public class Dto {
                        private final String name;
                        %s
                        private Dto(Builder b) { this.name = b.name; %s }
                        public String getName() { return name; }
                        %s
                        @Override public String toString() { return %s; }
                        public static Builder builder() { return new Builder(); }
                        @com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder(withPrefix = "")
                        public static class Builder {
                            private String name;
                            %s
                            public Builder name(String value) { name = value; return this; }
                            %s
                            public Dto build() { return new Dto(this); }
                        }
                    }
                    """.formatted(note.formatted("final"), added ? "this.note = b.note;" : "",
                    added ? "public String getNote() { return note; }" : "", show,
                    added ? "private String note;" : "", added ? "public Builder note(String value) { note = value; return this; }" : "");
            // Lombok @Builder @Jacksonized output: an all-args constructor that build() calls.
            case "builder-allargs" -> """
                    package app;
                    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(builder = Dto.DtoBuilder.class)
                    public class Dto {
                        private final String name;
                        %s
                        Dto(String name%s) { this.name = name; %s }
                        public String getName() { return name; }
                        %s
                        @Override public String toString() { return %s; }
                        public static DtoBuilder builder() { return new DtoBuilder(); }
                        @com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder(withPrefix = "", buildMethodName = "build")
                        public static class DtoBuilder {
                            private String name;
                            %s
                            DtoBuilder() { }
                            public DtoBuilder name(String value) { name = value; return this; }
                            %s
                            public Dto build() { return new Dto(name%s); }
                        }
                    }
                    """.formatted(note.formatted("final"), added ? ", String note" : "", added ? "this.note = note;" : "",
                    added ? "public String getNote() { return note; }" : "", show,
                    added ? "private String note;" : "", added ? "public DtoBuilder note(String value) { note = value; return this; }" : "",
                    added ? ", note" : "");
            case "record" -> """
                    package app;
                    public record Dto(String name%s) {
                        @Override public String toString() { return %s; }
                    }
                    """.formatted(added ? ", String note" : "", show);
            default -> throw new IllegalArgumentException(shape);
        };
    }

    private static final String CONTROLLER = """
            package app;
            import org.springframework.web.bind.annotation.*;
            @RestController public class Controller {
                private final org.springframework.context.ApplicationContext context;
                public Controller(org.springframework.context.ApplicationContext context) { this.context = context; }
                @GetMapping("/nonce") public String nonce() { return context.getBean("nonce", String.class); }
                @PostMapping("/echo") public String echo(@RequestBody Dto body) { return body.toString(); }
            }
            """;
}
