package dev.frontseat.mojoio.it;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A minimal, Nx-shaped build system that caches Maven work using nothing but mojo-io's public contract:
 * the model ({@code mojo-io-model} v1, {@code -b mojoio-describe}), the state files Maven leaves, and
 * running one stage of one project with
 * {@code -pl <id,upstream…> -am -Dmojoio.only=<id> [-Dmojoio.from=<phase>] [-Dmojoio.artifacts=…] <phase>}.
 *
 * <ul>
 *   <li>a project has a task per stage (compile, test, package, verify) that an execution of its model is
 *       bound in, or every stage where one is bound to no phase the model says;</li>
 *   <li>a task waits on its project's earlier tasks, and on each project of its {@code upstream} at the
 *       stage of what it {@code needs} (all of it, where it needs everything);</li>
 *   <li>task hash = the files of the project's {@code inputs} and POMs + its stage + what each task it waits
 *       on left, by content;</li>
 *   <li>a task runs in a fresh sandbox: the checkout without any {@code target/}, plus the outputs of the
 *       tasks it waits on, transitively. What it wrote in its project's directory is its output; a write
 *       elsewhere fails it;</li>
 *   <li>hit = copy the stored outputs into the checkout; miss = run the task, store its outputs and copy
 *       them into the checkout.</li>
 * </ul>
 */
final class ReferenceBuildSystem {

    record Outcome(String task, boolean hit) {}

    static final class TaskFailed extends RuntimeException {
        final String task;

        TaskFailed(String task, String log) {
            super("task " + task + " failed\n" + log);
            this.task = task;
        }
    }

    /** A stage: its name, the phase Maven runs it from ({@code mojoio.from}), and the phase Maven is asked for. */
    private record Stage(String name, String from, String phase) {}

    private static final List<String> PHASES = List.of("validate", "initialize", "generate-sources",
            "process-sources", "generate-resources", "process-resources", "compile", "process-classes",
            "generate-test-sources", "process-test-sources", "generate-test-resources", "process-test-resources",
            "test-compile", "process-test-classes", "test", "prepare-package", "package", "pre-integration-test",
            "integration-test", "post-integration-test", "verify");

    private static final List<Stage> STAGES = List.of(new Stage("compile", null, "process-classes"),
            new Stage("test", "generate-test-sources", "test"), new Stage("package", "prepare-package", "package"),
            new Stage("verify", "pre-integration-test", "verify"));

    /** The verify stage split into a task per phase, as a naive orchestrator would: a control. */
    private static final List<Stage> SPLIT = List.of(new Stage("compile", null, "process-classes"),
            new Stage("test", "generate-test-sources", "test"), new Stage("package", "prepare-package", "package"),
            new Stage("pre-integration-test", "pre-integration-test", "pre-integration-test"),
            new Stage("integration-test", "integration-test", "integration-test"),
            new Stage("post-integration-test", "post-integration-test", "post-integration-test"),
            new Stage("verify", "verify", "verify"));

    private record Task(String id, JsonNode project, Stage stage, List<String> waitsOn) {}

    private final MavenBuild maven;
    private final Path root;
    private final Path cache;
    private final List<Stage> stages;
    private int sandboxes;

    ReferenceBuildSystem(MavenBuild maven, Path cache) {
        this(maven, cache, true);
    }

    /** {@code bracketed=false} runs each phase of the verify stage in a Maven of its own (a control: it breaks hooks). */
    ReferenceBuildSystem(MavenBuild maven, Path cache, boolean bracketed) {
        this.maven = maven;
        this.root = maven.dir();
        this.cache = cache;
        this.stages = bracketed ? STAGES : SPLIT;
    }

    /** The model, as this build system last described the checkout. */
    JsonNode model() {
        return ModelFile.read(modelFile());
    }

    private Path modelFile() {
        return cache.resolveSibling(cache.getFileName() + "-model.json");
    }

