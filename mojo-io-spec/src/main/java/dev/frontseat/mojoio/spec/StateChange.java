package dev.frontseat.mojoio.spec;

/**
 * One change a mojo execution made to the in-memory Maven project. Kinds (state format 2):
 *
 * <ul>
 *   <li>{@code compileSourceRoot} / {@code testCompileSourceRoot}: value = added root;</li>
 *   <li>{@code property}: name = property, value = new value;</li>
 *   <li>{@code propertyRemoved}: name = property;</li>
 *   <li>{@code artifactFile}: value = the project's main artifact file;</li>
 *   <li>{@code attachedArtifact}: name = the artifact's identity, {@code name=value} pairs joined by {@code &}, each
 *       value URL-encoded: {@code type}, {@code classifier}, and its handler's {@code extension}, {@code directory},
 *       {@code packaging}, {@code language}, {@code addedToClasspath} and {@code includesDependencies}; value = the
 *       attached file;</li>
 *   <li>{@code pomFile}: value = the project's POM file, where a mojo set another;</li>
 *   <li>{@code originalModel}: value = a file whose model a mojo set as the project's original model.</li>
 * </ul>
 *
 * Paths inside values use the tokens {@code @@BASEDIR@@} (the module), {@code @@ROOT@@} (the
 * multi-module root) and {@code @@M2REPO@@} (the local repository), so a state file stays valid when
 * restored into another checkout or machine.
 */
public record StateChange(String kind, String name, String value) {}
