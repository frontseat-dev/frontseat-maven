// @ts-check
/**
 * Nx plugin for Maven, built on mojo-io's model of a reactor (docs/model.md, `mojo-io-model` v1).
 *
 * - Projects come from `mvn -b mojoio-describe -Dmojoio.describe=<file> validate`, which reads no plugin
 *   of the reactor and builds nothing: nodes from each project's id, path and packaging, edges from its `upstream`.
 * - Each project has four targets, the stages of the default lifecycle: compile (validate to
 *   process-classes), test (generate-test-sources to test), package (prepare-package to package) and
 *   verify (pre-integration-test to verify). A stage none of the project's executions is bound in is a
 *   no-op; an execution the model gives no phase makes every stage run.
 * - A target is one Maven invocation, through mvnd when available:
 *   `-pl <id>,<upstream> -am -Dmojoio.only=<id> -Dmojoio.from=<first phase> [-Dmojoio.omit=…] <last phase>`.
 *   The mojo-io extension replays the recorded state of everything that does not run, so restored outputs
 *   are enough to continue the build.
 * - compile waits on each upstream project at the stage its `needs` falls in (all of it where it needs
 *   all); each later stage waits on the project's stage before it, and package on the package of each
 *   dependency of compile or runtime scope, which Maven packages with the project.
 * - Inputs: the model's `inputs` of the project, `resolved[].sha256` where the model has it, and the
 *   outputs of the tasks a target depends on, transitively.
 * - Outputs: the build directory, less what a later stage of the project writes by Maven's conventions
 *   (so that a downstream compile is not keyed on an upstream's tests), and less Maven's bookkeeping.
 *
 * Requires the mojo-io extension in the workspace (.mvn/extensions.xml).
 *
 * Options (nx.json plugins[].options):
 *   maven:    Maven executable (default: $MOJOIO_MAVEN, else mvnd if on PATH, else mvn)
 *   omit:     groupId:artifactId:goal to leave out of every target (default: [])
 *   resolve:  describe with -Dmojoio.resolve=dependencies, so that each project's external dependencies
 *             key its targets by their sha256 (default: false; needs a local repository of its own,
 *             -Dmaven.repo.local, in args)
 *   args:     extra Maven arguments for every call (default: [])
 */
const { createHash } = require('crypto');
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');
const os = require('os');

const CACHE_VERSION = 6;

/** Maven 3 default lifecycle; Maven 4's own phase names are said through these. */
const DEFAULT_LIFECYCLE = ['validate', 'initialize', 'generate-sources', 'process-sources', 'generate-resources',
  'process-resources', 'compile', 'process-classes', 'generate-test-sources', 'process-test-sources',
  'generate-test-resources', 'process-test-resources', 'test-compile', 'process-test-classes', 'test',
  'prepare-package', 'package', 'pre-integration-test', 'integration-test', 'post-integration-test', 'verify',
  'install', 'deploy'];

/**
 * Maven 4's phases that are no Maven 3 phase, each where it runs among Maven 3's, as mojo-io reads them:
 * Maven 4's compile (process-classes, its after:compile) leaves `ready` out, and its package leaves `build`
 * out, so each is where the first phase after it is.
 */
const MAVEN4 = {
  sources: 'process-sources', resources: 'process-resources', 'test-sources': 'process-test-sources',
  'test-resources': 'process-test-resources', ready: 'generate-test-sources', 'unit-test': 'test',
  build: 'pre-integration-test',
};

/** The stages, each from its first phase to its last. */
const STAGES = [
  { name: 'compile', from: 'validate', to: 'process-classes' },
  { name: 'test', from: 'generate-test-sources', to: 'test' },
  { name: 'package', from: 'prepare-package', to: 'package' },
  { name: 'verify', from: 'pre-integration-test', to: 'verify' },
];

/**
 * What a later stage writes in the build directory, by Maven's own plugins' defaults: left out of an
 * earlier stage's outputs, so that a task that reads an earlier stage's outputs is not keyed on it.
 */
const LATER = {
  compile: ['test-classes', 'generated-test-sources', 'test-annotations', 'surefire-reports', 'failsafe-reports',
    'jacoco.exec', 'site', '*.jar', '*.war', '*.ear', '*.zip', '*.tar.gz', 'maven-archiver'],
  test: ['failsafe-reports', 'site', '*.jar', '*.war', '*.ear', '*.zip', '*.tar.gz', 'maven-archiver'],
  package: ['failsafe-reports', 'site'],
  verify: [],
};