    /** Builds every project through {@code goal}: {@code compile}, {@code test}, {@code package} or {@code verify}. */
    List<Outcome> build(String goal) throws IOException {
        maven.run("-b", "mojoio-describe", "-Dmojoio.describe=" + modelFile(), "validate");
        JsonNode model = model();
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        model.get("projects").forEach(p -> byId.put(p.get("id").asText(), p));
        List<JsonNode> order = upstreamFirst(byId);

        // How far each project is built: the goal, or further where a project downstream needs more of it.
        Map<String, Integer> upto = new LinkedHashMap<>();
        int asked = stageOf(goal);
        byId.keySet().forEach(id -> upto.put(id, asked));
        for (int i = order.size() - 1; i >= 0; i--) {
            JsonNode p = order.get(i);
            for (JsonNode u : p.get("upstream")) {
                int need = u.get("needs").isNull() ? upto.get(p.get("id").asText()) : stageOf(u.get("needs").asText());
                upto.merge(u.get("id").asText(), need, Math::max);
            }
        }

        Map<String, List<Task>> tasksOf = new LinkedHashMap<>();
        Map<String, String> outputHashes = new LinkedHashMap<>();
        Map<String, Path> outputs = new LinkedHashMap<>();
        Map<String, List<String>> waits = new LinkedHashMap<>();
        List<Outcome> outcomes = new ArrayList<>();
        for (JsonNode project : order) {
            String id = project.get("id").asText();
            List<Task> own = new ArrayList<>();
            for (int s = 0; s < stages.size() && stageIndex(stages.get(s)) <= upto.get(id); s++) {
                Stage stage = stages.get(s);
                if (!binds(project, s)) {
                    continue;
                }
                List<String> waitsOn = new ArrayList<>();
                own.forEach(t -> waitsOn.add(t.id()));
                for (JsonNode u : project.get("upstream")) {
                    String up = u.get("id").asText();
                    int need = u.get("needs").isNull() ? upto.get(up) : stageOf(u.get("needs").asText());
                    for (Task t : tasksOf.getOrDefault(up, List.of())) {
                        if (stageIndex(t.stage()) <= need) {
                            waitsOn.add(t.id());
                        }
                    }
                }
                Task task = new Task(id + ":" + stage.name(), project, stage, waitsOn);
                own.add(task);
                waits.put(task.id(), waitsOn);
                outcomes.add(run(task, byId, waits, outputs, outputHashes));
            }
            tasksOf.put(id, own);
        }
        return outcomes;
    }

    private Outcome run(Task task, Map<String, JsonNode> byId, Map<String, List<String>> waits,
                        Map<String, Path> outputs, Map<String, String> outputHashes) throws IOException {
        StringBuilder key = new StringBuilder(task.id()).append('|').append(task.stage());
        key.append("|inputs=").append(inputsHash(task.project()));
        for (String w : task.waitsOn()) {
            key.append('|').append(w).append('=').append(outputHashes.get(w));
        }
        String hash = sha256(key.toString().getBytes(StandardCharsets.UTF_8));
        Path entry = cache.resolve(hash);
        boolean hit = Files.isDirectory(entry);
        if (!hit) {
            Path sandbox = sandbox(task, waits, outputs);
            Map<Path, String> before = snapshot(sandbox);
            String id = task.project().get("id").asText();
            List<String> projects = new ArrayList<>(List.of(id));
            List<String> handed = new ArrayList<>();
            for (JsonNode u : task.project().get("upstream")) {
                String up = u.get("id").asText();
                projects.add(up);
                JsonNode artifact = byId.get(up).get("artifact");
                if (u.get("as").asText().equals("plugin") && artifact != null && !artifact.isNull()) {
                    handed.add(up + ":" + byId.get(up).get("version").asText() + ":" + artifact.get("extension").asText()
                            + "=" + sandbox.resolve(artifact.get("path").asText()));
                }
            }
            List<String> args = new ArrayList<>(List.of("-pl", String.join(",", projects), "-am",
                    "-Dmojoio.only=" + id));
            if (task.stage().from() != null) {
                args.add("-Dmojoio.from=" + task.stage().from());
            }
            if (!handed.isEmpty()) {
                args.add("-Dmojoio.artifacts=" + String.join(",", handed));
            }
            args.add(task.stage().phase());
            MavenBuild.Result result = maven.at(sandbox).runAllowingFailure(args.toArray(String[]::new));
            if (result.exitCode() != 0) {
                throw new TaskFailed(task.id(), result.log());
            }
            store(task, sandbox, before, entry);
        }
        copyTree(entry, root);
        outputs.put(task.id(), entry);
        outputHashes.put(task.id(), contentHash(entry));
        return new Outcome(task.id(), hit);
    }

