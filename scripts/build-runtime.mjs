import { spawnSync } from 'node:child_process';
import { existsSync, rmSync } from 'node:fs';
import path from 'node:path';
import { javaTool, projectRoot } from './build-java.mjs';

const root = projectRoot();
const output = path.join(root, 'core', 'build', 'runtime');
const javaBin = path.join(output, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
rmSync(output, { recursive: true, force: true });

const base = [
  '--add-modules', 'java.base,jdk.httpserver',
  '--strip-debug',
  '--no-header-files',
  '--no-man-pages',
  '--output', output
];

const attempts = [
  [...base, '--compress=2'],
  [...base, '--compress=zip-6'],
  base
];
let built = false;
for (const args of attempts) {
  console.log(`> ${javaTool('jlink')} ${args.join(' ')}`);
  const result = spawnSync(javaTool('jlink'), args, { stdio: 'inherit' });
  if (result.status === 0 && existsSync(javaBin)) {
    built = true;
    break;
  }
  rmSync(output, { recursive: true, force: true });
}

if (!built) {
  console.error('jlink 构建运行时失败');
  process.exit(1);
}
console.log(`精简 Java 运行时已构建：${output}`);
