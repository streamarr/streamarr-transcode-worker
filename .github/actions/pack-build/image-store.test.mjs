import assert from 'node:assert/strict';
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';

const script = fileURLToPath(new URL('./use-classic-image-store.sh', import.meta.url));

// A fake Docker that reports the containerd image store until a restart finds the classic store
// configured, unless ignoresConfig makes it keep containerd.
function useClassicImageStore({ settings, ignoresConfig = false } = {}) {
  const directory = mkdtempSync(join(tmpdir(), 'worker-image-store-'));
  try {
    const config = join(directory, 'etc/docker/daemon.json');
    if (settings !== undefined) {
      mkdirSync(dirname(config), { recursive: true });
      writeFileSync(config, settings);
    }
    const bin = join(directory, 'tools');
    mkdirSync(bin);
    const tool = (name, body) => {
      writeFileSync(join(bin, name), `#!/bin/sh\nset -eu\n${body}`);
      chmodSync(join(bin, name), 0o755);
    };
    tool('sudo', 'exec "$@"\n');
    tool('systemctl', `printf '%s\\n' "$*" >> '${directory}/systemctl-calls'
[ "$DOCKER_IGNORES_CONFIG" = false ] || exit 0
if jq -e '.features["containerd-snapshotter"] == false' '${config}' >/dev/null; then
  printf '[["Backing Filesystem","extfs"]]' > '${directory}/driver-status'
fi
`);
    tool('docker', `case "$*" in
  *DriverStatus*) cat '${directory}/driver-status' ;;
  *) echo 'Docker 29.4.2 stores images with overlay2' ;;
esac
`);
    writeFileSync(join(directory, 'driver-status'), '[["driver-type","io.containerd.snapshotter.v1"]]');
    const result = spawnSync(script, [config], {
      cwd: directory, encoding: 'utf8',
      env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, DOCKER_IGNORES_CONFIG: String(ignoresConfig) },
    });
    const calls = join(directory, 'systemctl-calls');
    return {
      ...result,
      settings: existsSync(config) ? JSON.parse(readFileSync(config, 'utf8')) : undefined,
      restarts: existsSync(calls) ? readFileSync(calls, 'utf8').trim().split('\n') : [],
    };
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

test("Should keep the runner's Docker settings when switching to the classic image store", () => {
  const result = useClassicImageStore({
    settings: '{"exec-opts": ["native.cgroupdriver=cgroupfs"], "features": {"buildkit": true}}',
  });
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.settings, {
    'exec-opts': ['native.cgroupdriver=cgroupfs'],
    features: { buildkit: true, 'containerd-snapshotter': false },
  });
  assert.deepEqual(result.restarts, ['restart docker']);
});

test('Should configure the classic image store when the runner has no Docker settings', () => {
  const result = useClassicImageStore();
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(result.settings, { features: { 'containerd-snapshotter': false } });
});

test('Should fail when Docker still stores images in containerd after restarting', () => {
  const result = useClassicImageStore({ ignoresConfig: true });
  assert.notEqual(result.status, 0);
});
