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
| `mojoio.resolve` | unset | With `mojoio.describe`: `dependencies` resolves each project's own dependencies, from its model alone, and lists them in the model (`resolved`); `build` resolves, besides, every artifact an offline build up to `verify` reads: each external build plugin bound up to `verify`, what a project adds to a reactor plugin, the compiler's annotation processors, the providers Surefire and Failsafe pick, and what Tycho reads of p2; `deploy` resolves what `build` does, and each external build plugin bound after `verify` through `deploy` (Maven's install and deploy among them), which a session that continues a build runs ([Continuing a build](#continuing-a-build)). Each refuses by name a version that floats (a range, `LATEST` or `RELEASE`), a SNAPSHOT from outside the reactor and a plugin with no version, which no fetch can hold. |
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
| `mojoio.versions` | unset | Comma-separated `directory=version`, each directory read from the directory of the POM Maven is given (the reactor's root): the version a release sets each project to whose POM the directory holds (the deepest directory named, of these and `mojoio.released`). See [Release versions](#release-versions). |
| `mojoio.released` | unset | Comma-separated `directory=version`: each project whose POM the directory holds does not move; what names it names the version it was released at, and it keeps its own version. |
| `mojoio.versions.of` | unset | Comma-separated `groupId:artifactId:version=version`: what another reactor provides, which a place that names it at the first version names at the second. |
| `mojoio.defer` | unset | Comma-separated `groupId:artifactId:goal`: goals that need what the build is not given, as a key (`org.apache.maven.plugins:maven-gpg-plugin:sign`, `org.apache.maven.plugins:maven-jarsigner-plugin:sign`). Given, even naming none (`-Dmojoio.defer=`), the build stops each project before its first execution of one of them, of a goal whose effects mojo-io cannot record, or that reads what a project that stops has not made; see [Continuing a build](#continuing-a-build). |
| `mojoio.continue` | unset | `true`: continue the reactor from what earlier builds recorded, in one session, through the goal asked for (`deploy`); see [Continuing a build](#continuing-a-build). Takes neither `mojoio.only` nor `mojoio.from`. |
| `mojoio.deployed` | unset | A directory: each file Maven deploys in the session is copied beneath it, at the path a repository holds it at, and listed in its `deployed.json`. |
| `mojoio.incomplete` | unset | Where the executions whose state this session recorded incomplete are reported (`{"incomplete": [{"project", "execution", "phase", "reason"}]}`): a change mojo-io saw and cannot replay, which a tool does not continue from. |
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
ahead of mojo-io, or a model kept from an earlier read, would cause (`version-mapping`); and a mapping in the
Maven Daemon without `-Dmvnd.noModelCache=true`, whose models outlive a build (`version-mapping`). With no
mapping, nothing of this runs.

### Continuing a build

A build that has no key (a release's, in a sandbox) builds each project as far as it can, and a later session,
where the keys are, continues the reactor's own lifecycle from there through `deploy`, as an uninterrupted
`mvn deploy` would.

**Where a build stops.** Told `mojoio.defer`, the build stops each project before the first execution, in the
order Maven runs them, that is one of:

- a goal `mojoio.defer` names;
- a goal whose effects mojo-io cannot record: Maven's `install:install` and `deploy:deploy`, which may hand what
  they do to the last project's execution through the session (`installAtEnd`, `deployAtEnd`);
- an execution that reads what a project that stops has not made by then: a dependency it needs through the phase
  that project stops at, or a project its configuration names (the dependency plugin's `artifactItems`), whose
  packaged file it reads.

It is decided before each execution runs, from the model alone; that execution and every one after it, of that
project, are neither run nor replayed (`[mojo-io] STOP` and `DEFER` in the log). mojo-io does not see what a mojo
changes outside the project (a static field, the session, a system property in a parallel build), and promises
nothing of it; a change it sees and cannot replay (a resource directory added, an attachment replaced, the project
moved) is recorded as incomplete and reported (`mojoio.incomplete`): the result of that build is no result to
continue from, and a tool continues from the one before it. Once the session ends, each project whose mojos ran
has the SHA-256 of each file its state names (its main artifact, what it attached, the POM a mojo set) in
`<build directory>/mojo-io/retained`.

**The continuation.** `-Dmojoio.continue` with the build's own arguments (`mojoio.defer`, `mojoio.omit`, profiles,
properties, a mapping) and `deploy` is one session of the reactor. Projects that do not move (`mojoio.released`)
are left out of it, as `-pl '!groupId:artifactId'` leaves them out, and are read from a repository; every other
project takes part, and deploys, or skips its deploy, as its own configuration says. Before anything runs it
refuses by name a project whose recorded state is incomplete or cannot be read (`incomplete-state`,
`state-unreadable`), a file its state names that is not there or holds other bytes than the build left
(`retained-file`), and a project that runs Maven's deploy, not skipped, and names no repository for its version,
in its `distributionManagement` or `altDeploymentRepository` (`nowhere-to-deploy`), which Maven's deploy would
fail only once the rest had run. Then each project's executions are replayed from its recorded state up to where
it stops, which is where its build stopped or the first execution nothing is recorded of, and from there each
runs: signing, what packs the signed file, install, deploy. Maven 3.9's and Maven 4's builders build a project whole
before what depends on it, so what reads a project reads it as it ends. Where the session made a project's files
otherwise than its build left them (a jar signed in place at `verify`, after what others read of it was made; its
artifact pointed at another file; a project the build did not build), each execution of the projects that depend on
it, from the first that reads it on, runs again rather than being replayed, and what reads those in turn is held to
the same rule. An attachment is replayed with the handler it was
attached with, and the POM a mojo set (flatten's, shade's dependency-reduced POM) is the project's again, so what
is deployed is what an uninterrupted deploy deploys. `mojoio.deployed` says what that was: the artifacts Maven's deployer
says it deployed, whatever plugin asked, not the checksums and repository metadata it sends beside them, and a
session whose report could not be kept whole fails. The continuation reads nothing of where the build ran: its root
is the sources, and what the build wrote over them.

Not held: the hashes are of the files the state names; what an execution that runs again in the continuation reads
besides (the classes a jar packs again) is not checked. An execution that runs again does so over what the build
left in its directory, and redoes its work as far as its plugin's own check of what is up to date says: a file
copied with its old time kept (jarsigner's `preserveLastModified`) may not be copied again. A project that reads
another only through files its configuration names beneath that project's directory, with no dependency on it, is
given no order by the reactor. On Maven 4, a project that does not move and that the build built at
the very version it was released at is read from Maven 4's project-local repository, not from a repository. Maven
4's concurrent builder, which hands a project's executions a step at a time, is refused.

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
