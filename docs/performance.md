# Performance

Measured with `mise run perf` (`perf/Bench.java`) on a generated reactor:
- 20 modules in a dependency chain;
- 820 classes, one test class and one jar per module;
- offline;
- median of 3 runs on a 4-core container;
- Maven 3.9 and mvnd 1.0.6 (which embeds Maven 3.9).

| Scenario | mvn | mvn + mojo-io | mvnd | mvnd + mojo-io |
|---|---|---|---|---|
| clean verify | 15.7s | | 12.1s | |
| invocation floor (`-pl m19 -am validate`) | 1.2s | 1.3s | 0.1s | 0.1s |
| one task: `surefire:test` in m19 (`-pl -am -Dmojoio.only`) | | 2.4s | | **0.6s** |

These were measured before mojo-io 0.7, when a single task named its mojos; describing a reactor
(`-b mojoio-describe`) is not measured yet. The invocation floor runs no mojo of the default
lifecycle. The single task ran with the extension recording and replaying state only, as a build
system runs it.

## Build systems: avoid JVM and Maven startup per task

A build system (Nx, Bazel, …) runs one Maven invocation per task. With plain `mvn`, every invocation
pays JVM start, Maven bootstrap and model building: the **invocation floor**, 1.2s here and more
on bigger reactors. Run tasks through **mvnd** instead:
- the floor drops to about 0.1s;
- a single task (`surefire:test` of the last module, against restored upstream outputs) takes 0.6s
  instead of 2.4s.

mojo-io works unchanged under mvnd (`mise run it:mvnd` runs every IT through it). Things to know:
- **Per-build state:** mojo-io keys its per-build state by build session, because one daemon runs many
  builds. (`MavenProject.equals` compares coordinates, so keying by project wrongly treated a module as
  already replayed in the next build.)
- **Parallel modules:** mvnd builds modules in parallel by default. System-property changes are
  therefore not recorded (another module's change could be attributed to the wrong mojo). Every other
  hook works as in a sequential build.
- **Process-lifetime hooks:** an in-JVM server started by a hook lives in the *daemon*, so it outlives
  the invocation that started it. Keep a phase and its hooks in one invocation anyway; under mvnd a
  split doesn't fail, it leaks.

## What a Maven invocation costs

A build system starts one Maven invocation per task. Measured through mvnd on this reactor, without
Nx (the same calls, 4 at a time):

- **A warm call costs about 0.1s** before any mojo runs: the mvnd client connecting, Maven setting up
  the reactor (`-am`) and mojo-io replaying state. The mojos themselves cost the same as in one
  reactor build. So the gap to raw Maven is the number of calls:

  | Tasks per module | Calls | Time |
  |---|---|---|
  | 6 (per phase) | 120 | 24–26s |
  | 3 (per stage) | 60 | 16.1s |
  | 1 (per module) | 20 | 11.7s (raw mvnd: 11.1s) |

- **mvnd stops duplicate daemons after 10 idle seconds.** Parallel calls start extra daemons, each a
  cold JVM. With the default `mvnd.duplicateDaemonGracePeriod` they keep dying and restarting during
  a build: the same 120 calls took 23–39s. Pass `-Dmvnd.duplicateDaemonGracePeriod=3h` (the Nx
  adapter does) and only the first build pays for cold daemons.
- **mvnd can report success without building.** Its builder keeps one cancel flag per daemon, set when
  a client connection drops. A build that starts while the previous connection is still being torn
  down can see the flag, skip every project and exit with success. Seen once in several thousand
  calls. With `mojoio.only`, the extension fails such a build and leaves a marker; the Nx adapter
  retries it once.
- **Maven flags don't help:** `-o`, `-q` and `-nsu` made no measurable difference here.
