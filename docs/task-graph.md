# Task graph format (`mojo-io-task-graph`, version 1)

A tool-agnostic description of a Maven build as tasks, for build systems that cache tasks and run
each one in a sandbox (Nx, REAPI grids, Bazel-like tools). The schema is
[`task-graph-1.schema.json`](../mojo-io-spec/src/main/resources/dev/frontseat/mojoio/spec/task-graph-1.schema.json).

## Producing it

```bash
mvn verify -Dmojoio.graph.output=target/graph.json
```

This is a **dry run**: every mojo execution of the requested goals is described, and none runs.
Dependencies are not resolved either, so the export is fast and works on a fresh checkout. Ask for
the goals you want described; `verify` covers the default lifecycle up to packaging and tests.

Name several files, comma-separated (`-Dmojoio.graph.output=graph.json,app/graph.json`), and each is
written the same graph: a build system that gives each project of a reactor a file of its own names
them all.

### Resolving for a build that cannot download

```bash
mvn verify -Dmojoio.resolve=true -Dmojoio.graph.output=target/graph.json -Dmaven.repo.local=fetched
```

With `mojoio.resolve`, the dry run also resolves every artifact the build reads, and lists each in its
project's `resolved`: the project's dependencies (every scope), each mojo's plugin with its
dependencies, the test providers surefire and failsafe pick when tests run (Surefire's own mojo is
asked which, through the methods its execution calls before a test runs, and resolves them itself)
and the compiler's annotation processor path. Run where the network is reached, it leaves in the local repository all that an
offline build of the same POMs reads (`mvn -o -Dmaven.repo.local.tail=fetched …`). It refuses by name,
before anything is fetched for them, what no fetch can hold:

| Reason | What |
|---|---|
| `floating-version` | A version range, `LATEST` or `RELEASE`, in a dependency, its dependencies or a plugin's. |
| `snapshot` | A SNAPSHOT from outside the reactor. |
| `unversioned-plugin` | A plugin, or an annotation processor, the project names with no version; and a goal of the command line whose plugin a project does not version, named `groupId:artifactId:goal`, or by a prefix Maven finds among the project's plugins, for each project of the session that Maven runs the goal in: the top-level project, and every project where the goal does not aggregate. |
| `test-provider` | A Surefire or failsafe that cannot be asked which provider it runs the tests with. |
| `shared-repository` | A fetch into no repository of its own: none named, a nonempty repository for an online fetch, or `~/.m2/repository`, which a fetch would make the same each time and so take from a person and other builds what they keep. Name one with `-Dmaven.repo.local` or settings' `<localRepository>`. |
| `plugin-prefix` | A goal of the command line named by its plugin's prefix (`versions:help`, `versions:2.18.0:help`) that Maven finds in no plugin of a project, as Maven's own prefix resolver answers, for each project of the session that Maven runs the goal in (the top-level project, and every project where the goal does not aggregate), and so reads from what a repository lists of a group's plugins, which follows upstream and which a fetch does not keep. A prefix of a plugin the project has (`surefire:test`, `spotless:check` with Spotless declared) is not refused, nor a phase, Maven 4's `before:` and `after:` phases among them. Declare the plugin, or name it by its coordinates, `groupId:artifactId:version:goal`. |

Each is printed as `[mojo-io] REFUSED <reason>: …`.

A fetch then makes its repository the same whenever it is made of the same POMs, so two fetches leave the
same bytes: it takes out what the resolver writes of when and from where it asked, and not of what it
found. `*.lastUpdated`, `resolver-status.properties`, each repository's `maven-metadata-<id>.xml`,
`.meta/prefixes-*`, resolver 2's `.locks` and every directory left empty are removed; `_remote.repositories`
loses its date and is sorted; Tycho's `.headers` lose when they were fetched. An offline build reads none
of what is removed: no version is taken from a repository's metadata, for a dependency or a plugin
(`floating-version`, `unversioned-plugin`), and no plugin from what a repository lists of a group's plugins
(`plugin-prefix`).

