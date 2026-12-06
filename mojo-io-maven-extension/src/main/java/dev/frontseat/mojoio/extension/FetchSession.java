package dev.frontseat.mojoio.extension;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import javax.inject.Named;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenExecutionResult;
import org.eclipse.aether.resolution.VersionRangeRequest;
import javax.inject.Singleton;
import org.apache.maven.eventspy.AbstractEventSpy;
import org.apache.maven.execution.MavenSession;
import org.eclipse.aether.RepositoryEvent;
import org.eclipse.aether.repository.RemoteRepository;

/** Maven resolves parent and imported POMs before it gives extensions the effective projects. */
@Named("mojo-io-fetch")
@Singleton
public final class FetchSession extends AbstractEventSpy {
    private static final Object MUTABLE_MODEL = new Object();
    private final Map<MavenExecutionResult, Path> fresh = Collections.synchronizedMap(new WeakHashMap<>());

    void reserve(MavenSession session) throws MavenExecutionException {
        fresh.put(session.getResult(), FetchedRepository.reserve(session));
    }

    void finish(MavenExecutionResult result, boolean normalize) throws MavenExecutionException {
        Path repository = fresh.remove(result);
        if (repository == null) return;
        try {
            if (normalize) FetchedRepository.normalize(repository);
        } catch (java.io.UncheckedIOException failure) {
            throw new MavenExecutionException(failure.getMessage(), failure.getCause());
        } finally {
            FetchedRepository.release(repository);
        }
    }

    @Override
    public void onEvent(Object event) throws Exception {
        if (event instanceof MavenExecutionResult result) {
            // Model errors can end Maven before its afterSessionEnd callback.
            finish(result, false);
            return;
        }
        if (!(event instanceof RepositoryEvent resolved)) return;
        if (resolved.getType() == RepositoryEvent.EventType.METADATA_RESOLVING) {
            for (var trace = resolved.getTrace(); trace != null; trace = trace.getParent()) {
                if (trace.getData() instanceof VersionRangeRequest range) {
                    var artifact = range.getArtifact();
                    if ("pom".equals(artifact.getExtension())) record(resolved, artifact, artifact.getVersion());
                    break;
                }
            }
        } else if (resolved.getType() == RepositoryEvent.EventType.ARTIFACT_RESOLVED
                && resolved.getRepository() instanceof RemoteRepository) {
            var artifact = resolved.getArtifact();
            if (artifact != null && artifact.isSnapshot() && "pom".equals(artifact.getExtension())) {
                record(resolved, artifact, artifact.getBaseVersion());
            }
        }
    }

    private static void record(RepositoryEvent event, org.eclipse.aether.artifact.Artifact artifact, String version) {
        try {
            Resolution.named(artifact.getGroupId() + ":" + artifact.getArtifactId(), version, java.util.Set.of(),
                    "a POM Maven resolved while building its effective model");
        } catch (Resolution.Refused refusal) {
            event.getSession().getData().set(MUTABLE_MODEL, null, refusal);
        }
    }

    static void check(MavenSession session) {
        if (session.getRepositorySession().getData().get(MUTABLE_MODEL) instanceof Resolution.Refused refusal) {
            throw refusal;
        }
    }
}
