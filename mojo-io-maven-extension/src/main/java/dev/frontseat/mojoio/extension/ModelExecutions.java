package dev.frontseat.mojoio.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.MojoExecutionConfigurator;
import org.apache.maven.lifecycle.internal.MojoDescriptorCreator;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.BuildPluginManager;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.Parameter;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * The executions a fetch walks: those of a project's effective model whose plugin is no project of the
 * reactor and that the default lifecycle runs up to {@code verify}, each with its plugin's descriptor and
 * configured as Maven configures one it plans ({@code DefaultLifecycleExecutionPlanCalculator}: the
 * project's configuration of it, merged with its descriptor's defaults). A plugin the reactor builds is
 * never read; an execution the model gives no phase is placed by its plugin's descriptor; one bound to a
 * phase after {@code verify} (after {@code deploy}, for a fetch of a build that ends there), to {@code none} or
 * to no phase at all is left out. What a fork names and the model does not is not walked.
 */
@Named
@Singleton
public class ModelExecutions {

    private static final String LAST = "verify";

    private final BuildPluginManager plugins;
    private final Map<String, MojoExecutionConfigurator> configurators;

    @Inject
    public ModelExecutions(BuildPluginManager plugins, Map<String, MojoExecutionConfigurator> configurators) {
        this.plugins = plugins;
        this.configurators = configurators;
    }

    /** The executions of {@code project} a fetch walks, in the model's order, through {@code verify}. */
    List<MojoExecution> of(MavenSession session, MavenProject project) {
        return of(session, project, LAST);
    }

    /**
     * The executions of {@code project} a fetch walks, in the model's order, through {@code last}: {@code verify}
     * for a build, {@code deploy} for one that ends there.
     */
    List<MojoExecution> of(MavenSession session, MavenProject project, String last) {
        List<MojoExecution> out = new ArrayList<>();
        for (Plugin plugin : project.getBuildPlugins()) {
            String ga = plugin.getGroupId() + ":" + plugin.getArtifactId();
            if (session.getProjects().stream()
                    .anyMatch(p -> Model.id(p).equals(ga) && Model.built(p, plugin.getVersion()))) {
                continue;
            }
            for (PluginExecution execution : plugin.getExecutions()) {
                for (String goal : execution.getGoals()) {
                    MojoExecution m = new MojoExecution(plugin, goal, execution.getId());
                    MojoDescriptor descriptor;
                    try {
                        descriptor = plugins.getMojoDescriptor(plugin, goal, project.getRemotePluginRepositories(),
                                session.getRepositorySession());
                    } catch (Exception e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                    String phase = execution.getPhase() == null || execution.getPhase().isBlank()
                            ? descriptor.getPhase() : execution.getPhase().trim();
                    int at = Model.index(phase);
                    if (at < 0 || at > Model.index(last)) {
                        continue;
                    }
                    m.setLifecyclePhase(phase);
                    m.setMojoDescriptor(descriptor);
                    configurator().configure(project, m, false);
                    finish(m);
                    out.add(m);
                }
            }
        }
        return out;
    }

    private MojoExecutionConfigurator configurator() {
        MojoExecutionConfigurator configurator = configurators.get("default");
        if (configurator == null) {
            throw new IllegalStateException("Maven has no default MojoExecutionConfigurator");
        }
        return configurator;
    }

    /**
     * The execution's configuration as Maven finishes one it plans: each parameter of the descriptor, as
     * configured (by its name, else its alias) and merged with the descriptor's default, and nothing else
     * ({@code DefaultLifecycleExecutionPlanCalculator.finalizeMojoConfiguration}, Maven 3.9.11).
     */
    static void finish(MojoExecution m) {
        MojoDescriptor descriptor = m.getMojoDescriptor();
        Xpp3Dom configured = m.getConfiguration() == null ? new Xpp3Dom("configuration") : m.getConfiguration();
        Xpp3Dom defaults = MojoDescriptorCreator.convert(descriptor);
        Xpp3Dom finished = new Xpp3Dom("configuration");
        if (descriptor.getParameters() != null) {
            for (Parameter parameter : descriptor.getParameters()) {
                Xpp3Dom value = configured.getChild(parameter.getName());
                if (value == null && parameter.getAlias() != null) {
                    value = configured.getChild(parameter.getAlias());
                }
                value = Xpp3Dom.mergeXpp3Dom(value, defaults.getChild(parameter.getName()), Boolean.TRUE);
                if (value != null) {
                    value = new Xpp3Dom(value, parameter.getName());
                    String implementation = value.getAttribute("implementation");
                    if ((implementation == null || implementation.isEmpty()) && parameter.getImplementation() != null
                            && !parameter.getImplementation().isEmpty()) {
                        value.setAttribute("implementation", parameter.getImplementation());
                    }
                    finished.addChild(value);
                }
            }
        }
        m.setConfiguration(finished);
    }

    /** The switches a skip is said by, each a boolean parameter. */
    static final Set<String> SKIPS = Set.of("skip", "skipTests", "skipITs", "skipExec", "skipMain");

    /**
     * Whether the execution is skipped as the build is configured: one of its switches ({@link #SKIPS}) is
     * true. Tycho's surefire reads {@code skip} only where {@code skipTests} has no value. A switch that
     * cannot be evaluated is taken as not skipping, so that what the execution reads is fetched.
     */
    static boolean skipped(ExecutionContext context) {
        MojoDescriptor descriptor = context.execution().getMojoDescriptor();
        if (descriptor == null || descriptor.getParameters() == null) {
            return false;
        }
        MojoExecution execution = context.execution();
        boolean tycho = "org.eclipse.tycho".equals(execution.getGroupId())
                && "tycho-surefire-plugin".equals(execution.getArtifactId());
        for (Parameter parameter : descriptor.getParameters()) {
            if (!SKIPS.contains(parameter.getName())
                    || !("boolean".equals(parameter.getType()) || "java.lang.Boolean".equals(parameter.getType()))) {
                continue;
            }
            try {
                if (tycho && "skip".equals(parameter.getName())) {
                    Xpp3Dom preferred = context.parameterNode("skipTests");
                    if (preferred != null && context.evaluateLeaf(preferred) != null) {
                        continue;
                    }
                }
                Xpp3Dom node = context.parameterNode(parameter.getName());
                if (node != null && Boolean.parseBoolean(String.valueOf(context.evaluateLeaf(node)).trim())) {
                    return true;
                }
            } catch (NotCacheableException unknown) {
                // not known to skip: fetched
            }
        }
        return false;
    }
}
