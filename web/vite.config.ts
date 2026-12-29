import { createHash } from 'node:crypto'
import { existsSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { defineConfig, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'

// CheckWeb.java reads the same paths and hashes. Include names so renames and deletions count.
function digest(roots: string[]) {
  const hash = createHash('sha256')
  function files(name: string): string[] {
    if (!existsSync(name)) return []
    if (statSync(name).isFile()) return [name]
    return readdirSync(name).flatMap(child => files(name + '/' + child))
  }
  for (const name of roots.flatMap(files).sort()) {
    hash.update(name + '\0').update(createHash('sha256').update(readFileSync(name)).digest())
  }
  return hash.digest('hex')
}

function consoleManifest(): Plugin {
  const inputs = () => digest(readFileSync('build-inputs.txt', 'utf8').trim().split(/\r?\n/))
  let before: string
  return {
    name: 'relaydesk-console-manifest',
    apply: 'build',
    buildStart() { before = inputs() },
    writeBundle() {
      if (before !== inputs()) this.error('Console inputs changed during the build. Run the build again.')
      // Vite empties dist before writing this bundle. The marker itself is outside the static assets.
      writeFileSync(resolve('dist', '.relaydesk.sha256'), before + '\n' + digest(['dist']) + '\n')
    },
  }
}

export default defineConfig({
  plugins: [vue(), consoleManifest()],
  server: {
    host: '127.0.0.1',
    proxy: { '/api': 'http://127.0.0.1:8080' },
  },
})
