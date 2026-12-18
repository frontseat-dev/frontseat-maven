# The model format (`mojo-io-model` 1)

What `-b mojoio-describe` writes: a reactor's projects as Maven's effective model and its reactor order
say them, and, where the model gives an execution no phase, what the descriptor of a plugin from
outside says.

```
mvn -b mojoio-describe -Dmojoio.describe=model.json validate                               # describe
mvn -b mojoio-describe -Dmojoio.describe=model.json -Dmojoio.resolve=dependencies validate  # with each project's dependencies
mvn -b mojoio-describe -Dmojoio.describe=model.json -Dmojoio.resolve=build validate         # a fetch: all an offline build reads
```

`mojoio-describe` is a Maven builder. Maven hands it the reactor once its projects are read and sorted,
after every lifecycle participant's `afterProjectsRead`. It writes the model and builds nothing. Maven
calculates a project's build plan only when a builder builds that project, so describing calculates
no plan, and reads no plugin of the reactor: a reactor that builds a plugin it uses can be described
before that plugin is built. The one plugin it reads is the descriptor of one from outside, where the
model gives an execution of it no phase (see `executions`). Ask with a phase (`validate`), never a goal: Maven reads a goal's
descriptor to segment it. Build extensions and lifecycle participants are loaded by Maven itself,
before mojo-io is asked anything.

`mojoio.describe` may name several files, comma-separated, and each is written the same model.

## Shape

Plain JSON. Paths are relative to the reactor's directory (the directory of the POM Maven is
given, `-f`, else the top project's; not Maven's multi-module directory, which is wherever a `.mvn`
is found above), `/`-separated, and `""` for that directory itself. Projects are listed in
Maven's reactor order.

```jsonc
{
  "format": "mojo-io-model",
  "version": 1,
  "projects": [
    {
      "id": "com.example:app",
      "version": "1.0",
      "path": "app",
      "packaging": "jar",
      "poms": ["app/pom.xml", "pom.xml"],
      "buildDirectory": "app/target",
      "artifact": { "path": "app/target/app-1.0.jar", "extension": "jar" },
      "deploy": { "id": "releases", "url": "https://…" },
      "upstream": [
        { "id": "com.example:parent", "as": "parent", "needs": null },
        { "id": "com.example:lib", "as": "dependency", "scope": "compile", "needs": "process-classes" },
        { "id": "com.example:codegen-maven-plugin", "as": "plugin", "needs": "package" }
      ],
      "executions": [
        { "plugin": "org.apache.maven.plugins:maven-surefire-plugin", "version": "3.5.2",
          "goal": "test", "id": "default-test", "phase": "test" },
        { "plugin": "com.example:codegen-maven-plugin", "version": "1.0",
          "goal": "generate", "id": "gen", "phase": null }
      ],
      "inputs": ["app/**", "!app/target/**", ".mvn/**", "pom.xml"],
      "resolved": [
        { "coordinate": "org.slf4j:slf4j-api:jar:2.0.16", "for": "dependency", "scope": "compile",
          "via": "org.slf4j:slf4j-api", "repository": { "id": "central", "url": "https://…" },
          "sha256": "…", "path": "org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar" }
      ]
    }
  ]
}
```

A reader refuses a `format` or `version` it does not know.

## Fields of a project

