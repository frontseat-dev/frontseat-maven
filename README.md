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
| **Maven extension** (`mojo-io-maven-extension`) | An ordinary core extension (`.mvn/extensions.xml` or `-Dmaven.ext.class.path`) for Maven 3.9 and 4: **describing** (`-b mojoio-describe`), **state record/replay**, and **handing built artifacts** to Maven by path. | No |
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
| `mojoio.resolve` | unset | With `mojoio.describe`: `dependencies` resolves each project's own dependencies, from its model alone, and lists them in the model (`resolved`); `build` resolves, besides, every artifact an offline build up to `verify` reads: each external build plugin bound up to `verify`, what a project adds to a reactor plugin, the compiler's annotation processors, the providers Surefire and Failsafe pick, and what Tycho reads of p2. Either refuses by name a version that floats (a range, `LATEST` or `RELEASE`), a SNAPSHOT from outside the reactor and a plugin with no version, which no fetch can hold. |
| `mojoio.only` | unset | Comma-separated project ids (`groupId:artifactId` or `artifactId`). Other projects in the reactor replay their state but run no mojos, so `-pl app -am -Dmojoio.only=app` builds only `app` against its upstream projects' outputs ([rules](docs/state-format.md#replay-rules)). |
| `mojoio.from` | unset | A phase of the default lifecycle. Of the projects `mojoio.only` selects, executions bound before it are not run: their recorded state is replayed, as an earlier run of the project left it. |
| `mojoio.omit` | unset | Comma-separated `groupId:artifactId:goal`; executions of those goals are not run (a build that runs no test leaves out the goals that run them). |
| `mojoio.artifacts` | unset | Comma-separated `groupId:artifactId:version[:extension[:classifier]]=path`: built reactor artifacts by path, which Maven is answered with where its reactor has none, as for a plugin the reactor builds and an earlier run packaged. Each path must exist. |
| `mojoio.artifact.expect` | unset | Where a tool expects the main artifact of the one project whose mojos run; once the build has passed, mojo-io says by name where Maven made it elsewhere, and fails nothing. |
| `mojoio.testReport` | unset | Where the run's test report is written (see [Test reports](#test-reports)). |
| `mojoio.release.version` | unset | The version a release builds at. A project whose mojos run (`mojoio.only`) and whose own version is another is refused by name before anything runs: `[mojo-io] REFUSED release-version: the project <groupId>:<artifactId> is at version <its version> in its POM, and is released at <version>.` `0.0.0-dev`, what a build that is no release is given, checks nothing. |
| `mojoio.release.unserved` | unset | Comma-separated project ids (`groupId:artifactId`) a tool does not release. Told a release's version, other than `0.0.0-dev`, the build is refused by name before anything runs (`release-not-served`). |
| `mojoio.release.artifact` | unset | Where the main artifact of the one project whose mojos run is copied once the build has passed; refused by name (`release-artifact`) where Maven made no main artifact file, or where not one project's mojos ran. |
| `mojoio.release.pom` | unset | Where that project's POM is written once the build has passed: as its file says it, but with the version Maven built it at where its version or its parent's is made of Maven's CI-friendly properties (`${revision}`, `${sha1}`, `${changelist}`), and each of those the build was told (`-Drevision=…`) said as told in its own properties, as the build had it whatever profile is active, and in each profile that defines it, so that whoever reads it from a repository reads the version it is published at. Read and written in the encoding the POM says. Asked for without `mojoio.release.artifact`, the POM is written alone. Told a release's version, a POM of a model other than 4.0.0 is refused by name (`release-pom-model`): Maven 4 publishes a consumer POM made of it, which is not made here. |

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
| `mojo-io-maven-extension` | The core extension: the describing builder, the execution strategy, project-state diff and replay, the reader of handed artifacts, resolution for a fetch. |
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
