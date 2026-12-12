import assert from 'node:assert/strict';
import { cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { execFileSync, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';

const repository = fileURLToPath(new URL('../../../', import.meta.url));
const fakeTools = fileURLToPath(new URL('./test-fixtures/image-build.mjs', import.meta.url));
const image = 'worker-image:tested';
const contract = '1.84.0.2.20260914130423.f6fcaec276f5';

function buildImage({ version, failingExpression, downloads = {}, runner = true } = {}) {
  const directory = mkdtempSync(join(tmpdir(), 'worker-image-build-'));
  try {
    for (const relative of ['buildpacks/ffmpeg', '.github/actions/pack-build']) {
      const destination = join(directory, relative);
      mkdirSync(dirname(destination), { recursive: true });
      cpSync(join(repository, relative), destination, {
        recursive: true,
        filter: (source) => !source.includes('/generated'),
      });
    }
    const bin = join(directory, 'tools');
    mkdirSync(bin);
    const home = join(directory, 'runner home');
    const maven = join(home, '.m2');
    mkdirSync(maven, { recursive: true });
    writeFileSync(join(maven, 'settings.xml'), 'private');
    for (const [path, contents] of Object.entries(downloads)) {
      mkdirSync(dirname(join(maven, path)), { recursive: true });
      writeFileSync(join(maven, path), contents);
    }
    for (const tool of ['pack', 'docker']) symlinkSync(fakeTools, join(bin, tool));
    symlinkSync(fakeTools, join(directory, 'mvnw'));
    const statePath = join(directory, 'build-state.json');
    writeFileSync(statePath, JSON.stringify({ contract, version: '0.1.0-SNAPSHOT', failingExpression, images: {} }));
    const env = {
      ...process.env, PATH: `${bin}:${process.env.PATH}`, FAKE_BUILD_STATE: statePath,
      HOME: home, RUNNER_TEMP: runner ? home : '',
      GIT_CONFIG_NOSYSTEM: '1', GIT_CONFIG_GLOBAL: '/dev/null',
      GIT_AUTHOR_NAME: 'Release fixture', GIT_COMMITTER_NAME: 'Release fixture',
      GIT_AUTHOR_EMAIL: 'fixture@example.test', GIT_COMMITTER_EMAIL: 'fixture@example.test',
    };
    const git = (...args) => execFileSync('/usr/bin/git', ['-c', 'commit.gpgsign=false', ...args], { cwd: directory, env, encoding: 'utf8' }).trim();
    git('init', '--quiet');
    git('commit', '--quiet', '--allow-empty', '-m', 'fixture');
    const revision = git('rev-parse', 'HEAD');
    const result = spawnSync(join(directory, '.github/actions/pack-build/build-worker-image.sh'), [image, ...version ? [version] : []], {
      cwd: directory, env, encoding: 'utf8',
    });
    const state = JSON.parse(readFileSync(statePath, 'utf8'));
    return { ...result, revision, labels: state.images[image], environment: state.environments?.[image], volumes: state.volumes };
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

test('Should share only Maven downloads when the runner restores a cache', () => {
  const result = buildImage({ downloads: {
    'repository/plugin.jar': 'plugin', 'wrapper/dists/maven': 'distribution', 'wrapper/settings.xml': 'private',
  } });
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.volumes, [{
    target: '/home/cnb/.m2', mode: 'rw',
    contents: ['repository', 'repository/plugin.jar', 'wrapper', 'wrapper/dists', 'wrapper/dists/maven'],
  }]);
});

for (const path of ['wrapper/dists/maven', 'repository/plugin.jar']) {
  test(`Should reuse ${path} when only one Maven cache is restored`, () => {
    const result = buildImage({ downloads: { [path]: 'cached' } });
    assert.equal(result.status, 0, result.stderr);
    assert.ok(result.volumes[0].contents.includes(path));
  });
}

test('Should use the builder cache when no Maven downloads are available', () => {
  const result = buildImage();
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.volumes, []);
});

test('Should leave local Maven files outside Pack when building off the runner', () => {
  const result = buildImage({ runner: false, downloads: { 'wrapper/dists/maven': 'distribution' } });
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.volumes, []);
});

test('records the release version and source revision when building a versioned image', () => {
  const result = buildImage({ version: '0.1.0' });
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.labels, {
    'org.opencontainers.image.version': '0.1.0',
    'org.opencontainers.image.source': 'https://github.com/streamarr/streamarr-transcode-worker',
    'org.opencontainers.image.revision': result.revision,
    'org.streamarr.contract.version': contract,
  });
});

test('Should record the Maven version and source revision when CI supplies no release version', () => {
  const result = buildImage();
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.labels['org.opencontainers.image.version'], '0.1.0-SNAPSHOT');
  assert.equal(result.labels['org.opencontainers.image.revision'], result.revision);
});

test('Should default the runtime locale to UTF-8 when building the image', () => {
  const result = buildImage();
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.environment.BPE_DEFAULT_LANG, 'C.UTF-8');
});

for (const expression of ['project.version', 'buf.sdk.version']) {
  test(`Should print Maven's error and build no image when Maven cannot evaluate ${expression}`, () => {
    const result = buildImage({ failingExpression: expression });
    assert.notEqual(result.status, 0);
    assert.ok(result.stderr.includes(`[ERROR] Cannot evaluate ${expression}`), result.stderr);
    assert.equal(result.labels, undefined);
  });
}
