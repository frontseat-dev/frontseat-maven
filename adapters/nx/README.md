# @mojo-io/nx

An Nx plugin for Maven builds, built entirely on mojo-io's tool-agnostic contract: the
[model](../../docs/model.md), the [state files](../../docs/state-format.md) and single-task
invocations. It's an *adapter*: nothing in mojo-io knows about Nx.

## What it does

- **Projects** come from `mvn -b mojoio-describe -Dmojoio.describe=<file> validate`, which reads no
  plugin and builds nothing, cached on the POMs, `.mvn/`, the user's `settings.xml`, the JDK and the
  plugin options. Nodes come from each project's `id`, `path` and `packaging`; edges from its
  `upstream`.
- **Targets** are the stages of the default lifecycle: `compile` (validate to process-classes),
  `test` (generate-test-sources to test), `package` (prepare-package to package) and `verify`
  (pre-integration-test to verify). A stage in which none of the project's executions is bound is a
  no-op; an execution the model gives no phase makes every stage run. Every other lifecycle phase is a
  no-op target on the stage that does it, so `nx run-many -t verify` (or any phase) works like
  `mvn <phase>`.
- **`dependsOn`:** `compile` waits on each upstream project at the stage its `needs` falls in (all
  of it, `verify`, where it needs all); each later stage waits on the project's stage before it.
- **Running a target** runs that stage in one invocation, through mvnd when available (with
  `-Dmvnd.duplicateDaemonGracePeriod=3h`, so the daemons of parallel targets stay warm):
  `-pl <id>,<upstream> -am -Dmojoio.only=<id> -Dmojoio.from=<first phase> [-Dmojoio.omit=…] <last phase>`.
  The extension replays the recorded state of everything else (artifact files, attached artifacts,
  generated source roots, JaCoCo's `argLine`), so restored outputs are enough to continue.
- **Cache inputs:**
  - the project's `inputs` as the model says them, and its POMs;
  - the outputs of the tasks it depends on, transitively (`dependentTasksOutputFiles`), which covers
    the classpath: Maven's classpaths are transitive, so a change two modules up changes the hash;
  - with the `resolve` option, the sha256 of every external dependency the model resolved.
- **Cache outputs:** the build directory, less what a later stage writes by Maven's plugins'
  defaults (test classes, reports, archives), less Maven's `maven-status`, and less the state files of
  executions bound in another stage.

## Limits

- **Inputs are a project's, not a stage's.** A change to a test source runs the project's `compile`
  again too; what depends on its classes stays cached where the classes are the same.
- **An execution the model gives no phase is in every stage's outputs.** Its state file is written
  by whichever stage runs it, and a stage's outputs are hashed by what depends on it as they are on
  disk: right after a fresh checkout is restored, the first change can run more than it needs.
- **External dependencies count by coordinates** unless `resolve` is on: a SNAPSHOT dependency from
  outside the workspace that was re-resolved under the same version doesn't change a target's hash.
- **The model is cached** on the files above. Environment variables or system properties that POMs
  read aren't part of that: after changing one, run `nx reset`.
- **A mojo that reads a file outside its project that nothing in its configuration names** is not in
  the inputs ([model](../../docs/model.md#inputs)).

## Setup

1. Add the mojo-io extension to `.mvn/extensions.xml` (see the main README).
2. Add the plugin to `nx.json`:
   ```json
   { "plugins": ["@mojo-io/nx"] }
   ```

Options (`plugins[].options`):

| Option | Default | |
|---|---|---|
| `maven` | `$MOJOIO_MAVEN`, else `mvnd` if on `PATH`, else `mvn` | Maven executable for describing and targets. Use mvnd: it saves JVM and Maven startup on every target. |
| `omit` | `[]` | `groupId:artifactId:goal` to leave out of every target (`-Dmojoio.omit`). |
| `resolve` | `false` | Describe with `-Dmojoio.resolve=dependencies`, so that each project's external dependencies key its targets by their sha256. Needs a local repository of its own (`-Dmaven.repo.local=…` in `args`). |
| `args` | `[]` | Extra Maven arguments for every call. |

## Proof: `e2e/run.mjs`

```bash
mise run install                 # mojo-io into ~/.m2, for .mvn/extensions.xml
mise run e2e:nx                  # from the repository root; MOJOIO_MAVEN=/path/to/mvnd, E2E_SKIP_PERF=1
```

It uses Nx's self-hosted remote cache protocol (`e2e/cache-server.mjs`) as the shared cache between
checkouts, and checks:

1. **Cold build:** Nx runs every task. Classes, resources, jar contents and test results are identical
   to raw `mvn verify`.
2. **Fresh checkout, shared cache:** every task is restored and none runs. Outputs are identical to raw
   Maven.
3. **Continuing after a restore:** plain Maven continues on a copy of the restored checkout (app tests
   run with the JaCoCo agent, through replayed state).
4. **Changing a `lib-core` test:** `lib-core`'s tasks re-run; `app`'s compile and test stay cached.
   Outputs are identical to raw Maven on the changed sources.
5. **Speed on a 20-module reactor:** raw mvn and mvnd against Nx cold (outputs checked against raw
   Maven), Nx warm (fresh checkout with a shared cache), Nx after a change.
