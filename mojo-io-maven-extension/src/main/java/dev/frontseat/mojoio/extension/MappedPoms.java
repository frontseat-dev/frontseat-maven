package dev.frontseat.mojoio.extension;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.model.Model;
import org.apache.maven.model.building.FileModelSource;
import org.apache.maven.model.building.ModelProcessor;
import org.eclipse.sisu.Priority;
import org.eclipse.sisu.Typed;

/**
 * Maven 3.9's reading of a POM, with a release's versions mapped ({@link VersionMapping}) where the POM is one
 * whose places were decided: every other POM, and every POM of a session that maps nothing, is read as the
 * component Maven would read it with otherwise reads it, which this one hands it to. Maven 4 reads POMs
 * otherwise, and maps them through {@link MappedModels}.
 */
@Named("mojo-io")
@Singleton
@Priority(1000)
// Bound as what reads a POM alone: Maven's own processor is given a reader and a locator, and must not be given this.
@Typed(ModelProcessor.class)
public class MappedPoms implements ModelProcessor {

    private final List<ModelProcessor> processors;

    @Inject
    public MappedPoms(List<ModelProcessor> processors) {
        this.processors = processors;
    }

    /** The component Maven would read POMs with were this one not here: the next by rank. */
    private ModelProcessor next() {
        for (ModelProcessor each : processors) {
            if (each != this && !(each instanceof MappedPoms)) {
                return each;
            }
        }
        throw new IllegalStateException("[mojo-io] no other component reads POMs");
    }

    @Override
    public File locatePom(File projectDirectory) {
        return next().locatePom(projectDirectory);
    }

    @Override
    public Model read(File input, Map<String, ?> options) throws IOException {
        return mapped(next().read(input, options), input);
    }

    @Override
    public Model read(Reader input, Map<String, ?> options) throws IOException {
        return mapped(next().read(input, options), source(options));
    }

    @Override
    public Model read(InputStream input, Map<String, ?> options) throws IOException {
        return mapped(next().read(input, options), source(options));
    }

    private static File source(Map<String, ?> options) {
        Object source = options == null ? null : options.get(ModelProcessor.SOURCE);
        return source instanceof FileModelSource file ? file.getFile() : null;
    }

    private static Model mapped(Model model, File pom) {
        VersionMapping mapping = VersionMapping.current();
        if (mapping == null || pom == null || model == null) {
            return model;
        }
        List<VersionMapping.Place> places = mapping.placesOf(pom.toPath());
        if (!places.isEmpty()) {
            VersionMapping.apply(model, places, pom.toPath());
        }
        VersionMapping.add(model, mapping.addedOf(pom.toPath()));
        return model;
    }
}