Not held: Tycho. A fetch does not turn p2's mirrors off, does not fetch the jars Tycho's classpath
contributors add (OSGi's specification packages), and leaves `.meta/p2-*` in the order it was fetched. A
pull request that fetches Tycho's target platform with Tycho's own `mirror-target-platform` replaces this.

Not held: a fetch made with Maven 4 and used directly as `maven.repo.local` by Maven 3.9 offline does not
answer for its artifacts. Maven 4's resolver records the repository each came from by its id and a sha1 of
its address, which Maven 3.9's does not read as the repository it is asked for. Build offline with the
Maven line that fetched, or read the fetch as `maven.repo.local.tail`, which either line reads.

## Content

```jsonc
{
  "format": "mojo-io-task-graph", "version": 1,
  "workspaceRoot": "/abs/path/of/checkout",      // what {workspaceRoot} stood for
  "maven": "3.9.11", "goals": ["verify"],
  "projects": [{
    "id": "com.example:app", "version": "1.0", "path": "app", "packaging": "jar",
    "dependsOn": ["com.example:parent", "com.example:lib-core"],   // reactor edges
    "poms": ["{projectRoot}/pom.xml", "{workspaceRoot}/pom.xml"],   // pom and in-workspace ancestors
    "buildDirectory": "{projectRoot}/target",  // where the project's build writes
    "mainArtifact": {                       // null for a POM's project (below)
      "execution": "org.apache.maven.plugins:maven-jar-plugin:3.4.1:jar@default-jar",
      "path": "{projectRoot}/target/app-1.0.jar", "kind": "file", "reason": null },
    "distributionManagement": {             // null where the model says neither (below)
      "repository": { "id": "github", "url": "https://maven.pkg.github.com/example/app" },
      "snapshotRepository": null },
    "loadFiles": [],                       // files build extensions read while the project loads (see below)
    "configurationReferences": [],         // reactor projects named in plugin configuration
    "reactorReferences": [],               // every reactor project a task needs: add them to -pl
    "externalDependencies": ["org.junit.jupiter:junit-jupiter-api:jar:5.11.4:test", "…"],
    "executions": [{                                                // in execution order
      "id": "org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile@default-compile",
      "plugin": "org.apache.maven.plugins:maven-compiler-plugin", "version": "3.13.0",
      "goal": "compile", "executionId": "default-compile", "phase": "compile",
      "invocation": "org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile@default-compile",
      "canonicalPhase": "compile",         // Maven 3 name (Maven 4 reports e.g. "after:resources" = "process-resources")
      "runTogether": null,                 // or e.g. "integration-test" for a phase and its hooks
      "fingerprint": "9f2c…",              // config + plugin + JDK + values; null if not cacheable
      "declaredBy": "built-in",            // or "plugin …", "project .mvn/plugin-io/x.xml", or null
      "cacheable": true, "reason": null,
      "skip": false,                       // true: a switch (skip, skipTests, …) skips it as configured;
                                           // null: a mojo nobody declares runs before it and may set one
      "inputs": [
        { "name": "compileSourceRoots", "kind": "files", "paths": ["{projectRoot}/src/main/java"], "includes": [], "excludes": [] },
        { "name": "compilePath", "kind": "classpath", "scope": "compile" }
      ],
      "outputs": [ { "name": "outputDirectory", "path": "{projectRoot}/target/classes", "kind": "directory", "includes": ["**/*.class"], "excludes": [] } ],
      "stateFile": "{projectRoot}/target/mojo-io/state/maven-compiler-plugin-compile-default-compile.state"
    }],
    "resolved": [{                         // with mojoio.resolve only
      "coordinate": "org.junit.jupiter:junit-jupiter-api:jar:5.11.4",
      "for": "dependency",                 // or "plugin", "test-provider", "annotation-processor"
      "scope": "test", "via": "org.junit.jupiter:junit-jupiter-api",
      "repository": { "id": "central", "url": "https://repo.maven.apache.org/maven2" },
      "sha256": "…", "path": "org/junit/jupiter/junit-jupiter-api/5.11.4/junit-jupiter-api-5.11.4.jar"
    }]
  }]
}
```

### The main artifact

`mainArtifact` is what a project's packaging leaves as Maven's main artifact: the one output of the
execution Maven binds to the package phase for that packaging, by its lifecycle mapping (the mapping of an
extension's packaging, such as `bundle` or Tycho's, included), resolved as that execution is configured.
Maven names such an execution `default-<goal>`, and a project configures it by that id, so an
`outputDirectory` on `default-jar`, or a `finalName` an active profile sets, is in the path. It is `null`
where the packaging binds nothing to package (`pom`). Where no file can be said, `path` is `null` and
`reason` says why:

- the execution has no plugin-io declaration (`war`, `bundle`, Tycho's packagings, unless one is added),
  does not run (rebound to no phase), is skipped or may be, or the executions write no one output;
- it is not described, as where its file is named by a property nothing defines before the build runs
  (Maven makes it `null`, and a mojo may set it), or by what Maven fixes when it builds the model and
  differs each time, or wherever, the build runs (`${maven.build.timestamp}`, `${env.…}`), read as the
  POMs write it;
- it is classified: what it writes is attached, and Maven's main artifact has no file;
- it writes nothing where there is nothing to package, or may (`skipIfEmpty`);
- it writes outside the project's directory.

A property the POM defines that a mojo sets otherwise when the build runs names the file as the model
was built: so does Maven (`MainArtifactIT`).

### Where a deploy publishes

`distributionManagement` is where a deploy of the project publishes, as its effective model says: its
`repository` and `snapshotRepository`, each by the `id` a settings file's server is matched by and its `url`,
inherited from its parents and interpolated as Maven builds the model. A repository the model does not say is
`null`, and so is `distributionManagement` where it says neither. What a command line gives a deploy instead
(`altDeploymentRepository`) is no part of the model, and not said.

### Placeholders

- `{projectRoot}`: the project's directory.
- `{workspaceRoot}`: the multi-module root.
- `{localRepository}`: the local Maven repository.

Consumers substitute their own values.

### Inputs

| kind | Meaning for a consumer |
|---|---|
| `files` | Hash the files and trees in `paths`. Under a directory, only files selected by `includes`/`excludes` (Ant patterns; empty `includes` = everything). |
| `classpath` | The `scope` classpath (compile, test, runtime, …). It consists of the outputs of the `dependsOn` projects plus the external dependencies of that scope. Hash those, or depend on the upstream tasks. |
| `value` | A value as known at export time, e.g. a property the mojo reads. |

Besides the declared inputs, a conservative consumer also hashes `poms`: they hold the plugin
configuration, which the graph doesn't evaluate. The JDK is part of every fingerprint.

### Projects a task needs beyond `-am`

A task runs as `mvn -pl <id> -am …`, and Maven's `-am` follows the dependencies it knew when it
sorted the reactor. Some projects are missing from it:

- **`configurationReferences`**: reactor projects named by `groupId`/`artifactId` in plugin
  configuration, such as a Tycho target definition or a `build-tools` module of checkstyle rules.
  Every task of the project depends on all of their tasks.
- **Dependencies added while loading.** Eclipse Tycho adds the bundles, features and units a project
  requires to its model after Maven sorted the reactor. They are in `dependencies`, with edges to
  their package tasks.

`reactorReferences` lists all of them, transitively: put them in `-pl` next to the task's project
(`-pl <id>,<ref>,… -am`). Maven's reactor order doesn't know these references either, so order tasks
by `dependsOn`, not by their position in the file.

### Files read while a project loads

Some build extensions read project files before any mojo runs: Tycho reads `MANIFEST.MF`,
`feature.xml`, `build.properties` and the target definition to compute dependencies and resolve the
target platform. Without them Maven can't even load the project. Their `plugin-io.xml` names them
in a `projectLoad` element, and the graph lists the matching files of each project as `loadFiles`.
A build system that runs a task in a sandbox provides the `loadFiles` of the task's project and of
its `reactorReferences`, and hashes them.

### Outputs and state

Cache and restore `outputs` **and** `stateFile` together. The state file records what the execution
changed in the in-memory project; the extension replays it in the tasks that come after it (see
[state format](state-format.md)). Without it, restored outputs can be unusable: for example, a
downstream module can no longer resolve its upstream module, and JaCoCo's agent isn't attached.

An output with `"observed": true` (tests, agents) is known only after the run: it is whatever the
execution writes under `path` (the build directory) matching `includes`/`excludes`, minus the
execution's `ignoredWrites`. A build system takes those files from the task's sandbox.

## Caching Maven tasks in a build system

mojo-io neither caches nor checks what a mojo writes: the build system does both. It owns three
things:

- **A fresh input root per task.** Each task runs in a sandbox that holds only the task's declared
  inputs (with `poms`, `loadFiles` and `.mvn/`) and the outputs of the tasks in its `dependsOn`,
  transitively.
- **The write check.** After a task, the build system compares the sandbox with the task's declared
  outputs: a file written outside the outputs, the observed outputs, the `ignoredWrites` and the
  state files is an undeclared write, and the task's result must not be cached. Maven itself writes
  too: Maven 4's consumer poms (`consumer-*.pom`, already in every execution's `ignoredWrites`) and its
  project-local repository under `.mvn/target/`.
- **The cache.** Keyed by its own hash of the task, holding the task's outputs and state files.

All it needs is in the graph:

1. **Tasks.** Use each project's ready-made `tasks`. Each one groups executions by the chosen
   [granularity](#granularity) (by default a stage: compile, test, package, verify) and lists its
   `dependsOn` task ids (see [Phase links](#phase-links) below). To build
   tasks yourself, group by `canonicalPhase`, which is the same on Maven 3 and 4. Executions sharing a `runTogether` value (a phase
   with its `pre-`/`post-` or Maven 4 `before:`/`after:` hooks) **must** be one task. Hooks hold
   process-local state: a server started in `pre-integration-test` dies with that Maven process.
2. **Task hash.** Combine:
   - the members' `fingerprint`s, which cover what the build system can't hash itself (evaluated
     plugin configuration, plugin version and dependencies, JDK, value inputs);
   - the `files` inputs;
   - `poms` and `externalDependencies`;
   - the hashes of the tasks in the task's `dependsOn`, which also cover the classpath.
   In Nx, put the fingerprints into the task's options, which Nx hashes.
3. **Cache.** Store each member's `outputs` and its `stateFile`, and for observed outputs what the task
   wrote there. On a hit, copy everything back.
4. **Run one task.** In the task's sandbox, run
   `mvn -pl <id>[,<reactorReferences>] -am -Dmojoio.only=<id> <invocation>...`.
   - `-am` puts the upstream projects in the reactor, so their outputs resolve.
   - `mojoio.only` makes sure only this project's mojos run. If the build ends without failing and
     without building a selected project, the extension fails it (and leaves
     `target/mojo-io/not-built` in that project): an empty result must never be cached as a success.
   - The extension replays the recorded state of everything that doesn't run: artifact files,
     attachments, generated source roots, properties like JaCoCo's `argLine`. It only trusts state
     within what the task's `dependsOn` covers: an upstream project's state through the phase the
     task needs it at, the project's own state through the task's last phase. So a shared workspace
     that holds outputs of later tasks from an earlier build (an old jar) is safe too
     ([replay rules](state-format.md#replay-rules)).

Fingerprints include stamp values such as the project version as they are, because a build system
restores outputs byte for byte: a version bump changes the fingerprint of every execution whose
configuration or value inputs contain the version (a jar's name, a filtered resource), and those
tasks re-run.

`ExternalBuildSystemIT` does exactly this, with a small reference implementation
(`ReferenceBuildSystem`) that runs each task in a sandbox and fails a task that writes undeclared
files, at `phase` and at `stage` granularity. A fresh checkout is restored entirely from
the build system's cache, and editing one test re-runs exactly that project's `test-compile` and `test` (or its `test` stage).
`HookBracketsIT` shows that splitting a hook bracket breaks the integration tests.

### Phase links

Maven 4 defines the lifecycle as a tree of phases with **links**. A phase waits for phases of the same
project, of its dependencies (in a scope) or of its children. The graph's `lifecycle` section carries
that model. It's read from Maven 4 at run time; on Maven 3 a built-in copy of the Maven 4 default is
used, so the graph is the same on both versions.

The default links, from 4.0.0-rc-7:

| Phase | Waits for |
|---|---|
| `compile` | own `sources`; **dependencies' (compile scope) `ready`** |
| `ready` | own `compile` and `resources` |
| `package` | own `ready`; **dependencies' (runtime scope) `package`** |
| `test-compile` | own `test-sources` and `ready`; dependencies' (test-only) `ready` |
| `test` | own `test-compile` and `test-resources`; **dependencies' (test scope) `ready`** |
| `install`, `deploy` | own `package` |

Each task's `dependsOn` has three parts:
- the previous task of its project;
- for every dependencies-link of its `lifecyclePhases`, the last task of each matching reactor dependency
  with work the linked phase covers;
- for every scope one of its mojos makes Maven resolve (`requiresDependencyResolution` on the
  execution), the "ready" task of each reactor dependency in that scope. The links alone miss this: a
  check bound to `validate` that resolves the test classpath needs the project's test-scope
  dependencies built, although no link of the compile stage asks for them.

Where a task runs code (the test and runtime scopes), it also waits for the compile- and runtime-scoped
reactor dependencies of its dependencies, transitively. A project's own compile task doesn't wait for
its runtime dependencies, so they wouldn't be reached through it.

"Ready" (classes compiled) only serves a dependency on the plain main artifact. A dependency on
anything else needs the upstream project's **package** task instead, because the file only exists once
it's packaged:
- an attached artifact: any classifier (`tests`, `sources`, `javadoc`, …) or a type that implies one
  (`test-jar`, `java-source`, `javadoc`, `ejb-client`);
- an archive such as `war` or `zip`.

Each entry of a project's `dependencies` carries `scope`, `type` and `classifier` for this.

So `app:compile` and `app:test` depend on `lib-core:compile` ("ready"), not on `lib-core:test` or
`lib-core:package`. In `ExternalBuildSystemIT` (at `phase` granularity), changing a `lib-core` test re-runs exactly
`lib-core:test-compile` and `lib-core:test`; every `app` task stays a hit, and with project-level
edges they would all have re-run.

Note: in rc-7, `integration-test` has no link to `package`, and its concurrent builder misorders
integration tests accordingly. Within a project, tasks stay chained in plan order, which keeps the
Maven 3 order.

### Granularity

`executions` are always listed one by one. `mojoio.graph.granularity` sets how `tasks` group them
(the graph's `granularity` field records it):

| Value | Tasks per project | Use when |
|---|---|---|
| `phase` | One per lifecycle phase with its hooks (`runTogether`), e.g. `process-resources`, `compile`, `test-compile`, `test`, `package`. | You want the finest caching and invocations are cheap. |
| `stage` (default) | `compile` (everything up to Maven 4's `ready`: sources, resources, compile), `test` (unit tests), `package`, `verify` (integration tests and verification), `install`, `deploy`. | Usual choice: about half the invocations of `phase`. |
| `module` | One: `build`. | Invocations are expensive (no daemon, remote execution), or you only want module-level caching. |

Every task is one Maven invocation, which costs about 0.1s through mvnd and seconds without a daemon
(see [performance](performance.md#what-a-maven-invocation-costs-and-how-to-pay-it-less-often)).
Bigger tasks mean fewer invocations; smaller tasks mean a change invalidates less.

Phase links hold at every granularity. With `stage`, `app:compile` and `app:test` depend on
`lib-core:compile` only, so changing a `lib-core` test re-runs `lib-core:test` and nothing in `app`
before packaging. With `module`, `app:build` depends on `lib-core:build`.

For a task of several executions:
- **Cacheable** only if every member execution is.
- **Inputs and outputs** are the union of its members', minus files produced by earlier members of
  the same task. (Those don't exist yet when the task is hashed on a fresh checkout.)
- A `runTogether` group is never split: stages are made of whole phases with their hooks.

### Aggregators

An execution with `"aggregator": true` is an aggregator mojo. Invoked as a goal (which is how a task
runs), Maven runs an aggregator **once, for the build's top-level project**, whatever project it is
bound in. So in a task of another project it doesn't run at all, and in the top-level project's task
"the build" is that project and what it depends on, not the whole workspace. Where the aggregate over
the whole build matters (an aggregate BOM, aggregated reports), run that goal in a full build.

### Plugins built in the build

`pluginReactorDependencies` lists the reactor projects a mojo's plugin is made of: the plugin itself
or its `<dependencies>` (for example a build-tools module holding a checkstyle configuration). The task
depends on their package tasks.

### Not cacheable

`cacheable: false` with a `reason` means one of:
- no declaration exists (see [plugin-io](plugin-io.md));
- the declaration says the mojo can't be cached;
- the mojo is an aggregator without a `reactorModels` input, or forks an execution that isn't
  declared (a mojo that forks declared goals is one execution in the graph, with their inputs and
  outputs);
- its configuration names an artifact by a SNAPSHOT version or a range, which can change under the
  same name;
- describing it failed.

A consumer should always run such executions.

### Limitations (v1)

- **Static analysis:** values reflect configuration before anything runs. A value an earlier mojo
  sets at runtime appears with its configured value. For example, the `destfile` of a JaCoCo agent
  that `prepare-agent` adds to surefire's `argLine` isn't listed as a surefire output.
- **Undeclared mojos** are listed but have no inputs or outputs.