/** Bookkeeping of Maven's plugins (absolute paths, times): never an output. */
const BOOKKEEPING = ['maven-status'];

function index(phase) {
  if (phase == null) return -1;
  // Maven 4's hooks are where their phase is, and its priority (package[100]) orders within a phase.
  const bare = phase.trim().replace(/^(before|after|at):/, '').replace(/\[[^\]]*\]$/, '');
  const own = DEFAULT_LIFECYCLE.indexOf(bare);
  return own >= 0 ? own : MAVEN4[bare] ? DEFAULT_LIFECYCLE.indexOf(MAVEN4[bare]) : -1;
}

/** The stage a phase is done by; `null` (all it binds) is verify. */
function stageOf(phase) {
  if (phase == null) return 'verify';
  const at = index(phase);
  const stage = STAGES.find((s) => at >= 0 && at <= index(s.to));
  return stage ? stage.name : 'verify';
}

function mavenExecutable(options) {
  if (options && options.maven) return options.maven;
  if (process.env.MOJOIO_MAVEN) return process.env.MOJOIO_MAVEN;
  for (const dir of (process.env.PATH || '').split(path.delimiter)) {
    if (dir && fs.existsSync(path.join(dir, 'mvnd'))) return 'mvnd';
  }
  return 'mvn';
}

/**
 * Arguments for every Maven call. With mvnd, parallel targets start extra daemons, and mvnd stops such
 * duplicates after 10 idle seconds by default: a build would keep starting cold JVMs. Keep them warm.
 */
function baseArgs(maven) {
  return /mvnd(\.cmd|\.exe|\.sh)?$/.test(maven) ? ['-Dmvnd.duplicateDaemonGracePeriod=3h'] : [];
}

/** Files whose content determines the model: every pom and Maven's own configuration. */
function modelInputs(workspaceRoot, pomFiles) {
  const files = [...pomFiles];
  for (const f of ['.mvn/extensions.xml', '.mvn/maven.config', '.mvn/jvm.config']) {
    if (fs.existsSync(path.join(workspaceRoot, f))) files.push(f);
  }
  return files;
}

/** The user's Maven settings (profiles, properties, mirrors) also shape the effective model. */
function userSettings() {
  const f = path.join(os.homedir(), '.m2', 'settings.xml');
  return fs.existsSync(f) ? fs.readFileSync(f, 'utf8') : '';
}

function hash(...parts) {
  const h = createHash('sha256');
  for (const p of parts) h.update(String(p)).update('\0');
  return h.digest('hex');
}

