package sample.greeting;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

/** Writes a greeting into the build directory. */
@Mojo(name = "greet", defaultPhase = LifecyclePhase.GENERATE_RESOURCES, threadSafe = true)
public class GreetMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File directory;

    @Parameter(defaultValue = "world")
    private String name;

    @Override
    public void execute() throws MojoExecutionException {
        try {
            Files.createDirectories(directory.toPath());
            Files.writeString(directory.toPath().resolve("greeting.txt"), "Hello, " + name + "!\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }
}