    /** Whether the project has an execution in stage {@code s}, or one of no phase, which may be in any. */
    private boolean binds(JsonNode project, int s) {
        int first = s == 0 ? 0 : stageIndex(stages.get(s - 1)) + 1;
        int last = stageIndex(stages.get(s));
        for (JsonNode e : project.get("executions")) {
            if (e.get("phase").isNull()) {
                return true;
            }
            int at = phaseIndex(e.get("phase").asText());
            if (at >= first && at <= last) {
                return true;
            }
        }
        return false;
    }

    /** The index of the last phase of the stage a phase is in, by Maven 3's names or Maven 4's. */
    private int stageOf(String phase) {
        int at = phaseIndex(phase);
        for (Stage s : stages) {
            if (at <= stageIndex(s)) {
                return stageIndex(s);
            }
        }
        return stageIndex(stages.get(stages.size() - 1));
    }

    private static int stageIndex(Stage stage) {
        return PHASES.indexOf(stage.phase());
    }

    /** A phase of the default lifecycle; Maven 4's hooks and names are placed by the phase they are of. */
    private static int phaseIndex(String phase) {
        String p = phase;
        int shift = 0;
        if (p.startsWith("before:")) {
            p = p.substring("before:".length());
            shift = -1;
        } else if (p.startsWith("after:")) {
            p = p.substring("after:".length());
        }
        int at = PHASES.indexOf(p);
        if (at >= 0) {
            return Math.max(0, at + shift);
        }
        return switch (p) {
            case "sources" -> PHASES.indexOf("process-sources");
            case "resources" -> PHASES.indexOf("process-resources");
            case "test-sources" -> PHASES.indexOf("process-test-sources");
            case "test-resources" -> PHASES.indexOf("process-test-resources");
            case "ready" -> PHASES.indexOf("process-classes");
            default -> PHASES.size() + 1; // install, deploy, none, …: no stage of this build
        };
    }

    /** The projects, each after every project of its {@code upstream}. */
    private static List<JsonNode> upstreamFirst(Map<String, JsonNode> byId) {
        List<JsonNode> order = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        for (String id : byId.keySet()) {
            visit(id, byId, visited, order);
        }
        return order;
    }

    private static void visit(String id, Map<String, JsonNode> byId, Set<String> visited, List<JsonNode> order) {
        JsonNode p = byId.get(id);
        if (p == null || !visited.add(id)) {
            return;
        }
        p.get("upstream").forEach(u -> visit(u.get("id").asText(), byId, visited, order));
        order.add(p);
    }

