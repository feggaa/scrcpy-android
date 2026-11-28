import { copyFile, mkdir } from 'node:fs/promises';

const destination = new URL('../app/src/main/assets/terminal/vendor/', import.meta.url);
await mkdir(destination, { recursive: true });
const assets = [
  ['@xterm/xterm/lib/xterm.js', 'xterm.js'],
  ['@xterm/xterm/css/xterm.css', 'xterm.css'],
  ['@xterm/xterm/LICENSE', 'xterm-LICENSE'],
  ['@xterm/addon-fit/lib/addon-fit.js', 'addon-fit.js'],
  ['@xterm/addon-fit/LICENSE', 'addon-fit-LICENSE'],
];
for (const [source, target] of assets) {
  await copyFile(new URL(`node_modules/${source}`, import.meta.url), new URL(target, destination));
}
console.log('Bundled pinned xterm.js assets and MIT license notices.');
