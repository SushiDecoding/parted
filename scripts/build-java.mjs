import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, readdirSync, rmSync, statSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export function projectRoot() {
  return path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
}

export function javaTool(name) {
  const exe = process.platform === 'win32' ? `${name}.exe` : name;
  const home = process.env.JAVA_HOME;
  if (home) {
    const candidate = path.join(home, 'bin', exe);
    if (existsSync(candidate)) {
      return candidate;
    }
  }
  return exe;
}

export function run(command, args, options = {}) {
  console.log(`> ${command} ${args.join(' ')}`);
  const result = spawnSync(command, args, { stdio: 'inherit', ...options });
  if (result.error) {
    console.error(result.error.message);
    process.exit(1);
  }
  if (result.status !== 0) {
    process.exit(result.status ?? 1);
  }
}

export function walk(dir) {
  const out = [];
  for (const name of readdirSync(dir)) {
    const full = path.join(dir, name);
    if (statSync(full).isDirectory()) {
      out.push(...walk(full));
    } else {
      out.push(full);
    }
  }
  return out;
}

export function buildJava() {
  const root = projectRoot();
  const mainSrc = path.join(root, 'core', 'src', 'main', 'java');
  const buildDir = path.join(root, 'core', 'build');
  const classes = path.join(buildDir, 'classes');
  const jar = path.join(buildDir, 'parted-core.jar');
  rmSync(classes, { recursive: true, force: true });
  mkdirSync(classes, { recursive: true });
  const sources = walk(mainSrc).filter((file) => file.endsWith('.java')).sort();
  if (sources.length === 0) {
    console.error(`没有找到 Java 源码：${mainSrc}`);
    process.exit(1);
  }
  run(javaTool('javac'), [
    '-encoding', 'UTF-8',
    '--release', '17',
    '-d', classes,
    ...sources
  ]);
  run(javaTool('jar'), [
    '--create',
    '--file', jar,
    '--main-class', 'com.parted.Main',
    '-C', classes,
    '.'
  ]);
  console.log(`Java 核心已构建：${jar}`);
  return { root, classes, jar };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  buildJava();
}
