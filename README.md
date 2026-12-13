# mojo-io

**Per-mojo inputs, outputs and project state for Maven, for build systems.**

mojo-io makes every Maven mojo execution a well-defined task: what it reads, what it writes, and
what it changes in the in-memory project. It is for build systems that cache tasks and run each one in
a sandbox: Nx, REAPI grids (Buildbarn, BuildBuddy, …), Bazel-like tools. mojo-io knows about none of
them; tool integrations live outside it, as adapters.

## Architecture

| Layer | What | Knows about tools? |
|---|---|---|
| **Specs** (`mojo-io-spec`) | Versioned, documented formats, JDK-only with no Maven dependency: [`plugin-io.xml`](docs/plugin-io.md) declares mojo I/O, the [task graph](docs/task-graph.md) describes a build as tasks (JSON Schema), and the [project-state file](docs/state-format.md) records what each execution changed in the in-memory project. | No |
| **Maven extension** (`mojo-io-maven-extension`) | An ordinary core extension (`.mvn/extensions.xml`) for Maven 3.9 and 4. **Graph export** (a dry run) and **state record/replay**, so the outputs of earlier tasks are enough to run the next one. | No |
| **Adapters** (outside this repo's core) | [Nx](adapters/nx/README.md), [REAPI](adapters/reapi/README.md). Each translates the neutral formats for one tool. | Yes, one tool each |

You don't need a Maven fork or a core patch, and you don't have to change your POMs.

## What the build system owns

mojo-io does not cache anything and does not check what a mojo writes. The build system:
- **caches** each task's outputs and state files, keyed by its own hash of the task's inputs;
- runs each task in a **fresh input root** that holds only the task's declared inputs and the outputs
  of the tasks it depends on, so no output of an earlier build can leak in;
- **checks the writes**: after a task, it compares the sandbox against the task's declared outputs.

The full recipe is in [task graph: caching Maven tasks](docs/task-graph.md#caching-maven-tasks-in-a-build-system):
1. **Read the graph.** Run `mvn verify -Dmojoio.graph.output=graph.json`. This is a dry run that
   describes every mojo execution without running any. The graph gives each execution's inputs,
   outputs, fingerprint and cacheability, and ready-made tasks with their `dependsOn`
   ([format](docs/task-graph.md)).
2. **Hash and cache.** Hash a task from its fingerprints, file inputs, poms, external dependencies and
   the hashes of the tasks it depends on. Cache its `outputs` **and its `stateFile`s**.
3. **Run one task.** In the task's sandbox, run `mvn -pl <id> -am -Dmojoio.only=<id> <invocation>...`.
   The extension replays the recorded project state of everything that doesn't run (artifact files,
   generated source roots, properties like JaCoCo's `argLine`), relocated to the sandbox, then runs
   the task's executions and records their state.

## Performance

One build-system task takes 0.6s through mvnd on a 20-module reactor; a graph export 0.2s. With Nx
and a shared cache, a fresh checkout of that reactor is restored in 1.5s. Details in
[docs/performance.md](docs/performance.md).

mojo-io works on **Maven 3.9 and Maven 4** from the same jar. What each mojo reads and writes is
declared in [`plugin-io.xml`](docs/plugin-io.md), a small format with no Maven dependency.
Plugins can ship it, projects can override it, and Maven 4 could adopt it; see the
[proposal](docs/maven4-proposal.md).

## Status

Working end to end on Maven 3.9.11 and 4.0.0-rc-7. Which plugins are covered, and how well, is
tracked in the [compatibility registry](#plugin-compatibility-registry) below.

A mojo nobody declares is not cacheable: the graph marks its task so, and the build system runs it
every time.

## Plugin compatibility registry

**Statuses:**
- ✅ **verified**: declared, and exercised end to end by the integration tests on both Maven lines
  (built task by task by the reference build system, or checked in the exported graph).
- 🟡 **declared**: a declaration exists and every parameter it references exists in the listed
  versions (checked against each version's `plugin.xml`), but there's no end-to-end IT for it.
- 📄 **example declaration**: not built in; copy the file into `.mvn/plugin-io/`. Verified on a real
  project ([docs/real-projects.md](docs/real-projects.md)).
- ⛔ **not cacheable**: has side effects outside the project, so its task always runs, by design.
- ➖ **not yet**: no declaration, so its task is not cacheable.

| Plugin | Goal | Status | IT-verified version | Parameters checked in | Outputs | Notes |
|---|---|---|---|---|---|---|
| `maven-resources-plugin` | `resources`, `testResources` | ✅ | 3.3.1 | 3.1.0, 3.2.0, 3.3.0, 3.3.1, 4.0.0-beta-1 | copied files | Filtering puts exactly the `${…}`/`@…@` expressions the files reference into the fingerprint. `${maven.build.timestamp}` in a filtered file changes it every time. |
| `maven-compiler-plugin` | `compile`, `testCompile` | ✅ | 3.13.0 | 3.8.1 – 3.14.0 | classes, generated sources, source root, artifact file | **4.x is not compatible** (no `compilePath`/`testPath`) and is not cacheable. Annotation processors in `annotationProcessorPaths` count by coordinates (a version from dependency management included); a SNAPSHOT or range processor version is not cacheable, and one built in the reactor makes the task wait for it. Toolchains are not in the fingerprint. |
| `maven-surefire-plugin` | `test` | ✅ | 3.5.2 | 2.22.2, 3.0.0, 3.2.5, 3.5.2, 3.5.4 | reports, JaCoCo `destfile` | Tests that use the network, a DB, env vars or files outside the project are cacheable too: override with `.mvn/plugin-io/`. With `testFailureIgnore`, failures are cached. |
| `maven-failsafe-plugin` | `integration-test`, `verify` | ✅ | 3.5.2 | 2.22.2, 3.0.0, 3.2.5, 3.5.2, 3.5.4 | reports, summary | Integration tests often reach outside the project; mark them `cacheable="false"` in `.mvn/plugin-io/` if yours do. |
| `maven-jar-plugin` | `jar`, `test-jar` | ✅ | 3.4.2 | 3.2.2, 3.3.0, 3.4.1, 3.4.2 | the jar, artifact file / attached artifact | The jar's name is in the fingerprint, so a version bump re-runs it. |
| `maven-source-plugin` | `test-jar-no-fork` | ✅ | 3.3.1 | 3.2.1, 3.3.0, 3.3.1 | test sources jar, attached artifact | |
| `maven-resources-plugin` | `copy-resources` | 🟡 | | 3.1.0 – 3.3.1 | copied files | Resources written in the plugin configuration are supported. |
| `build-helper-maven-plugin` | `parse-version`, `regex-property`, `regex-properties` | ✅ (`parse-version`) | 3.6.1 | 3.6.0, 3.6.1 | project properties | Only compute properties from their configuration. |
| `maven-source-plugin` | `jar-no-fork` | ✅ | 3.3.1 | 3.2.1, 3.3.0, 3.3.1 | sources jar, attached artifact | The forking `jar` goal is not cacheable (it forks a lifecycle with undeclared mojos); use `jar-no-fork`. |
| `jacoco-maven-plugin` | `prepare-agent` | ✅ | 0.8.12 | 0.8.7, 0.8.10, 0.8.12, 0.8.13, 0.8.14 | `argLine` | Replaying its state needs the agent jar in the local repository; without it the state is not replayed and the build says so. |
| `jacoco-maven-plugin` | `check` | ✅ | 0.8.12 | 0.8.7, 0.8.10, 0.8.12, 0.8.13, 0.8.14 | nothing (fails the build when rules aren't met) | |
| `jacoco-maven-plugin` | `report` | ✅ | 0.8.12 | 0.8.7, 0.8.10, 0.8.12, 0.8.13, 0.8.14 | `site/jacoco` | |
| `maven-checkstyle-plugin` | `check` | 📄 | | 3.6.0 | `checkstyle-result.xml` | Copy [`examples/plugin-io/static-analysis.xml`](examples/plugin-io/static-analysis.xml). Covers the configuration files the plugin points at directly; read the file's notes first. |
| `spotbugs-maven-plugin` | `check` (forks `spotbugs`) | 📄 | | 4.10.4.0 | SpotBugs reports | Same file. One unit with the forked `spotbugs` goal. |
| `maven-pmd-plugin` | `check` (forks `pmd`) | 📄 | 3.28.0 (`ForkedGoalsIT`) | 3.28.0 | `pmd.xml` | Same file. One unit with the forked `pmd` goal. |
| `maven-enforcer-plugin` | `enforce` | 📄 | | 3.6.3 | nothing | Copy [`examples/plugin-io/common-plugins.xml`](examples/plugin-io/common-plugins.xml). Covers rules on the project, the Maven version and the JDK; not rules that read the environment or files. |
| `apache-rat-plugin` | `check` | 📄 | | 0.18 | `rat.txt` | Same file. Input: all of the project's own files. |
| `maven-artifact-plugin` | `check-buildplan` | 📄 | | | nothing | Same file. |
| `maven-remote-resources-plugin` | `process` | 📄 | | 3.3.0 | generated resources | Same file. An execution that adds a resource directory to the project records incomplete state. |
| `maven-bundle-plugin` | `manifest` | 📄 | | | the OSGi manifest | Same file. |
| `maven-site-plugin` | `attach-descriptor` | 📄 | | 3.22.0 | site descriptor, attached artifact | Same file. |
| `maven-changes-plugin` | `changes-validate` | 📄 | | 3.0.0-M3 | nothing | Same file. |
| `japicmp-maven-plugin` | `cmp` | 📄 | | 0.26.2 | `japicmp/` reports | Same file. Input: the built jar; the old version comes from the configuration. |
| `cyclonedx-maven-plugin` | `makeAggregateBom` | 📄 | | 2.9.3 | the aggregate BOM | Same file. An aggregator: cacheable because the declaration covers the whole reactor (`reactorModels`). Needs network access. |
| `spdx-maven-plugin` | `createSPDX` | 📄 | | | the SPDX document | Same file. |
| `moditect-maven-plugin` | `add-module-info` | 📄 | | | the rewritten jar | Same file. |
| `tycho-compiler-plugin` | `compile`, `testCompile` | 📄 | | 5.0.1 | classes | Copy [`examples/plugin-io/tycho.xml`](examples/plugin-io/tycho.xml). p2 bundles count by their qualified versions. Use a fixed or git-based build qualifier. |
| `spring-boot-maven-plugin` | `build-info`, `repackage` | 📄 | | 4.1.0 | `build-info.properties`, the executable jar | Copy [`examples/plugin-io/spring-boot.xml`](examples/plugin-io/spring-boot.xml). Set `project.build.outputTimestamp` for `build-info`. |
| `spring-javaformat-maven-plugin` | `validate` | 📄 | | 0.0.47 | nothing | Same file. |
| `maven-antrun-plugin` | `run` | 📄 | | | whatever it writes | An Ant script can do anything: declare it per project, for one known script ([example](examples/plugin-io/apache-commons-parent.xml)). |
| `maven-javadoc-plugin` | `javadoc`, `jar` | ➖ | | | | |
| `maven-clean-plugin` | `clean` | ⛔ | | | | Deletes outputs; a sandboxed task has nothing to delete. |
| `maven-install-plugin` | `install` | ⛔ | | | | Writes to the local repository; works from replayed state (artifact file + attachments). |
| `maven-deploy-plugin` | `deploy` | ⛔ | | | | Publishes to a remote repository. |

`mise run registry:check` re-verifies the "Parameters checked in" column: it downloads each version
listed in `registry/checked-versions.txt` and checks that every parameter a declaration references
exists on that goal. In the graph, a declaration that references a parameter the mojo doesn't have
(i.e. another plugin version) makes the execution not cacheable, and its `reason` explains why. A plugin's own `META-INF/maven/plugin-io.xml` and a project's `.mvn/plugin-io/` override
the built-in declarations. To add a row, add the declaration to `builtin-plugin-io.xml`, list the
versions in `registry/checked-versions.txt`, run `mise run registry:check`, and add an IT before
marking it ✅.

**Tip:** set `project.build.outputTimestamp` (reproducible builds) in your projects. mojo-io
doesn't need it, but it makes the jars themselves identical across builds, so tasks downstream of a
re-packaged jar stay hits. Maven 4 sets a default.

## Tooling: mise

[mise](https://mise.jdx.dev) pins the JDK and both Maven lines, and defines the tasks. There is no
Maven wrapper.

```bash
mise install            # temurin-21, Maven 3.9.11 and 4.0.0-rc-7
mise tasks              # list tasks
```

| Task | |
|---|---|
| `mise run build` | Compile and package every module, no tests. |
| `mise run test` | Unit tests. |
| `mise run it` | Unit + integration tests; the ITs fork Maven 3.9. |
| `mise run it:maven4` | Integration tests forking Maven 4 (asserts the forked version). |
| `mise run ci` | `it`, `it:maven4` and `it:mvnd`. This is what GitHub Actions runs. |
| `mise run demo -- [--maven4] [--fresh] <goals>` | Run the sample project with the extension, e.g. `mise run demo -- --fresh verify -Dmojoio.graph.output=graph.json`. |
| `mise run install` | Install to `~/.m2` for use via `.mvn/extensions.xml`. |
| `mise run it:mvnd` | Integration tests through the Maven Daemon (`MOJOIO_MVND_HOME` overrides the mise-installed one). |
| `mise run perf` | Benchmark raw Maven vs mojo-io, with mvn and mvnd ([results](docs/performance.md)). |
| `mise run registry:check` | Verify the built-in declarations against every plugin version in `registry/checked-versions.txt`. |

## Use it in a project

After `mise run install` (or with a [published version](#published-versions)), add `.mvn/extensions.xml` to any Maven 3.9+ or 4 project:

```xml
<extensions>
  <extension>
    <groupId>dev.frontseat.mojoio</groupId>
    <artifactId>mojo-io-maven-extension</artifactId>
    <version>0.1.0-SNAPSHOT</version>
  </extension>
</extensions>
```

Then let your build system export the graph and run its tasks (see the [Nx](adapters/nx/README.md) and
[REAPI](adapters/reapi/README.md) adapters). To declare or override a mojo's I/O for one project, for
example to make tests that hit a live service not cacheable, drop a file in `.mvn/plugin-io/`:

```xml
<plugin-io xmlns="urn:mojo-io:plugin-io:1.0">
  <plugin groupId="org.apache.maven.plugins" artifactId="maven-surefire-plugin">
    <mojo goal="test" cacheable="false" reason="integration tests hit a live service"/>
  </plugin>
</plugin-io>
```

### Settings

| Property | Default | |
|---|---|---|
| `mojoio.enabled` | `true` | Master switch. |
| `mojoio.state.enabled` | `true` | Record project-state files in `target/mojo-io/state/` and replay them for executions that don't run. |
| `mojoio.graph.output` | unset | Write the task graph to this file instead of running mojos (dry run). |
| `mojoio.graph.granularity` | `stage` | How the graph groups a project's executions into tasks: `phase`, `stage` (compile, test, package, verify) or `module`. Fewer, bigger tasks mean fewer Maven invocations for a build system ([task graph](docs/task-graph.md#granularity)). |
| `mojoio.only` | unset | Comma-separated project ids. Other reactor projects run no mojos; their recorded state is replayed ([rules](docs/state-format.md#replay-rules)): `-pl app -am -Dmojoio.only=app <invocation>` runs one task of `app` against the outputs of the tasks it depends on. |
| `mojoio.idleExitCode` | unset | A code from 2 to 255 that `mvn` exits with where the build passed and ran no test, so a build system can tell a task with no test from one whose tests passed. Whether a test ran is what Maven did, not what its configuration says. An execution of Surefire `test` or Failsafe `integration-test` that its switches skip as it runs (`skip`, `skipTests`, `skipITs`, `skipExec`) ran none. Any other ran tests where its report directory holds, once it has run, a `TEST-*.xml` that counts one; tests all skipped count. A report an earlier build left counts too, because nothing tells it from one rewritten with the same bytes; such a build exits 0. These are taken to have run tests: an execution told to write no such report (`disableXmlReport`, a `statelessTestsetReporter`); one whose reports cannot be read; any other execution bound to the `test` or `integration-test` phase; and any goal named on the command line (`exec:exec`, say). Not seen: a runner this does not know, bound to another phase (`verify`, say). Frontseat's Maven plugin runs lifecycle phases alone. The decision is made from the result Maven hands its event spies after every lifecycle participant has run, as it stands when the spies are closed, and only where that result has no exception. A dry run (`mojoio.graph.output`) is never idle. A shutdown hook then halts the process with the code as `mvn` exits. Not held: a shutdown hook of another extension still running then is cut short, and the JVM's own exit work (a flight recording's dump, `deleteOnExit`) is not done; a failure after the result (as Maven disposes its container, or closes what its context holds in Maven 4) and an interrupt as the process exits (130) also exit with the code, because the hook cannot read the status the process was exiting with. Enabled like every setting here, by a user or a system property (`-D`, or `MAVEN_OPTS`), and seen with `mojoio.enabled=false` too. Served by Maven's command line alone, with mojo-io as a core extension (`-Dmaven.ext.class.path` or `.mvn/extensions.xml`). That command line is classworlds' `Launcher.main`, directly or through a wrapper's main, into Maven 3's `MavenCli` or Maven 4's `MavenCling` run as itself. Refused by name: in mvnd's daemon; in any other process that embeds Maven, Maven 4's shell among them; and where mojo-io is a build extension of a POM. |
| `mojoio.release.version` | unset | The version a release builds at. A project whose mojos run (`mojoio.only`) and whose POM says another version is refused by name before anything runs: `[mojo-io] REFUSED release-version: the project <groupId>:<artifactId> is at version <its version> in its POM, and is released at <version>.` `0.0.0-dev`, the version Frontseat gives every build that is no release, checks nothing. |
| `mojoio.release.unserved` | unset | Comma-separated `groupId:artifactId` of projects the build system does not release. Told a release's version other than `0.0.0-dev`, the build is refused by name before anything runs: `[mojo-io] REFUSED release-not-served: the project <ids> would be released at <version> …`. A build that is no release is refused nothing. |
| `mojoio.release.artifact` | unset | Where the main artifact of the one project `mojoio.only` names is copied once the build has passed, by a name of the build system's own. Refused by name (`release-artifact`) where Maven left it no file, or where not one project's mojos ran. |
| `mojoio.release.pom` | unset | Where that project's POM is written once the build has passed: as its file says it, but with the version Maven built it at where its version or its parent's is made of Maven's CI-friendly properties (`${revision}`, `${sha1}`, `${changelist}`), and each of those the build was told (`-Drevision=…`) said as told wherever the POM defines it, a profile's among it, and in its properties where it uses it and defines it nowhere, so that whoever reads it from a repository reads the version it is published at. Read and written in the encoding the POM says. Asked for without `mojoio.release.artifact`, the POM is written alone. Told a release's version, a POM of a model other than 4.0.0 is refused by name (`release-pom-model`): Maven 4 publishes a consumer POM made of it, which is not made here. |

## Published versions

Releases go to **GitHub Packages** (`.github/workflows/release.yml`), versioned from
[Conventional Commits](https://www.conventionalcommits.org):

- **A release:** run the *Release* workflow (Actions > Release > Run workflow). With no version given,
  the version comes from the commits since the last `v*` tag: `feat:` makes a minor release, `!` or
  `BREAKING CHANGE:` a major one, anything else a patch release. The maven-release-plugin computes it
  with the [conventional-commits version policy](https://github.com/nielsbasjes/conventional-commits-maven-release).
  The run publishes the artifacts and tags the commit `v<version>`. A version given by hand overrides
  the computed one.
- **A snapshot:** push a commit whose message contains `[publish-snapshot]`.
- **Commit messages:** PRs are rebase-merged, so every commit lands on `main`. CI checks that each one
  is a Conventional Commit: `<type>(<scope>)!: <summary>`, with type `feat`, `fix`, `docs`, `style`,
  `refactor`, `perf`, `test`, `build`, `ci`, `chore` or `revert`.

Published: `mojo-io-parent`, `mojo-io-spec`, `mojo-io-maven-extension` and the REAPI
adapter `mojo-io-reapi`, all in group `dev.frontseat.mojoio`.

GitHub Packages asks for a token even to read, and a core extension is resolved from the repositories
of your `settings.xml`, so a project that uses a published version needs:

```xml
<settings>
  <servers>
    <server>
      <id>github</id>
      <username>YOUR_GITHUB_USER</username>
      <password>A_TOKEN_WITH_read:packages</password>
    </server>
  </servers>
  <profiles>
    <profile>
      <id>mojo-io</id>
      <repositories>
        <repository>
          <id>github</id>
          <url>https://maven.pkg.github.com/frontseat-dev/frontseat-maven</url>
          <snapshots><enabled>true</enabled></snapshots>
        </repository>
      </repositories>
      <pluginRepositories>
        <pluginRepository>
          <id>github</id>
          <url>https://maven.pkg.github.com/frontseat-dev/frontseat-maven</url>
          <snapshots><enabled>true</enabled></snapshots>
        </pluginRepository>
      </pluginRepositories>
    </profile>
  </profiles>
  <activeProfiles>
    <activeProfile>mojo-io</activeProfile>
  </activeProfiles>
</settings>
```

## Repository layout

| Module | |
|---|---|
| `mojo-io-spec` | The formats: `plugin-io.xml` (model, reader, XSD), the task-graph schema, state files, Ant patterns. JDK only, so it can be adopted anywhere. |
| `mojo-io-maven-extension` | The core extension: execution strategy, declaration lookup, graph export, project-state diff and replay. |
| `mojo-io-it` | Integration tests that fork real Maven 3.9 / 4 builds of the projects in `src/it/projects`, some through a small sandboxed reference build system (`ReferenceBuildSystem`). |
| `mise.toml`, `mise-tasks/` | Toolchain and tasks. |
| `adapters/nx` | [@mojo-io/nx](adapters/nx/README.md): an Nx plugin built on the graph. An adapter outside the core, with an e2e proof of correctness and speed. |
| `adapters/reapi` | [REAPI adapter](adapters/reapi/README.md): runs each task as a Remote Execution API action. Proven end to end against Buildbarn. |
| `examples/plugin-io` | Declarations to copy into a project (static-analysis checks, common plugins, Tycho, Spring Boot). |
| `docs/` | [Design notes](docs/design.md), [performance](docs/performance.md), [a real-project trial](docs/real-projects.md), formats ([plugin-io](docs/plugin-io.md), [task graph](docs/task-graph.md), [state](docs/state-format.md)), [Maven 4 proposal](docs/maven4-proposal.md). |

## Development

The ITs copy `mojo-io-it/src/it/projects/<name>` to `mojo-io-it/target/it/<test>/<checkout>/`
and keep every forked build's log there (`build-*.log`, which starts with the Maven version).
Requires JDK 17+. Plain `mvn verify` also works if you'd rather not use mise.

## Test reports

During a normal build, `-Dmojoio.testReport=tests.json` writes a JSON object
with `executed` and `complete`. The path is relative to Maven's base directory
unless absolute. The extension counts completed test cases in the JUnit XML
written by Surefire, Failsafe, and Tycho's `test` and `plugin-test` goals.
Skipped cases and reports left by earlier runs do not contribute.
A failed build, unreadable report, fresh runner diagnostics, or unsupported XML reporter gives
`complete: false`. Maven keeps its normal exit code. Graph-only evaluations
produce no test report.

## Licence

Apache-2.0: see [LICENSE](LICENSE).
