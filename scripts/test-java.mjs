import { mkdirSync, rmSync } from 'node:fs';
import path from 'node:path';
import { buildJava, javaTool, projectRoot, run, walk } from './build-java.mjs';

const { classes } = buildJava();
const root = projectRoot();
const testSrc = path.join(root, 'core', 'src', 'test', 'java');
const testClasses = path.join(root, 'core', 'build', 'test-classes');
rmSync(testClasses, { recursive: true, force: true });
mkdirSync(testClasses, { recursive: true });
const sources = walk(testSrc).filter((file) => file.endsWith('.java')).sort();
if (sources.length === 0) {
  console.error(`没有找到测试源码：${testSrc}`);
  process.exit(1);
}
run(javaTool('javac'), [
  '-encoding', 'UTF-8',
  '--release', '17',
  '-cp', classes,
  '-d', testClasses,
  ...sources
]);
run(javaTool('java'), [
  '-cp', `${classes}${path.delimiter}${testClasses}`,
  'com.parted.SelfTest'
]);
