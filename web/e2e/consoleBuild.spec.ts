import { execFileSync, spawnSync } from 'node:child_process'
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, utimesSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { expect, test } from '@playwright/test'

test('Maven guard verifies source names and content even with preserved file times', ({}, testInfo) => {
  // Use a tiny Vite project under the Playwright output directory, never edit the working console.
  const root = testInfo.outputPath('fixture')
  mkdirSync(join(root, 'src'), { recursive: true })
  for (const file of ['package.json', 'vite.config.ts', 'build-inputs.txt']) copyFileSync(file, join(root, file))
  writeFileSync(join(root, 'index.html'), '<script type="module" src="/src/main.js"></script>')
  const script = join(root, 'src/main.js')
  const source = 'import "./style.css"; console.log("initial")'
  writeFileSync(script, source)
  writeFileSync(join(root, 'src/style.css'), 'body { margin: 0 }')
  const build = (...args: string[]) => execFileSync(process.execPath, [resolve('node_modules/vite/bin/vite.js'), 'build', root, ...args])
  build()
  execFileSync('javac', ['-d', root, resolve('../server/build-support/CheckWeb.java')])
  function check(reason?: string) {
    const result = spawnSync('java', ['-cp', root, 'CheckWeb', root], { encoding: 'utf8' })
    expect(result.status, result.stderr).toBe(reason ? 1 : 0)
    if (reason) expect(result.stderr).toContain(reason)
  }
  check()
  const marker = join(root, 'dist/.relaydesk.sha256')
  const original = readFileSync(marker, 'utf8')
  build('--outDir', 'preview')
  expect(readFileSync(marker, 'utf8')).toBe(original)
  expect(readFileSync(join(root, 'preview/.relaydesk.sha256'), 'utf8')).toBe(original)
  check()
  build('--emptyOutDir=false')
  check()
  writeFileSync(script, source.replace('initial', 'changed'))
  utimesSync(script, 1, 1)
  check('Console source differs')
  renameSync(marker, join(root, 'saved'))
  build('--outDir', 'preview')
  expect(existsSync(marker)).toBe(false)
  check('Missing or empty console resource')
  renameSync(join(root, 'saved'), marker)
  check('Console source differs')
  writeFileSync(script, source)
  renameSync(script, join(root, 'src/renamed.js'))
  check('Console source differs')
  renameSync(join(root, 'src/renamed.js'), script)
  check()
  writeFileSync(join(root, 'dist/stale.js'), 'previous build')
  check('Console output differs')
})
