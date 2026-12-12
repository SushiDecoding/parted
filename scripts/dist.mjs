import { spawnSync } from 'node:child_process';
import { chmodSync, existsSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const requested = process.argv[2] || '';
const platform = requested || (process.platform === 'win32' ? 'win' : process.platform === 'darwin' ? 'mac' : 'linux');

if (platform !== 'win') {
  const launcher = path.join(root, 'cli', 'parted-cli');
  if (!existsSync(launcher)) {
    console.error(`缺少命令行启动器：${launcher}`);
    process.exit(1);
  }
  chmodSync(launcher, 0o755);
}

const args = platform === 'win'
  ? ['--win', 'nsis']
  : platform === 'mac'
    ? ['--mac', 'dmg', 'zip']
    : ['--linux', 'deb', 'AppImage'];
args.push('--publish', 'never');

const binary = path.join(root, 'node_modules', '.bin',
  process.platform === 'win32' ? 'electron-builder.cmd' : 'electron-builder');
if (!existsSync(binary)) {
  console.error('未找到 electron-builder，请先运行 npm install');
  process.exit(1);
}

console.log(`> electron-builder ${args.join(' ')}`);
const command = process.platform === 'win32' ? `"${binary}"` : binary;
const result = spawnSync(command, args, {
  stdio: 'inherit',
  cwd: root,
  shell: process.platform === 'win32'
});
process.exit(result.status ?? 1);
