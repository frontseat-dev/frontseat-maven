package dev.frontseat.mojoio.extension;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluationException;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * Everything a descriptor needs to describe the inputs and outputs of one mojo execution in the task
 * graph. The mojo does not run and no dependencies are resolved: classpaths are described by scope.
 */
public final class ExecutionContext {

    private final MavenSession session;
    private final MavenProject project;
    private final MojoExecution execution;
    private final PathNormalizer normalizer;
    private final PluginParameterExpressionEvaluator evaluator;

    public ExecutionContext(MavenSession session, MavenProject project, MojoExecution execution,
                            PathNormalizer normalizer) {
        this.session = session;
        this.project = project;
        this.execution = execution;
        this.normalizer = normalizer;
        this.evaluator = new PluginParameterExpressionEvaluator(session, execution);
    }

    public MavenSession session() {
        return session;
    }

    public MavenProject project() {
        return project;
    }

    public MojoExecution execution() {
        return execution;
    }

    public PathNormalizer normalizer() {
        return normalizer;
    }

    public Path basedir() {
        return project.getBasedir().toPath().toAbsolutePath().normalize();
    }

    /** Raw configuration node for a parameter, or {@code null}. */
    public Xpp3Dom parameterNode(String name) {
        Xpp3Dom config = execution.getConfiguration();
        return config == null ? null : config.getChild(name);
    }

    /**
     * Evaluates a parameter the way Maven would: its configured value, falling back to its default
     * expression. A node with children evaluates to a list of its children's values.
     */
    public Object parameter(String name) throws NotCacheableException {
        int dot = name.indexOf('.');
        if (dot > 0) {
            // A value inside a parameter of nested configuration, e.g. archive.manifestFile.
            Object outer = parameter(name.substring(0, dot));
            Xpp3Dom node = parameterNode(name.substring(0, dot));
            for (String part : name.substring(dot + 1).split("\\.")) {
                node = node == null ? null : node.getChild(part);
            }
            return outer == null || node == null ? null : evaluate(node);
        }
        if (execution.getMojoDescriptor() != null && execution.getMojoDescriptor().getParameterMap() != null
                && !execution.getMojoDescriptor().getParameterMap().containsKey(name)) {
            // A declaration written for another version of the plugin: refuse rather than hash nothing.
            throw new NotCacheableException("the declaration references parameter '" + name + "', which "
                    + execution.getArtifactId() + ":" + execution.getVersion() + ":" + execution.getGoal()
                    + " does not have");
        }
        Xpp3Dom node = parameterNode(name);
        return node == null ? null : evaluate(node);
    }

    public Object evaluate(Xpp3Dom node) throws NotCacheableException {
        if (node.getChildCount() > 0) {
            List<Object> values = new ArrayList<>();
            for (Xpp3Dom child : node.getChildren()) {
                values.add(evaluate(child));
            }
            return values;
        }
        return evaluateLeaf(node);
    }

    /**
     * A leaf's value as Maven's configurator would compute it: the configured expression, or the
     * {@code default-value} when that is absent or evaluates to {@code null}.
     */
    public Object evaluateLeaf(Xpp3Dom node) throws NotCacheableException {
        Object value = evaluateExpression(node.getValue());
        if (value == null) {
            value = evaluateExpression(node.getAttribute("default-value"));
        }
        return value;
    }

    /**
     * A property the parameter's value is made of that nothing defines before the build runs, or
     * {@code null} where every one is defined: Maven evaluates one nothing defines as {@code null}, so what
     * the dry run says of the value is not what it is where a mojo sets the property when the build runs.
     * The expression used is the one Maven's configurator takes: the configured one, or the default where
     * that evaluates to nothing.
     */
    public String undefinedProperty(String parameter) throws NotCacheableException {
        Xpp3Dom node = parameterNode(parameter);
        if (node == null || node.getChildCount() > 0) {
            return null;
        }
        String expression = evaluateExpression(node.getValue()) != null ? node.getValue() : node.getAttribute("default-value");
        return undefinedIn(expression, 0);
    }

    /**
     * What differs each time the build runs, or wherever it runs, that the parameter's value is made of as
     * the POMs write it ({@code ${maven.build.timestamp}}, {@code ${env.…}}), or {@code null}: Maven fixes
     * it when it builds the model, so what the dry run says of the value is not what a later build has.
     */
    public String varyingSource(String parameter) {
        return new WrittenValues(project, execution).varying(parameter);
    }

    private static final java.util.regex.Pattern PROPERTY = java.util.regex.Pattern.compile("\\$\\{([^}]+)}");

    private String undefinedIn(String expression, int depth) throws NotCacheableException {
        if (expression == null || depth > 10) {
            return null;
        }
        java.util.regex.Matcher m = PROPERTY.matcher(expression);
        while (m.find()) {
            // A value of the model is read as the model holds it: Maven's evaluator evaluates what it finds
            // there again, and makes a property nothing defines "null" in it.
            Object value;
            try {
                value = m.group(1).startsWith("project.")
                        ? org.codehaus.plexus.util.introspection.ReflectionValueExtractor.evaluate(m.group(1), project)
                        : evaluateExpression(m.group());
            } catch (Exception e) {
                value = evaluateExpression(m.group());
            }
            if (value == null) {
                return m.group();
            }
            if (value instanceof String text && text.contains("${")) {
                String inner = undefinedIn(text, depth + 1);
                if (inner != null) {
                    return inner;
                }
            }
        }
        return null;
    }

    public Object evaluateExpression(String expression) throws NotCacheableException {
        if (expression == null) {
            return null;
        }
        try {
            return evaluator.evaluate(expression);
        } catch (ExpressionEvaluationException e) {
            throw new NotCacheableException("cannot evaluate '" + expression + "': " + e.getMessage(), e);
        }
    }

    /** A parameter that names files or directories, flattened to absolute paths. */
    public List<Path> parameterPaths(String name) throws NotCacheableException {
        return paths(parameter(name));
    }

    /** A path, or a collection/array of paths (strings, files), flattened to absolute paths. */
    public List<Path> paths(Object value) throws NotCacheableException {
        List<Path> paths = new ArrayList<>();
        collectPaths(value, paths);
        return paths;
    }

    private void collectPaths(Object value, List<Path> out) throws NotCacheableException {
        if (value == null) {
            return;
        }
        if (value instanceof Collection<?> c) {
            for (Object o : c) {
                collectPaths(o, out);
            }
        } else if (value instanceof Object[] a) {
            for (Object o : a) {
                collectPaths(o, out);
            }
        } else if (value instanceof File f) {
            out.add(resolve(f.getPath()));
        } else if (value instanceof Path p) {
            out.add(resolve(p.toString()));
        } else if (value instanceof String s) {
            if (s.isBlank()) {
                return;
            }
            // Some mojos take several files in one comma-separated string (SpotBugs filter files).
            if (s.contains(",") && !java.nio.file.Files.exists(resolve(s))) {
                for (String part : s.split(",")) {
                    if (!part.isBlank()) {
                        out.add(resolve(part.trim()));
                    }
                }
            } else {
                out.add(resolve(s));
            }
        } else {
            throw new NotCacheableException("expected a path but got " + value.getClass().getName());
        }
    }

    private Path resolve(String path) {
        Path p = Path.of(path);
        return (p.isAbsolute() ? p : basedir().resolve(p)).normalize();
    }
}
