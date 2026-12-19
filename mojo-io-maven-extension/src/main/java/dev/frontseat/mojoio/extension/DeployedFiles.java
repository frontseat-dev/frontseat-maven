package dev.frontseat.mojoio.extension;

import dev.frontseat.mojoio.spec.Json;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.eventspy.AbstractEventSpy;
import org.eclipse.aether.RepositoryEvent;
import org.eclipse.aether.artifact.Artifact;

/**
 * What Maven deploys in a session told {@code mojoio.deployed}: each artifact as Maven's deployer says it deployed
 * it ({@code ARTIFACT_DEPLOYED}), whatever plugin asked, its bytes copied beneath that directory at the path a
 * repository holds it at, and listed in its {@code deployed.json}, written again whole as each is deployed:
 *
 * <pre>
 * {"format": "mojo-io-deployed", "version": 1, "deployed": [
 *   {"groupId": …, "artifactId": …, "version": …, "classifier": …, "extension": …,
 *    "path": "com/acme/lib/1.4.0/lib-1.4.0.jar", "sha256": …, "repository": {"id": …, "url": …},
 *    "directory": "lib"}]}
 * </pre>
 *
 * {@code directory} is the directory, from the reactor's root, of the project of the reactor whose coordinates
 * the artifact has, or {@code null}. The repository's metadata and the checksums Maven sends beside each file are
 * not listed: they are the repository's, made from these.
 */
@Named
@Singleton
public class DeployedFiles extends AbstractEventSpy {

    static final String REPORT = "deployed.json";

    private Path directory;
    private Map<String, String> projects = Map.of();
    private final List<Map<String, Object>> deployed = new ArrayList<>();
    /** What could not be kept or listed, first: Maven passes over what a spy throws, the session does not. */
    private RuntimeException failure;

    /**
     * Starts a session's report in {@code directory}, which must be empty or not there: what is beneath it is what
     * the session deployed, and nothing else.
     */
    synchronized void start(Path directory, Map<String, String> projects) {
        try (java.util.stream.Stream<Path> there = Files.exists(directory) ? Files.list(directory) : java.util.stream.Stream.empty()) {
            if (there.findAny().isPresent()) {
                throw new Resolution.Refused("deployed-report", "mojoio.deployed names " + directory + ", which holds "
                        + "files already: what is beneath it is to be what this session deploys, and nothing else.");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.directory = directory;
        this.projects = Map.copyOf(projects);
        deployed.clear();
        failure = null;
        write();
    }

    /**
     * Ends the session's report: nothing more is listed. Refused where something deployed could not be kept or
     * listed, so that a session whose report is short does not pass.
     */
    synchronized void finish() {
        RuntimeException failed = directory == null ? null : failure;
        directory = null;
        projects = Map.of();
        deployed.clear();
        failure = null;
        if (failed != null) {
            throw failed;
        }
    }

    @Override
    public void onEvent(Object event) {
        if (event instanceof RepositoryEvent e && e.getType() == RepositoryEvent.EventType.ARTIFACT_DEPLOYED
                && e.getException() == null && e.getArtifact() != null) {
            deployed(e);
        }
    }

    private synchronized void deployed(RepositoryEvent event) {
        if (directory == null || failure != null) {
            return;
        }
        try {
            keep(event);
        } catch (RuntimeException e) {
            failure = e;
            throw e;
        }
    }

    private void keep(RepositoryEvent event) {
        Artifact a = event.getArtifact();
        File source = event.getFile() != null ? event.getFile() : a.getFile();
        String path = a.getGroupId().replace('.', '/') + "/" + a.getArtifactId() + "/" + a.getBaseVersion() + "/"
                + a.getArtifactId() + "-" + a.getVersion() + (a.getClassifier().isEmpty() ? "" : "-" + a.getClassifier())
                + "." + a.getExtension();
        Path copy = directory.resolve(path);
        try {
            Files.createDirectories(copy.getParent());
            Files.copy(source.toPath(), copy, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("[mojo-io] what Maven deployed could not be kept: " + e.getMessage(), e);
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("groupId", a.getGroupId());
        entry.put("artifactId", a.getArtifactId());
        entry.put("version", a.getVersion());
        entry.put("classifier", a.getClassifier());
        entry.put("extension", a.getExtension());
        entry.put("path", path);
        entry.put("sha256", Retained.sha256(copy));
        Map<String, Object> repository = new LinkedHashMap<>();
        repository.put("id", event.getRepository() == null ? null : event.getRepository().getId());
        repository.put("url", event.getRepository() instanceof org.eclipse.aether.repository.RemoteRepository r
                ? r.getUrl() : null);
        entry.put("repository", repository);
        entry.put("directory", projects.get(a.getGroupId() + ":" + a.getArtifactId()));
        deployed.add(entry);
        write();
    }

    private void write() {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("format", "mojo-io-deployed");
        report.put("version", 1);
        report.put("deployed", List.copyOf(deployed));
        try {
            Files.createDirectories(directory);
            Path to = directory.resolve(REPORT);
            Path tmp = directory.resolve(REPORT + ".tmp");
            Files.writeString(tmp, Json.write(report), StandardCharsets.UTF_8);
            Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("[mojo-io] the report of what was deployed could not be written: "
                    + e.getMessage(), e);
        }
    }
}
