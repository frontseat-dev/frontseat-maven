package dev.frontseat.mojoio.extension;

import java.util.ArrayList;
import java.util.List;
import org.apache.maven.plugin.MojoExecution;

/**
 * A mojo that forks other executions first (e.g. {@code spotbugs:check} forks {@code spotbugs:spotbugs},
 * {@code pmd:check} forks {@code pmd:pmd}) runs them inside its own run: what they resolve, it resolves.
 */
final class ForkedGoals {

    private ForkedGoals() {}

    /** Forked executions of {@code m} in {@code project}; empty when it forks nothing. */
    static List<MojoExecution> of(MojoExecution m) {
        List<MojoExecution> all = new ArrayList<>();
        if (m.getForkedExecutions() != null) {
            m.getForkedExecutions().values().forEach(all::addAll);
        }
        return all;
    }

    /**
     * The widest dependency scope Maven resolves for {@code m}: its own or that of an execution it forks
     * (which runs inside it). {@code null} when none needs resolution.
     */
    static String resolution(MojoExecution m) {
        String widest = scope(m);
        for (MojoExecution fork : of(m)) {
            String s = scope(fork);
            if (s != null && (widest == null
                    || LifecycleModel.resolutionScopes(s).size() > LifecycleModel.resolutionScopes(widest).size())) {
                widest = s;
            }
        }
        return widest;
    }

    private static String scope(MojoExecution m) {
        String s = m.getMojoDescriptor() == null ? null : m.getMojoDescriptor().getDependencyResolutionRequired();
        return s == null || s.isBlank() ? null : s;
    }
}
