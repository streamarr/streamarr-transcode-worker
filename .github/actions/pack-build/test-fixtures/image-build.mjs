#!/usr/bin/env node
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { basename, resolve } from 'node:path';
import { parseArgs } from 'node:util';

const path = process.env.FAKE_BUILD_STATE;
const state = JSON.parse(readFileSync(path, 'utf8'));
const args = process.argv.slice(2);
const output = (value) => process.stdout.write(`${value}\n`);

switch (basename(process.argv[1])) {
  case 'mvnw':
    state.mavenJavaHomes = [...(state.mavenJavaHomes ?? []), process.env.JAVA_HOME ?? ''];
    writeFileSync(path, JSON.stringify(state));
    if (args.includes(`-Dexpression=${state.failingExpression}`)) {
      output(`[ERROR] Cannot evaluate ${state.failingExpression}`);
      process.exit(1);
    }

    if (args.includes('-Dexpression=project.version')) {
      output(state.version);
      break;
    }
    if (!args.includes('-Dexpression=buf.sdk.version')) process.exit(81);
    output(state.contract);
    break;
  case 'pack': {
    if (args[0] !== 'build') process.exit(81);
    if (state.imageStore === 'containerd') {
      process.stderr.write('failed to fetch base layers\n');
      process.exit(1);
    }
    // Strict parsing refuses every other Pack option.
    const { values: options, positionals: [image] } = parseArgs({
      args: args.slice(1),
      allowPositionals: true,
      options: {
        builder: { type: 'string' },
        buildpack: { type: 'string', multiple: true },
        env: { type: 'string', multiple: true },
        path: { type: 'string', default: '.' },
        platform: { type: 'string', default: state.platform },
        volume: { type: 'string', multiple: true, default: [] },
      },
    });
    state.platform = options.platform;
    state.volumes = options.volume.map((volume) => {
      const [source, target, mode] = volume.split(':');
      return { target, mode, contents: readdirSync(source, { recursive: true }).sort() };
    });
    const environment = Object.fromEntries(options.env.map((assignment) => {
      const separator = assignment.indexOf('=');
      return [assignment.slice(0, separator), assignment.slice(separator + 1)];
    }));
    state.images[image] = {
      'org.opencontainers.image.version': environment.BP_OCI_VERSION,
      'org.opencontainers.image.source': environment.BP_OCI_SOURCE,
      'org.opencontainers.image.revision': environment.BP_OCI_REVISION + (state.revisionLabelSuffix ?? ''),
      ...Object.fromEntries(environment.BP_IMAGE_LABELS.split(' ').map((label) => label.split('='))),
    };
    state.environments = { ...state.environments, [image]: environment };
    // A buildpack is a local directory or a registry name.
    const buildpacks = options.buildpack.map((name) => (/^[./]/.test(name) ? resolve(name) : name));
    state.inputs = { ...state.inputs, [image]: { source: resolve(options.path), buildpacks } };
    writeFileSync(path, JSON.stringify(state));
    break;
  }
  case 'docker': {
    if (args[0] === 'run') {
      if (state.runtimeFailure) process.exit(1);
      if (args.includes('--interactive')) process.stdin.resume();
      break;
    }
    if (args[0] === 'info') {
      output(state.imageStore === 'containerd' ? '[["driver-type","io.containerd.snapshotter.v1"]]' : 'overlay2');
      break;
    }
    if (args[0] !== 'image') process.exit(81);
    const image = args.at(-1);
    const labels = state.images[image];
    if (!labels) process.exit(1);
    const [os, architecture] = (state.platform ?? 'linux/amd64').split('/');
    if (args[1] === 'save') {
      const archive = { [image]: { platform: `${os}/${architecture}`, labels } };
      writeFileSync(args[args.indexOf('--output') + 1], JSON.stringify(archive));
      break;
    }
    if (args[1] !== 'inspect') process.exit(81);
    if (!args.includes('--format')) {
      output(JSON.stringify([{ Os: os, Architecture: architecture, Config: { Labels: labels } }]));
      break;
    }
    output(args[args.indexOf('--format') + 1].replace(/\{\{([^{}]+)\}\}/g, (_, expression) => {
      const field = expression.trim();
      if (field === '.Os') return os;
      if (field === '.Architecture') return architecture;
      return labels[field.match(/^index \.Config\.Labels "([^"]+)"$/)[1]] ?? '<no value>';
    }));
    break;
  }
  // The privileged commands that configure and restart the runner's Docker daemon.
  case 'sudo':
    if (args[0] === 'test') process.exit(1);
    if (args[0] === 'mkdir') break;
    if (args[0] === 'tee') state.daemonSettings = JSON.parse(readFileSync(0, 'utf8'));
    else if (args.join(' ') === 'systemctl restart docker') {
      state.imageStore = state.daemonSettings.features['containerd-snapshotter'] ? 'containerd' : 'classic';
    } else process.exit(81);
    writeFileSync(path, JSON.stringify(state));
    break;
  default:
    process.exit(81);
}
