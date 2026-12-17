package dev.frontseat.mojoio.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** The model ({@code mojo-io-model}) a build describes, and lookups into it for assertions. */
final class ModelFile {

    private ModelFile() {}

    /**
     * Describes the reactor in {@code build} as a tool does ({@code -b mojoio-describe validate}), with
     * {@code flags} besides, and reads what it wrote.
     */
    static JsonNode describe(MavenBuild build, String... flags) {
        Path file = build.dir().resolveSibling(build.dir().getFileName() + "-model.json");
        List<String> args = new ArrayList<>(List.of("-b", "mojoio-describe", "-Dmojoio.describe=" + file));
        args.addAll(List.of(flags));
        if (List.of(flags).stream().noneMatch(a -> !a.startsWith("-"))) {
            args.add("validate");
        }
        build.run(args.toArray(String[]::new));
        return read(file);
    }

    static JsonNode read(Path file) {
        try {
            return new ObjectMapper().readTree(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static JsonNode project(JsonNode model, String id) {
        for (JsonNode p : model.get("projects")) {
            if (p.get("id").asText().equals(id) || p.get("id").asText().endsWith(":" + id)) {
                return p;
            }
        }
        throw new AssertionError("no project " + id + " in " + model);
    }

    /** The project's entry of {@code upstream} for {@code id}, or {@code null}. */
    static JsonNode upstream(JsonNode project, String id) {
        for (JsonNode u : project.get("upstream")) {
            if (u.get("id").asText().equals(id) || u.get("id").asText().endsWith(":" + id)) {
                return u;
            }
        }
        return null;
    }

    /** What {@code project} resolved as {@code coordinate}. */
    static JsonNode resolved(JsonNode project, String coordinate) {
        for (JsonNode r : project.get("resolved")) {
            if (r.get("coordinate").asText().equals(coordinate)) {
                return r;
            }
        }
        throw new AssertionError("nothing resolved as " + coordinate + " in " + project.get("resolved"));
    }

    static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }
}
