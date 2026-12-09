package dev.frontseat.mojoio.extension.descriptor;

import java.nio.file.Path;
import java.util.List;

/**
 * A declared output, resolved for one execution: a file, or the files under a directory selected by
 * {@code includes}/{@code excludes} (Ant patterns; empty includes = everything).
 */
public record ResolvedOutput(String name, Path path, Kind kind, List<String> includes, List<String> excludes,
                             boolean observed) {

    /** Whether the execution writes a file at the path, or a directory. */
    public enum Kind { FILE, DIRECTORY }

    public ResolvedOutput {
        includes = List.copyOf(includes);
        excludes = List.copyOf(excludes);
    }

    /** The files under a directory. */
    public static ResolvedOutput directory(String name, Path path, List<String> includes) {
        return new ResolvedOutput(name, path, Kind.DIRECTORY, includes, List.of(), false);
    }

    /** One file. */
    public static ResolvedOutput file(String name, Path path) {
        return new ResolvedOutput(name, path, Kind.FILE, List.of(), List.of(), false);
    }
}
