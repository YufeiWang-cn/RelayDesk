import assert from 'node:assert/strict'
import { execFile } from 'node:child_process'
import { createServer } from 'node:http'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { installed, options } from './start.mjs'

const run = promisify(execFile)
const script = fileURLToPath(new URL('./start.mjs', import.meta.url))

test('the launcher accepts only explicit local ports and known flags', () => {
  assert.deepEqual(options([]), { port: 8080, browser: true, rebuild: false, buildOnly: false })
  assert.deepEqual(options(['--no-browser', '--rebuild', '--port=18081']), {
    port: 18081, browser: false, rebuild: true, buildOnly: false,
  })
  for (const arg of ['--port=0', '--port=65536', '--port=bad', '--other']) {
    assert.throws(() => options([arg]), /start\.cmd/)
  }
})

test('reuse a running RelayDesk only after confirming readiness', async t => {
  let response = { application: 'RelayDesk', ready: true }
  const server = createServer((req, res) => {
    assert.equal(req.url, '/api/readiness')
    res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(response))
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const launch = () => run(process.execPath, [script, '--no-browser', '--port=' + server.address().port], {
    cwd: tmpdir(), timeout: 15000,
  })
  const { stdout } = await launch()
  assert.match(stdout, /复用此端口/)
  assert.match(stdout, /RelayDesk 已就绪/)
  response = { application: 'RelayDesk', ready: false }
  await assert.rejects(launch, /已占用/)
  response = { application: 'Another application', ready: true }
  await assert.rejects(launch, /已占用/)
})

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'RelayDesk 测试 '))
  t.after(() => rmSync(root, { force: true, recursive: true }))
  return root
}

test('existing packages must match the lock before the installer is omitted', t => {
  const web = fixture(t)
  assert.equal(installed(web), false)
  const manifest = { dependencies: { vue: '^3.5.0' } }
  const packages = { '': manifest, 'node_modules/vue': { version: '3.5.0', integrity: 'value' } }
  mkdirSync(join(web, 'node_modules/vue'), { recursive: true })
  writeFileSync(join(web, 'package.json'), JSON.stringify(manifest))
  writeFileSync(join(web, 'package-lock.json'), JSON.stringify({ packages }))
  writeFileSync(join(web, 'node_modules/.package-lock.json'), JSON.stringify({ packages }))
  const file = join(web, 'node_modules/vue/package.json')
  writeFileSync(file, JSON.stringify({ version: '3.5.0' }))
  assert.equal(installed(web), true)
  writeFileSync(file, JSON.stringify({ version: '3.4.0' }))
  assert.equal(installed(web), false)
})

test('source checks include server code, web inputs and shared business rules', async t => {
  const root = fixture(t)
  for (const dir of ['web/src', 'server/src', 'scripts']) mkdirSync(join(root, dir), { recursive: true })
  copyFileSync(script, join(root, 'scripts/start.mjs'))
  writeFileSync(join(root, 'web/build-inputs.txt'), 'src\n../server/src/shared.json\n')
  const fingerprint = async () => (await run(process.execPath, ['--input-type=module', '-e',
    "import { sources } from './scripts/start.mjs'; console.log(sources())"], { cwd: root })).stdout
  const empty = await fingerprint()
  writeFileSync(join(root, 'web/src/main.ts'), 'one')
  const front = await fingerprint()
  assert.notEqual(empty, front)
  writeFileSync(join(root, 'server/src/shared.json'), '[]')
  const shared = await fingerprint()
  assert.notEqual(shared, front)
  writeFileSync(join(root, 'server/src/Task.java'), 'class Task {}')
  assert.notEqual(await fingerprint(), shared)
})