| Field | What it is |
|---|---|
| `id` | `groupId:artifactId`. |
| `version` | The project's version, as its model says it: with a release's versions mapped, where the build is told them ([Release versions](../README.md#release-versions)). |
| `path` | The project's directory. |
| `packaging` | The project's packaging. |
| `poms` | Its POM, then each parent's, as long as the parent's POM is beneath the reactor's directory. |
| `buildDirectory` | `build.directory`. |
| `artifact` | The main artifact the project's package leaves, predicted from the model, or `null` (see below). |
| `deploy` | Where a deploy publishes its releases: `distributionManagement.repository`'s `id` and `url`, as inherited and interpolated, or `null`. |
| `upstream` | Every reactor project it needs, however far, each once, in reactor order (see below). |
| `executions` | The executions of its effective model's build plugins, the packaging's default bindings among them, one entry per goal: `plugin` (`groupId:artifactId`), `version`, `goal`, `id` (the execution's) and `phase`, as the model writes it; where it writes none, the phase the plugin's descriptor binds the goal to, as Maven plans it, where the plugin is from outside the reactor and can be read where Maven is (a fetch's repository, or online); else `null`, which only the plugin's descriptor would say (a plugin the reactor builds, or one not at hand). |
| `inputs` | What a tool that cannot see what Maven reads keys the project's tasks on (see below). |
| `resolved` | With `mojoio.resolve` only: each artifact from outside the reactor the project reads, with what it is for. |

### `artifact`

Predicted from the model, with no plugin read: the extension is the packaging's artifact handler's,
and the directory, name and classifier are the ones the packaging's package execution
(`default-<goal>`, bound to `package`) is configured with in the effective model, active profiles
included (`outputDirectory`, `finalName`, `classifier`, as Maven's jar, war, ear, ejb and rar plugins
name them). Where the model does not configure one, the build's directory and final name are used.

It is `null` where the packaging binds nothing to `package`, where that execution writes a
classifier (what it writes is attached, and is no main artifact), or where one of those parameters
is written as an expression the model leaves to the plugin (`${…}`).

The prediction is checked when the project is built: told where a tool expects the main artifact
(`mojoio.artifact.expect`), a run says by name where Maven made it elsewhere, or made none. It fails
nothing. A release (`mojoio.release.artifact`) copies the file Maven made, wherever it is.

Not followed: a path that only a parameter's default property makes (a property the plugin's
descriptor names as the default of `outputDirectory`, say). Reading it would need the descriptor.

### `upstream`

Each entry has `id`, `as` (why it is needed), `scope` (for a direct dependency) and `needs`: the
phase of it that must be done, by Maven 3's name, or `null` for all it binds.

| `as` | What it is | `needs` |
|---|---|---|
| `dependency` | A dependency of the project that the reactor builds at that version, of any scope, and what that brings at compile and at run time. | `process-classes` for a plain main artifact; `package` for an attached artifact (a classifier, or a type that implies one) or an archive; the phase the Shade plugin replaces the main artifact by, where it does. |
| `plugin` | A build plugin of the project, or of a project it needs, or a dependency of one, that the reactor builds at that version, and what each needs at run time: Maven loads them packaged. A dependency that is also one of these is said as a `plugin`. | `package` |
| `configuration` | A project a plugin's configuration names by its coordinate, and what Maven puts before it. | `null` |
| `parent` | A parent of the project, or of a project it needs. | `null` |
| `maven` | A project Maven puts before it for no reason its model says (a build extension's, as Tycho's). | `null` |

`needs` is what the project's compile needs. What packages the project needs, besides, each
`dependency` of compile or runtime scope (or of no `scope`, which one it brings with another is)
packaged: Maven packages a war, a Spring Boot jar or an assembly with them. A task that waits on every
entry at its `needs`, and from the package on, on those dependencies packaged, waits longer than
Maven's own links would, never shorter.

### `inputs`

Globs, relative to the reactor's directory, a `!` before what is left out: the project's directory,
less its build directory and its modules' directories; the POMs of its parents that are not in it;
the reactor's `.mvn`; and every path a value of its plugins' configuration names that exists beneath
the reactor's directory and outside the project's (a directory as `<path>/**`).

Not held: a mojo that reads a file outside its project that nothing in its configuration names (a
default path, a file found by walking up) is not seen. A tool that observes what each task reads
does not need this field.

### `resolved`

With `mojoio.resolve=dependencies`: the project's own dependencies, of every scope, from its model
alone, with no plugin read. With `mojoio.resolve=build`, besides:

- each build plugin of the model that the reactor does not build and that an execution binds up to
  `verify` (an execution with no phase in the model is placed by its plugin's descriptor), with its
  dependencies;
- what the project adds to a plugin the reactor builds (`<plugin><dependencies>`), with its
  dependencies;
- the compiler's annotation processor path;
- the providers Surefire and Failsafe run the tests with, asked of the plugin itself;
- what Tycho reads of p2.

A plugin the reactor builds is never resolved nor loaded. An execution that only a forked lifecycle
runs, which the model does not name, is not walked: its plugin is not fetched, and an offline build
that runs it fails, saying it was not fetched.

Each entry: `coordinate` (`groupId:artifactId:extension[:classifier]:version`), `for`
(`dependency`, `plugin`, `annotation-processor`, `test-provider`), `scope` (a dependency's, or
`null`), `via` (the dependency or plugin it came through), `repository` (`id` and `url` it was
resolved from, or `null`), `sha256` and `path` (in the local repository).

A version that floats is refused by name (`floating-version`): a range, `LATEST`, `RELEASE`. So is
a SNAPSHOT from outside the reactor (`snapshot`) and a plugin with no version
(`unversioned-plugin`). Resolving needs a local repository of its own (`-Dmaven.repo.local`), other
than `~/.m2/repository` (`shared-repository`).