function javaVersion() {
  try {
    return execFileSync('java', ['-version'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  } catch (e) {
    return String((e && e.stderr) || 'unknown');
  }
}

/** Describes the reactor, cached on the inputs that determine the model. */
function readModel(workspaceRoot, pomFiles, options) {
  const maven = mavenExecutable(options);
  const args = (options && options.args) || [];
  const resolve = Boolean(options && options.resolve);
  const inputs = modelInputs(workspaceRoot, pomFiles);
  const key = hash(CACHE_VERSION, maven, resolve, JSON.stringify(args), javaVersion(), process.env.JAVA_HOME || '',
    userSettings(), ...inputs.map((f) => f + '=' + fs.readFileSync(path.join(workspaceRoot, f), 'utf8')));
  const cacheDir = path.join(workspaceRoot, '.nx', 'workspace-data', 'mojo-io');
  const cached = path.join(cacheDir, `model-${key}.json`);
  if (fs.existsSync(cached)) {
    // createDependencies reads the most recently used model.
    const now = new Date();
    fs.utimesSync(cached, now, now);
    return JSON.parse(fs.readFileSync(cached, 'utf8'));
  }

  fs.mkdirSync(cacheDir, { recursive: true });
  const out = path.join(os.tmpdir(), `mojo-io-model-${process.pid}-${Date.now()}.json`);
  execFileSync(maven, [...baseArgs(maven), '-B', '-q', '-b', 'mojoio-describe', `-Dmojoio.describe=${out}`,
    ...(resolve ? ['-Dmojoio.resolve=dependencies'] : []), ...args, 'validate'],
  { cwd: workspaceRoot, stdio: ['ignore', 'pipe', 'inherit'] });
  const model = JSON.parse(fs.readFileSync(out, 'utf8'));
  fs.rmSync(out, { force: true });
  if (model.format !== 'mojo-io-model' || model.version !== 1) {
    throw new Error(`@mojo-io/nx: unsupported model ${model.format} ${model.version}`);
  }
  fs.writeFileSync(cached, JSON.stringify(model));
  return model;
}

/** Nx project name for a Maven project: artifactId, or groupId.artifactId when artifactIds clash. */
function projectNames(model) {
  const counts = {};
  for (const p of model.projects) {
    const a = p.id.split(':')[1];
    counts[a] = (counts[a] || 0) + 1;
  }
  const names = {};
  for (const p of model.projects) {
    const [g, a] = p.id.split(':');
    names[p.id] = counts[a] > 1 ? `${g}.${a}` : a;
  }
  return names;
}

/** A path or glob of the model, relative to the workspace, as Nx says one. */
function nxPath(p) {
  return p === '' ? '{workspaceRoot}' : `{workspaceRoot}/${p}`;
}

/** Whether an execution is bound in a stage. */
function boundIn(e, stage) {
  const at = index(e.phase);
  return at >= index(stage.from) && at <= index(stage.to);
}

/** The stages a project's executions run in: all of them where one has no phase. */
function stagesRun(project) {
  if (project.executions.some((e) => e.phase == null)) return new Set(STAGES.map((s) => s.name));
  return new Set(STAGES.filter((s) => project.executions.some((e) => boundIn(e, s))).map((s) => s.name));
}

/** Where mojo-io records what an execution changed in the project (docs/state-format.md). */
function stateFile(project, e) {
  return `${project.buildDirectory}/mojo-io/state/${e.plugin.split(':')[1]}-${e.goal}-${e.id}.state`;
}

function targetsFor(project, names, options) {
  const maven = mavenExecutable(options);
  const omit = (options && options.omit) || [];
  const run = stagesRun(project);
  const build = project.buildDirectory;

  // Inputs: what the model says the project's tasks read.
  const inputs = (project.inputs || []).map((i) => (i.startsWith('!') ? `!${nxPath(i.slice(1))}` : nxPath(i)));
  for (const pom of project.poms) inputs.push(nxPath(pom));
  // transitive: Maven classpaths are transitive, so a change two modules up must change this hash too.
  inputs.push({ dependentTasksOutputFiles: '**/*', transitive: true });
  const resolved = hash(...(project.resolved || []).map((r) => `${r.coordinate} ${r.for} ${r.sha256}`));

  const projectList = [project.id, ...project.upstream.map((u) => u.id)].join(',');
  const targets = {};
  STAGES.forEach((stage, i) => {
    const dependsOn = [];
    if (i > 0) {
      dependsOn.push(STAGES[i - 1].name);
      // What packages the project packages its dependencies of compile and runtime scope with it (a war,
      // a Spring Boot jar, an assembly): it waits on their package.
      if (stage.name === 'package') {
        for (const u of project.upstream) {
          const runtime = u.as === 'dependency' && (u.scope == null || u.scope === 'compile' || u.scope === 'runtime');
          if (runtime && names[u.id]) dependsOn.push({ projects: [names[u.id]], target: 'package' });
        }
      }
    } else {
      for (const u of project.upstream) {
        if (names[u.id]) dependsOn.push({ projects: [names[u.id]], target: stageOf(u.needs) });
      }
    }
    if (!run.has(stage.name)) {
      targets[stage.name] = {
        executor: 'nx:noop', dependsOn, cache: true,
        metadata: { technologies: ['maven'], description: `${stage.name}: no execution bound` },
      };
      return;
    }
    const own = project.executions.filter((e) => e.phase == null || boundIn(e, stage));
    const outputs = [nxPath(`${build}/**`)];
    for (const later of [...LATER[stage.name], ...BOOKKEEPING]) {
      outputs.push(`!${nxPath(`${build}/${later}`)}`, `!${nxPath(`${build}/${later}/**`)}`);
    }
    // mojo-io's own directory holds the state of every stage's executions: those bound in another stage
    // are left out. (Nx applies an exclusion to every output, whatever its place in the list.) An
    // execution of no phase is in every stage's outputs.
    outputs.push(`!${nxPath(`${build}/mojo-io/not-built`)}`);
    for (const e of project.executions) {
      if (e.phase != null && !boundIn(e, stage)) outputs.push(`!${nxPath(stateFile(project, e))}`);
    }

    const invocation = [maven, ...baseArgs(maven), '-B', '--no-transfer-progress', '-pl', projectList, '-am',
      `-Dmojoio.only=${project.id}`, ...(i === 0 ? [] : [`-Dmojoio.from=${stage.from}`]),
      ...(omit.length ? [`-Dmojoio.omit=${omit.join(',')}`] : []),
      // Not read by Maven: makes Nx's hash cover the external dependencies the model resolved.
      ...(project.resolved ? [`-Dmojoio.resolved=${resolved}`] : []),
      ...(((options && options.args) || [])), stage.to].join(' ');
    // The extension fails a build that ended without building the selected project and leaves a marker
    // (a rare mvnd race: see docs/performance.md). That failure, and only that one, is retried once.
    // A leftover one is removed first, so that only a failure of this run is retried.
    const marker = `${build === '' ? '.' : build}/mojo-io/not-built`;
    const command = process.platform === 'win32' ? invocation
      : `rm -f ${marker}; ${invocation} || { [ -f ${marker} ] && rm -f ${marker} && ${invocation}; }`;

    targets[stage.name] = {
      executor: 'nx:run-commands',
      options: { command, cwd: '{workspaceRoot}' },
      cache: true,
      inputs,
      outputs,
      dependsOn,
      metadata: { technologies: ['maven'], description: `${stage.name}: ${own.map((e) => e.plugin.split(':')[1] + ':' + e.goal).join(', ')}` },
    };
  });

  // Every other lifecycle phase up to verify is a no-op on the stage that does it, as `mvn <phase>`.
  for (const phase of DEFAULT_LIFECYCLE.slice(0, index('verify') + 1)) {
    if (!targets[phase]) {
      targets[phase] = {
        executor: 'nx:noop', dependsOn: [stageOf(phase)], cache: true,
        metadata: { technologies: ['maven'], description: `${phase}: done by ${stageOf(phase)}` },
      };
    }
  }
  return targets;
}

/** @type {import('nx/src/project-graph/plugins').CreateNodes} */
const createNodes = [
  '**/pom.xml',
  async (pomFiles, options, context) => {
    if (!pomFiles.includes('pom.xml')) return []; // the reactor root drives everything
    const model = readModel(context.workspaceRoot, pomFiles, options);
    const names = projectNames(model);
    const results = [];
    for (const p of model.projects) {
      const root = p.path === '' ? '.' : p.path;
      results.push([path.join(p.path, 'pom.xml'), {
        projects: {
          [root]: {
            name: names[p.id],
            root,
            projectType: 'library',
            targets: targetsFor(p, names, options),
            metadata: { maven: { id: p.id, packaging: p.packaging } },
          },
        },
      }]);
    }
    return results;
  },
];

/** @type {import('nx/src/project-graph/plugins').CreateDependencies} */
const createDependencies = async (options, context) => {
  const cacheDir = path.join(context.workspaceRoot, '.nx', 'workspace-data', 'mojo-io');
  if (!fs.existsSync(cacheDir)) return [];
  const latest = fs.readdirSync(cacheDir).filter((f) => f.startsWith('model-'))
    .map((f) => path.join(cacheDir, f)).sort((a, b) => fs.statSync(b).mtimeMs - fs.statSync(a).mtimeMs)[0];
  if (!latest) return [];
  const model = JSON.parse(fs.readFileSync(latest, 'utf8'));
  const names = projectNames(model);
  const deps = [];
  for (const p of model.projects) {
    for (const up of p.upstream) {
      if (names[up.id] && context.projects[names[p.id]] && context.projects[names[up.id]]) {
        deps.push({ source: names[p.id], target: names[up.id], type: 'static', sourceFile: path.join(p.path, 'pom.xml') });
      }
    }
  }
  return deps;
};

module.exports = { name: '@mojo-io/nx', createNodes, createDependencies };
