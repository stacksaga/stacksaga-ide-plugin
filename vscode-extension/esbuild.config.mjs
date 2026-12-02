import * as esbuild from 'esbuild';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const isWatch = process.argv.includes('--watch');

function copyAssets() {
  const sharedFlowUiSrc = path.resolve(__dirname, '../shared-flow-ui/flow-ui/flow-diagram.html');
  const distFlowUiDir = path.resolve(__dirname, 'dist/flow-ui');
  fs.mkdirSync(distFlowUiDir, { recursive: true });
  if (fs.existsSync(sharedFlowUiSrc)) {
    fs.copyFileSync(sharedFlowUiSrc, path.join(distFlowUiDir, 'flow-diagram.html'));
  } else {
    console.warn(`[esbuild] Warning: shared flow-diagram.html not found at ${sharedFlowUiSrc}`);
  }

  const intellijIconsDir = path.resolve(__dirname, '../intellij-plugin/src/main/resources/icons');
  const mediaIconsDir = path.resolve(__dirname, 'media/icons');
  fs.mkdirSync(mediaIconsDir, { recursive: true });
  if (fs.existsSync(intellijIconsDir)) {
    for (const file of fs.readdirSync(intellijIconsDir)) {
      if (file.endsWith('.svg')) {
        fs.copyFileSync(path.join(intellijIconsDir, file), path.join(mediaIconsDir, file));
      }
    }
  } else {
    console.warn(`[esbuild] Warning: IntelliJ icons dir not found at ${intellijIconsDir}`);
  }
}

const copyAssetsPlugin = {
  name: 'copy-stacksaga-assets',
  setup(build) {
    build.onEnd(() => {
      copyAssets();
    });
  },
};

const ctx = await esbuild.context({
  entryPoints: ['src/extension.ts'],
  bundle: true,
  outfile: 'dist/extension.js',
  external: ['vscode'],
  format: 'cjs',
  platform: 'node',
  target: 'node20',
  sourcemap: true,
  minify: false,
  plugins: [copyAssetsPlugin],
});

if (isWatch) {
  await ctx.watch();
  console.log('[esbuild] Watching for changes...');
} else {
  await ctx.rebuild();
  await ctx.dispose();
  console.log('[esbuild] Build completed.');
}