    /** A fresh input root: the checkout without its build directories, plus what the tasks it waits on left. */
    private Path sandbox(Task task, Map<String, List<String>> waits, Map<String, Path> outputs) throws IOException {
        Path sandbox = cache.resolveSibling(cache.getFileName() + "-sandboxes").resolve(String.valueOf(++sandboxes));
        MavenBuild.deleteTree(sandbox);
        try (Stream<Path> s = Files.walk(root)) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                if (!built(root.relativize(f))) {
                    copy(f, sandbox.resolve(root.relativize(f)));
                }
            }
        }
        Set<String> upstream = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>(task.waitsOn());
        while (!queue.isEmpty()) {
            String t = queue.remove(0);
            if (upstream.add(t)) {
                queue.addAll(waits.getOrDefault(t, List.of()));
            }
        }
        // In the order the tasks ran, so that a file a later task wrote again (a jar the Shade plugin
        // replaced) is the one it left.
        for (Map.Entry<String, Path> t : outputs.entrySet()) {
            if (upstream.contains(t.getKey())) {
                copyTree(t.getValue(), sandbox);
            }
        }
        return sandbox;
    }

    private static boolean built(Path rel) {
        for (Path part : rel) {
            if (part.toString().equals("target")) {
                return true;
            }
        }
        return false;
    }

    /** Keeps what the task wrote in its project's directory; a write elsewhere fails it. */
    private void store(Task task, Path sandbox, Map<Path, String> before, Path entry) throws IOException {
        Path dir = sandbox.resolve(task.project().get("path").asText()).normalize();
        Set<Path> others = new LinkedHashSet<>();
        for (String input : ModelFile.texts(task.project().get("inputs"))) {
            if (input.startsWith("!") && input.endsWith("/**")) {
                others.add(sandbox.resolve(input.substring(1, input.length() - 3)).normalize());
            }
        }
        Path buildDir = sandbox.resolve(task.project().get("buildDirectory").asText()).normalize();
        Path tmp = entry.resolveSibling(entry.getFileName() + ".tmp");
        MavenBuild.deleteTree(tmp);
        Files.createDirectories(tmp);
        List<String> elsewhere = new ArrayList<>();
        for (Map.Entry<Path, String> f : snapshot(sandbox).entrySet()) {
            Path file = f.getKey();
            if (f.getValue().equals(before.get(file)) || file.startsWith(sandbox.resolve(".mvn/target"))) {
                continue; // unchanged, or Maven 4's project-local repository
            }
            boolean own = file.startsWith(dir) && (file.startsWith(buildDir)
                    || others.stream().noneMatch(file::startsWith));
            if (own) {
                copy(file, tmp.resolve(sandbox.relativize(file)));
            } else {
                elsewhere.add(sandbox.relativize(file).toString());
            }
        }
        if (!elsewhere.isEmpty()) {
            throw new TaskFailed(task.id(), "wrote files outside its project: " + elsewhere);
        }
        MavenBuild.deleteTree(entry);
        Files.createDirectories(entry.getParent());
        Files.move(tmp, entry, StandardCopyOption.REPLACE_EXISTING);
    }

    /** The files the project's {@code inputs} select of the checkout, and its POMs, by content. */
    private String inputsHash(JsonNode project) throws IOException {
        List<String> included = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (String input : ModelFile.texts(project.get("inputs"))) {
            if (input.startsWith("!")) {
                excluded.add(input.substring(1));
            } else {
                included.add(input);
            }
        }
        included.addAll(ModelFile.texts(project.get("poms")));
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path f : s.filter(Files::isRegularFile).sorted().toList()) {
                Path relative = root.relativize(f);
                String rel = relative.toString().replace('\\', '/');
                if (built(relative)) {
                    continue; // what earlier tasks left in the checkout is no input
                }
                if (included.stream().anyMatch(p -> matches(p, rel)) && excluded.stream().noneMatch(p -> matches(p, rel))) {
                    sb.append(rel).append('=').append(sha256(Files.readAllBytes(f))).append(';');
                }
            }
        }
        return sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** {@code dir/**}, {@code **} or a file, as the model writes its inputs. */
    private static boolean matches(String pattern, String rel) {
        if (pattern.equals("**")) {
            return true;
        }
        if (pattern.endsWith("/**")) {
            return rel.startsWith(pattern.substring(0, pattern.length() - 2));
        }
        return rel.equals(pattern);
    }

    /** What a task left, by content; the compiler's own lists of absolute paths are left out. */
    private static String contentHash(Path entry) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> s = Files.walk(entry)) {
            for (Path f : s.filter(Files::isRegularFile).sorted().toList()) {
                String rel = entry.relativize(f).toString().replace('\\', '/');
                if (rel.contains("/maven-status/")) {
                    continue;
                }
                sb.append(rel).append('=').append(sha256(Files.readAllBytes(f))).append(';');
            }
        }
        return sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Size and modification time of every file under {@code dir}. */
    private static Map<Path, String> snapshot(Path dir) throws IOException {
        Map<Path, String> files = new LinkedHashMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path f : s.filter(Files::isRegularFile).sorted().toList()) {
                files.put(f, Files.size(f) + ":" + Files.getLastModifiedTime(f).toMillis());
            }
        }
        return files;
    }

    private static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                copy(f, to.resolve(from.relativize(f)));
            }
        }
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new UncheckedIOException(new IOException(e));
        }
    }
}
