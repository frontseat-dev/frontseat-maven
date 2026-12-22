# mojo-io

**A Maven reactor described from its model, and project state carried between Maven invocations, for
build systems.**

mojo-io lets a build system that caches tasks and runs each one in a sandbox (Frontseat, Nx,
Bazel-like tools) build a Maven reactor a project and a stage at a time. It describes the reactor
from Maven's effective model alone, reading no plugin of the reactor, and it records and replays what each mojo
execution changes in the in-memory project, so that the outputs of earlier tasks are enough to run
the next one. mojo-io knows about no build system; tool integrations live outside it, as adapters.

## Architecture

| Layer | What | Knows about tools? |
|---|---|---|
| **Specs** (`mojo-io-spec`) | Versioned, documented formats, JDK-only with no Maven dependency: the [model](docs/model.md) of a reactor, and the [project-state file](docs/state-format.md) that records what each execution changed in the in-memory project. | No |
| **Maven extension** (`mojo-io-maven-extension`) | An ordinary core extension (`.mvn/extensions.xml` or `-Dmaven.ext.class.path`) for Maven 3.9 and 4: **describing** (`-b mojoio-describe`) and **state record/replay**. | No |
| **Adapters** (outside this repo's core) | [Nx](adapters/nx/README.md). Each translates the neutral formats for one tool. | Yes, one tool each |

You don't need a Maven fork or a core patch, and you don't have to change your POMs.

## What the build system owns

mojo-io does not cache anything and does not check what a mojo writes. The build system:
- **caches** each task's outputs and state files, keyed by its own hash of the task's inputs;
- runs each task in a **fresh input root** that holds the task's inputs and the outputs of the tasks
  it depends on, so no output of an earlier build can leak in;
- **checks the writes** of each task.

1. **Read the model.** Run `mvn -b mojoio-describe -Dmojoio.describe=model.json validate`. It builds
   nothing and reads no plugin of the reactor: each project's directory, packaging, POMs, build directory, predicted
   main artifact, the reactor projects it needs and the phase of each it needs, its executions as the
   model writes them, and what it reads ([format](docs/model.md)).
2. **Hash and cache.** Hash a task from its inputs and the hashes of the tasks it depends on. Cache
   its outputs **and its state files** (`target/mojo-io/state/`).
3. **Run one task.** In the task's sandbox, run
   `mvn -pl <id>,<upstream> -am -Dmojoio.only=<id> -Dmojoio.from=<first phase> <last phase>`. The
   extension replays the recorded project state of everything that doesn't run (artifact files,
   generated source roots, properties like JaCoCo's `argLine`), relocated to the sandbox, then runs
   the task's executions and records their state.

mojo-io works on **Maven 3.9 and Maven 4** from the same jar. See the [design notes](docs/design.md),
[performance](docs/performance.md), and a [proposal](docs/maven4-proposal.md) for Maven 4.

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
| `mise run demo -- [--maven4] [--fresh] <goals>` | Run the sample project with the extension, e.g. `mise run demo -- --fresh -b mojoio-describe -Dmojoio.describe=model.json validate`. |
| `mise run install` | Install to `~/.m2` for use via `.mvn/extensions.xml`. |
| `mise run it:mvnd` | Integration tests through the Maven Daemon (`MOJOIO_MVND_HOME` overrides the mise-installed one). |
| `mise run perf` | Benchmark raw Maven vs mojo-io, with mvn and mvnd ([results](docs/performance.md)). |
| `mise run e2e:nx` | The Nx adapter end to end (needs `mise run install`). |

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

Then let your build system describe the reactor and run its tasks (see the
[Nx](adapters/nx/README.md) adapter).

### Settings

Read from `-D` user properties first, then system properties.

| Property | Default | |
|---|---|---|
| `mojoio.describe` | unset | With `-b mojoio-describe`, write the reactor's model ([format](docs/model.md)) to this file and build nothing. Several files, comma-separated, are each written the same model, so a tool can hand each project of a reactor a file of its own. |
| `mojoio.resolve` | unset | With `mojoio.describe`: `dependencies` resolves each project's own dependencies, from its model alone, and lists them in the model (`resolved`); `build` resolves, besides, every artifact an offline build up to `verify` reads: each external build plugin bound up to `verify`, what a project adds to a reactor plugin, the compiler's annotation processors, the providers Surefire and Failsafe pick, and what Tycho reads of p2; `deploy` resolves what `build` does, and each external build plugin bound after `verify` through `deploy` (Maven's install and deploy among them), for a build that ends there ([Releasing a build kept at another version](#releasing-a-build-kept-at-another-version)). Each refuses by name a version that floats (a range, `LATEST` or `RELEASE`), a SNAPSHOT from outside the reactor and a plugin with no version, which no fetch can hold. |
| `mojoio.only` | unset | Comma-separated project ids (`groupId:artifactId` or `artifactId`). Other projects in the reactor replay their state but run no mojos, so `-pl app -am -Dmojoio.only=app` builds only `app` against its upstream projects' outputs ([rules](docs/state-format.md#replay-rules)). |
| `mojoio.from` | unset | A phase of the default lifecycle. Of the projects `mojoio.only` selects, executions bound before it are not run: their recorded state is replayed, as an earlier run of the project left it. |
| `mojoio.omit` | unset | Comma-separated `groupId:artifactId:goal`; executions of those goals are not run (a build that runs no test leaves out the goals that run them). |
| `mojoio.rerun` | unset | Comma-separated `groupId:artifactId:goal`. Executions of those goals bound before `mojoio.from` are run and recorded anew instead of replayed, first and in Maven's order. A goal bound later runs as it would; one `mojoio.omit` names too is omitted. See [Releasing a build kept at another version](#releasing-a-build-kept-at-another-version). |
| `mojoio.testReport` | unset | Where the run's test report is written (see [Test reports](#test-reports)). |
| `mojoio.versions` | unset | Comma-separated `directory=version`, each directory read from the directory of the POM Maven is given (the reactor's root): the version a release sets each project to whose POM the directory holds (the deepest directory named, of these and `mojoio.released`). See [Release versions](#release-versions). |
| `mojoio.released` | unset | Comma-separated `directory=version`: each project whose POM the directory holds does not move; what names it names the version it was released at, and it keeps its own version. |
| `mojoio.versions.of` | unset | Comma-separated `groupId:artifactId:version=version`: what another reactor provides, which a place that names it at the first version names at the second. |
| `mojoio.reactors` | unset | Comma-separated POMs, or directories holding one, of other reactors of the repository, read from the reactor's root: read as written beside this one, so that the directories map what they provide too. |

### Release versions

A build told a mapping (`mojoio.versions`, `mojoio.released`, `mojoio.versions.of`) builds at those versions
with no source rewritten. Before Maven reads the reactor for the build, mojo-io has Maven read it as it is
written (with the reactors `mojoio.reactors` names; Maven 3.9's project builder, Maven 4's model builder), and
learns each project's present version and what each version expression evaluates to. Then every place of a
POM where a coordinate's version is written (the project's own, its parent, dependencies, managed dependencies
and imports, plugins, managed plugins, plugins' dependencies, build extensions, and the same in each profile)
whose group and artifact are a mapped project's, and whose version, as Maven evaluates it there, is that
project's present version, says the new version, literally: as Maven 3.9 reads the POM, through a
`ModelProcessor`, and as Maven 4 reads it, through the SPI `ModelTransformer`. A place is read by Maven's own
interpolator, as Maven reads the model in that session (user and system properties, the environment as
`${env.…}`): outside a profile, or in an active one, with the properties Maven merged for the active profiles
(the later in the POM over the earlier); in an inactive profile, with that profile's own properties over the
project's. What Maven does not evaluate there (an unset variable, `${settings.…}`) it reads as written, and so
it names no version and is left alone; where Maven cannot build a project so, the build fails, before anything
runs, saying what Maven says. Properties are never changed, so a version
written plainly, held in a property, inherited or `${revision}` is mapped alike, while a deliberate reference to
another version and every coordinate of another project are left alone. A project that does not move
(`mojoio.released`), or that no directory maps, keeps its own version: where it inherited it from a parent that
moves, its present version is written in its POM.

A place a parent writes is read by Maven in every project that inherits it, with that project's properties,
`${project.version}` and the parent's profiles as Maven activates them in that project. The parent's place is mapped
as the parent reads it. A project that inherits it reads what it reads there: the new version where it names a
mapped project at its present version, else what Maven's interpolator makes of it in the project at its mapped
version. Where that is not what it would inherit (a child that says `lib.version` is 1.2.0 under a parent whose
place now says 1.4.0), its POM is given an entry of its own, as flatten writes one: a copy of the parent's entry
(scope, optional, exclusions and all, as Maven takes a project's own entry whole) at that version, or, where its own
entry of the key writes no version, that version. An import it inherits is given it of its own with every other
import it inherits, in Maven's order, since the first import of a managed entry wins. Maven's inheritance then gives
the project that version in the build and to whoever consumes the POM it publishes. What a project inherits, and
from where, is known by where Maven says it read each version (its input locations); imports, which an effective
model keeps none of, are read from the parents' POMs.

Once the projects are read, each is held to what the mapping decided, and refused by name (`version-mapping`)
before anything runs where it is not: every version Maven read where it says, every BOM it imports, and, of every
dependency and managed dependency, its scope, whether it is optional, its exclusions and the BOM it is managed by, as
the reactor read as written said them; and no project may still name a mapped project at the version it moves from.
A property that itself derives from `${project.version}` is read at its value as written, so a place that reads it
and differs between a parent and a child can be refused there. So is a project whose inherited imports must change where
Maven orders imports otherwise than its POM's own section, then what it inherits (Maven 3.9 puts a project's own
profiles' imports before what it inherits; Maven 4 puts a parent's profiles' imports after what that parent
inherits): the imports are held to what Maven imported as written, mapped, and the BOM each managed entry comes from to
what it came from as written, and a difference is refused, never published.

Once the projects are read, and before any mojo runs, the POM of each project whose mojos run, with the same
places changed and every other character kept, is written beside it as `.mojo-io-` and its own file's name
(`.mojo-io-pom.xml`, as flatten writes `.flattened-pom.xml`) and made the project's POM file: what Maven 3.9 installs and deploys, and Maven 4's build POM;
Maven 4's consumer POM is made from the mapped model. It is removed when the session ends.

Refused by name: a directory mapped that is not there (`version-mapping`); a project mapped to a version that
is no SNAPSHOT whose POM names a SNAPSHOT (`snapshot-reference`), as Maven's release plugin refuses one: its
parent, dependencies, build and report plugins and build extensions as Maven built them, and the dependencies
and plugins its own POM manages; a POM Maven read without its places, which another component that reads POMs
ahead of mojo-io, or a model kept from an earlier read, would cause (`version-mapping`); a mapping in the
Maven Daemon without `-Dmvnd.noModelCache=true`, whose models outlive a build (`version-mapping`); and what a
release over a kept build would get wrong
([Releasing a build kept at another version](#releasing-a-build-kept-at-another-version)). With no mapping, nothing
of this runs.

### Releasing a build kept at another version

A build tool that builds and caches every project at one version (`0.0.0`) releases by running the end of the
lifecycle again at the release's versions, over the outputs and state files that build left. Nothing is compiled
again. The normal way is one Maven for all projects of the release:

```bash
mvn -pl <id>,<id>,… -am \
  -Dmojoio.only=<id>,<id>,… -Dmojoio.from=prepare-package \
  -Dmojoio.versions=<directory>=<version>,… \
  -Dmojoio.rerun=<groupId:artifactId:goal>,… \
  -Dmojoio.omit=<groupId:artifactId:goal>,… \
  deploy -DaltDeploymentRepository=local::file:<staging directory>
```

Each project is packed, installed and deployed at its release version into the staging directory, in a
repository's layout; the tool signs and uploads it once the whole build has passed. Maven orders the projects, and
builds them in parallel with `-T`. The local repository is written too (`install`).

What the tool must get right:

- **`mojoio.versions` names every project of the reactor that a released one names**: its parent, where the
  published POM keeps it, its dependencies, the BOMs it imports. One that is not released now is named at its last
  released version; where a released archive nests its jar, name it in `mojoio.only` too and do not upload it, or
  the jar nested is the one built at the other version. A project the map does not name keeps the version it was
  built at, and is named at it.
- **`mojoio.rerun` names the goals bound before `mojoio.from` that write the version**: flatten, Spring Boot's
  `build-info`, the plugin plugin's `descriptor` of a Maven plugin, `resources:resources` where a resource is filtered
  with it. Rerunning `resources:resources` copies whatever lies in the resource directories at that time, build
  output written there included.
- **`mojoio.omit` names what a release does not run again**: tests and checks.
- **The build directories are the release's afterwards.** A goal run again writes where it wrote before, at the
  release's version, its state included: hand them to no later task.

A goal bound before `mojoio.from` whose recorded state cannot be replayed (it added a resource directory, for example)
runs again without being named, as the release would lack what it did; name it in `mojoio.omit` where only tests need
it.

What was made before `mojoio.from` and is not run again keeps the version it was built at: a version compiled into
classes, a generated document. One case is refused by name (`version-mapping`), saying the goal to run again: a POM a
replayed goal set for the project that says another version than the project is at. Nothing else of this is detected.

Also possible:

- **One Maven per project.** Each runs after those of the reactor projects it needs. Run before them, it packs
  the jars they were built with at the other version under the release's names, and nothing fails.
- **`mojoio.released=<directory>=<version>`** for a project that is not released now: Maven then reads that project
  from a repository instead of the reactor, so the POM published at that version must be complete, with its parent
  and everything it names.
- **From `generate-test-sources`**, where the build is kept only through `process-classes`.

Maven 4 publishes the consumer POM it makes of the mapped model, which keeps the parent, and the POM a goal set
(flatten's) beside it as the build POM: release the parent with what inherits from it. The Maven Daemon needs
`-Dmvnd.noModelCache=true`. For an offline release, fetch with `mojoio.resolve=deploy`, which resolves the install
and deploy plugins too.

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

Published: `mojo-io-parent`, `mojo-io-spec` and `mojo-io-maven-extension`, all in group
`dev.frontseat.mojoio`, and the extension's jars as one archive, `mojo-io-<version>.tar.gz`, on the
GitHub release of the tag.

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
| `mojo-io-spec` | The formats: the model's constants, state files, JSON. JDK only, so it can be adopted anywhere. |
| `mojo-io-maven-extension` | The core extension: the describing builder, the execution strategy, project-state diff and replay, resolution for a fetch. |
| `mojo-io-it` | Integration tests that fork real Maven 3.9 / 4 builds of the projects in `src/it/projects`, some through a small sandboxed reference build system (`ReferenceBuildSystem`). |
| `mojo-io-dist` | The extension's jars as one archive, built reproducibly. |
| `mise.toml`, `mise-tasks/` | Toolchain and tasks. |
| `adapters/nx` | [@mojo-io/nx](adapters/nx/README.md): an Nx plugin built on the model. An adapter outside the core, with an end-to-end check against raw Maven. |
| `docs/` | [Design notes](docs/design.md), [performance](docs/performance.md), formats ([model](docs/model.md), [state](docs/state-format.md)), [Maven 4 proposal](docs/maven4-proposal.md). |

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
`complete: false`. Maven keeps its normal exit code. Describing a reactor writes no test report.

## Licence

Apache-2.0: see [LICENSE](LICENSE).
