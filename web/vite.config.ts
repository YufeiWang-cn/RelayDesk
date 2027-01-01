import { createHash } from 'node:crypto'
import { existsSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { defineConfig, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'

// CheckWeb.java reads the same paths and hashes. Include names so renames and deletions count.
function digest(root: string, roots: string[], prefix = '') {
  const hash = createHash('sha256')
  function files(name: string): string[] {
    const path = resolve(root, name)
    if (!existsSync(path)) return []
    if (statSync(path).isFile()) return [name]
    return readdirSync(path).flatMap(child => files(name + '/' + child))
  }
  for (const name of roots.flatMap(files).sort()) {
    hash.update(prefix + name + '\0').update(createHash('sha256').update(readFileSync(resolve(root, name))).digest())
  }
  return hash.digest('hex')
}

function consoleManifest(): Plugin {
  const marker = '.relaydesk.sha256'
  let root: string
  const inputs = () => digest(root, readFileSync(resolve(root, 'build-inputs.txt'), 'utf8').trim().split(/\r?\n/))
  let before: string
  return {
    name: 'relaydesk-console-manifest',
    apply: 'build',
    configResolved(config) { root = config.root },
    buildStart() { before = inputs() },
    writeBundle({ dir }) {
      if (before !== inputs()) this.error('Console inputs changed during the build. Run the build again.')
      if (!dir) this.error('The console build requires an output directory.')
      // CheckWeb names assets relative to dist, even when the bundle is built in a staging directory.
      const output = resolve(root, dir)
      const assets = readdirSync(output).filter(name => name !== marker)
      writeFileSync(resolve(output, marker), before + '\n' + digest(output, assets, 'dist/') + '\n')
    },
  }
}

export default defineConfig({
  // Keep the project root and Rollup's resolved HTML path on the same drive through Windows junctions.
  root: realpathSync(fileURLToPath(new URL('.', import.meta.url))),
  plugins: [vue(), consoleManifest()],
  server: {
    host: '127.0.0.1',
    proxy: { '/api': 'http://127.0.0.1:8080' },
  },
})
