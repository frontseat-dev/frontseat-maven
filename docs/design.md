# Design notes

## Goal

Let build systems (Frontseat, Nx, Bazel-like tools) cache and sandbox Maven work a project and a stage
at a time, without forking Maven. mojo-io describes a reactor from Maven's effective model alone
([model](model.md)) and carries the in-memory project state from one Maven invocation to the next;
the build system caches, sandboxes and checks writes. Plugins stay unchanged, and none is read to
describe a reactor. The same jar runs on Maven 3.9 and 4. [maven4-proposal.md](maven4-proposal.md)
describes how more of this could become part of Maven itself.

## Hook points

The extension is loaded as a core extension (`.mvn/extensions.xml` or `-Dmaven.ext.class.path`). Its
realm has maven-core as parent, so internal components such as `LifecycleDependencyResolver` can be
injected.

- **Describing** is a Maven builder, `mojoio-describe` (`-b mojoio-describe`). Maven hands a builder
  the sorted reactor and calculates a project's build plan only when a builder builds it, so the
  builder writes the model and calculates no plan (`LifecycleStarter`, Maven 3.9 and 4).
- **Running**: Maven resolves `org.apache.maven.plugin.MojosExecutionStrategy` from the container and
  passes it every project's list of mojo executions plus a `MojoExecutionRunner` that runs one of
  them. We register `MojoIoExecutionStrategy` with `@Priority(10)`, so it wins over
  `DefaultMojosExecutionStrategy`. `maven-build-cache-extension` uses the same mechanism.
- **Plugins the reactor builds**: Maven 3 plans every project of the build from its plugins' descriptors
  before the execution strategy is called. So once the projects are read (`afterProjectsRead`), a task
  replays the packaged state of the reactor plugins its projects use, and Maven finds their jars in its
  reactor.

## Per invocation

- **Describe** (`-b mojoio-describe -Dmojoio.describe=<file> validate`): the model, written and
  nothing built. With `mojoio.resolve`, the artifacts from outside the reactor are resolved and
  listed; a fetch (`build`) may load an external plugin (Surefire's and Failsafe's, to ask which
  providers they run; Tycho's, to mirror p2), never one the reactor builds.
- **A task** (`-pl <id>,<upstream> -am -Dmojoio.only=<id> [-Dmojoio.from=<phase>] [-Dmojoio.omit=…]
  <phase>`): projects not selected run nothing. The selected project first replays the recorded state
  of its upstream projects and of its own executions that do not run (those bound before
  `mojoio.from` among them, but for the goals `mojoio.rerun` names), then each execution runs.
  `ProjectState` is snapshotted around it, and the diff is written to the execution's state file.
- **A release** (a task of every released project, with `mojoio.versions`, `mojoio.rerun` and
  `deploy -DaltDeploymentRepository=local::file:<directory>`): projects a tool built and keeps at another
  version are packed again at the release's. Maven's model has the mapped versions from the start of the
  session; the state replayed is the kept build's. What cannot be replayed runs again, and a replayed
  POM that says another version is refused
  ([Releasing a build kept at another version](../README.md#releasing-a-build-kept-at-another-version)).

### What the build system owns

The build system runs each task, checks its writes and caches the result, ideally in a fresh input
root with the task's inputs and the outputs of the tasks it depends on. The extension replays only
state within what the task's upstream covers, so a shared workspace with outputs of later tasks from
an earlier build is safe too ([replay rules](state-format.md#replay-rules)).

### Hooks

A *hook* is any way a mojo affects other mojos or the build outside its own outputs. Running one
stage at a time in an external build system only works if every hook is carried across.

| Hook | Examples | Mechanism |
|---|---|---|
| **Process lifetime:** setup and teardown around a phase | `jetty:start`/`stop`, `exec:java` servers, docker start/stop | A stage runs its phases in one Maven invocation, so a phase and its `pre-`/`post-` (Maven 4 `before:`/`after:`) hooks run together. |
| **Project-property handoff** | `jacoco:prepare-agent` → `argLine`, buildnumber, port reservation | Recorded and replayed state. |
| **System-property handoff** | `properties:set-system-properties` | Recorded and replayed like project properties. JVM/runtime prefixes (`java.`, `os.`, `user.`, …) are ignored. |
| **Side outputs written inside another mojo's process** | Agents in the test JVM (JaCoCo `.exec`, profilers), test code writing files | Whatever the task writes in the build directory, which the build system takes from the task's sandbox. |
| **Model and lifecycle hooks of extensions** | flatten, CI-friendly versions, `@Execute` forks | Extensions run in every Maven process, so every task sees them. |

#### Maven 4

In Maven 4, `before:`/`after:` hooks exist for every phase, and Maven 3's phases are aliases of them
(`process-resources` = `after:resources`, `process-classes` = `after:compile`, `prepare-package` =
`before:package`, `pre-integration-test` = `before:integration-test`). `mojoio.from` and the model's
`needs` say phases by Maven 3's names; a Maven 4 phase is read as the last Maven 3 phase it covers.

The concurrent builder (`-b concurrent`) calls the execution strategy once per lifecycle step, with
partial plans. State is replayed before the first step, so an execution that runs later in the same
build already finds its own earlier changes in place, and its diff misses them. The strategy remembers
what it replayed and merges back the records that still hold after the execution runs
(`Maven4HooksIT.concurrentBuilderKeepsRecordedState`). Separately, in 4.0.0-rc-7 the concurrent builder
misorders Maven 3-style bindings even without mojo-io: it builds no jars and runs `jacoco:report` before
the tests. That's a Maven issue, not ours.

### Path normalization

`@@BASEDIR@@` (the module), `@@ROOT@@` (the multi-module root) and `@@M2REPO@@` (the local repository)
replace absolute paths in recorded state. The longest match wins, and matches must fall on path
boundaries, so recorded `argLine` values and artifact files are relocated on replay. The model's paths
are relative to the reactor's directory.

### Project state

`ProjectState` captures compile and test source roots, resources, properties, the artifact file,
attached artifacts, the POM file, the original model, project context values and (in sequential
builds) system properties. Replayable diffs are: added source roots, property set/remove, the artifact
file, newly attached artifacts (with the handler each was attached with), the POM file a mojo set, an
original model the POM file holds, text context values and system properties. Removed source roots,
changed resources, replaced attachments, a project moved to another directory, an original model no
file holds and a text context value removed make the recorded state incomplete instead of being
dropped: the build that records it logs `[mojo-io] INCOMPLETE`, and it is not replayed. A context value
that is no text (what Tycho keeps of a project it computed) is not recorded.

**Main risk:** a mojo can change things the diff can't see: static fields, the session.

## Things the ITs caught

- **Restoring `target/` isn't enough.** Without the recorded project state, a build continued from
  restored outputs can't resolve `app → lib-core` (the artifact file is lost) and loses JaCoCo's
  `argLine`. Hence the state files (`ToolAgnosticIT`).

## Known limitations

- Replaying state that refers to a local-repository file (the JaCoCo agent jar) needs that file on the
  machine running the task. Without it, the state isn't replayed and the log says why.
- The model says what Maven's model says before anything runs, and nothing a plugin says: an
  execution with no phase in the model has none in it, and the main artifact is a prediction
  ([model](model.md)).
- A plugin the reactor builds and uses as a build extension, or a core extension the reactor builds,
  cannot be described before it is built: the extension changes how Maven reads the model.
