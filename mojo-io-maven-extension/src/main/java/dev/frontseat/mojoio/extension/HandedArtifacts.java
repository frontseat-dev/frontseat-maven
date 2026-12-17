package dev.frontseat.mojoio.extension;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.inject.Named;
import javax.inject.Singleton;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.repository.WorkspaceRepository;

/**
 * Artifacts of the reactor a tool built earlier and hands this build by path ({@code mojoio.artifacts}), as
 * Maven is answered with them where its reactor has none: a plugin the reactor builds and uses, which Maven
 * resolves before the plugin's project is packaged in this build, and what that plugin needs at run time.
 *
 * <p>It is the {@code ide} workspace reader, which Maven chains after its reactor's own and before any a
 * project's extension adds ({@code DefaultMaven.setupWorkspaceReader}, in Maven 3.9 and 4). It answers only
 * a request that matches all of an artifact's groupId, artifactId, version, extension and classifier, as
 * Maven's reactor matches one. What it is handed is told it once a session starts
 * ({@link MojoIoLifecycleParticipant#afterSessionStart}), before any project is read.
 */
@Named("ide")
@Singleton
public class HandedArtifacts implements WorkspaceReader {

    private static final WorkspaceRepository REPOSITORY = new WorkspaceRepository("mojo-io");

    private volatile Map<String, Path> handed = Map.of();

    /** The key an artifact is handed and asked for by. */
    static String key(String groupId, String artifactId, String extension, String classifier, String version) {
        return groupId + ":" + artifactId + ":" + extension + ":" + classifier + ":" + version;
    }

    /**
     * What this session hands Maven, each by its coordinate's key. Refused by name where a path is no file:
     * an artifact a tool hands that is not there is one a build would otherwise take from elsewhere.
     */
    void use(Map<String, Path> artifacts) {
        for (Map.Entry<String, Path> e : artifacts.entrySet()) {
            if (!Files.isRegularFile(e.getValue())) {
                throw new Resolution.Refused("artifact-not-handed", "mojoio.artifacts hands "
                        + e.getKey() + " as " + e.getValue() + ", which is no file.");
            }
        }
        handed = Map.copyOf(artifacts);
    }

    /** Hands nothing, as a session that names nothing does. */
    void clear() {
        handed = Map.of();
    }

    @Override
    public WorkspaceRepository getRepository() {
        return REPOSITORY;
    }

    @Override
    public File findArtifact(Artifact artifact) {
        Path path = handed.get(key(artifact.getGroupId(), artifact.getArtifactId(), artifact.getExtension(),
                artifact.getClassifier(), artifact.getBaseVersion()));
        return path == null ? null : path.toFile();
    }

    @Override
    public List<String> findVersions(Artifact artifact) {
        String prefix = artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + artifact.getExtension() + ":"
                + artifact.getClassifier() + ":";
        return handed.keySet().stream().filter(k -> k.startsWith(prefix)).map(k -> k.substring(prefix.length()))
                .toList();
    }
}
