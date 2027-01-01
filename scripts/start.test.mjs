import assert from 'node:assert/strict'
import { execFile } from 'node:child_process'
import { createServer } from 'node:http'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { installed, options, supported } from './start.mjs'

const run = promisify(execFile)
const script = fileURLToPath(new URL('./start.mjs', import.meta.url))

test('the launcher accepts only explicit local ports and known flags', () => {
  assert.deepEqual(options([]), { port: 8080, browser: true, rebuild: false, buildOnly: false })
  assert.deepEqual(options(['--no-browser', '--rebuild', '--port=18081']), {
    port: 18081, browser: false, rebuild: true, buildOnly: false,
  })
  for (const arg of ['--port=0', '--port=65536', '--port=bad', '--other', '--lang=fr']) {
    assert.throws(() => options([arg]), /start\.cmd/)
  }
  for (const lang of ['en', 'zh']) assert.equal(options(['--lang=' + lang]).lang, lang)
  assert.throws(() => options(['--lang=en', '--lang=zh']), /--lang/)
})

test('check the Vite and Spring Boot version boundaries, including the JVM used by Maven', () => {
  for (const node of ['18.20.8', '20.18.1', '21.7.3', '22.11.0']) assert.equal(supported('node', node), false)
  for (const node of ['20.19.0', '22.12.0', '24.0.0']) assert.equal(supported('node', node), true)
  assert.equal(supported('java', 'java version "1.8.0_401"'), false)
  assert.equal(supported('java', 'openjdk version "17.0.13" 2024-10-15'), true)
  assert.equal(supported('javac', 'javac 11.0.2'), false)
  assert.equal(supported('javac', 'javac 21.0.1'), true)
  assert.equal(supported('mvn', 'Apache Maven 3.6.2\nJava version: 17'), false)
  assert.equal(supported('mvn', 'Apache Maven 3.9.9\nJava version: 11.0.22'), false)
  assert.equal(supported('mvn', 'Apache Maven 3.8.7'), false)
  assert.equal(supported('mvn', 'Apache Maven 3.8.7\nJava version: 17.0.21, vendor: Debian'), true)
  assert.equal(supported('mvn', 'Apache Maven 3.6.3\nJava version: 17.0.13'), true)
  assert.equal(supported('npm', '6.14.18'), false)
  assert.equal(supported('npm', '10.9.0'), true)
})

test('reuse a running RelayDesk only after confirming readiness', async t => {
  let response = { application: 'RelayDesk', ready: true }
  const server = createServer((req, res) => {
    assert.equal(req.url, '/api/readiness')
    res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(response))
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const launch = (lang = 'zh') => run(process.execPath, [script, '--no-browser', '--lang=' + lang, '--port=' + server.address().port], {
    cwd: tmpdir(), timeout: 15000,
  })
  const { stdout } = await launch()
  assert.match(stdout, /复用此端口/)
  assert.match(stdout, /RelayDesk 已就绪/)
  assert.match(stdout, /\/\?lang=zh/)
  assert.match((await launch('en')).stdout, /RelayDesk is ready at .*\/\?lang=en/)
  response = { application: 'RelayDesk', ready: false }
  await assert.rejects(launch, /已占用/)
  await assert.rejects(launch('en'), /is in use/)
  response = { application: 'Another application', ready: true }
  await assert.rejects(launch, /已占用/)
})

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'RelayDesk 测试 '))
  t.after(() => rmSync(root, { force: true, recursive: true }))
  return root
}

test('the native launcher runs from outside a project directory containing spaces and Chinese text', async t => {
  const root = fixture(t)
  const cwd = join(root, 'scripts')
  mkdirSync(cwd)
  copyFileSync(script, join(cwd, 'start.mjs'))
  const windows = process.platform === 'win32'
  const launcher = windows ? 'start.cmd' : process.platform === 'darwin' ? 'start.command' : 'start.sh'
  for (const entry of new Set(windows ? [launcher] : [launcher, 'start.sh'])) {
    copyFileSync(new URL('../' + entry, import.meta.url), join(root, entry))
  }
  const server = createServer((_, res) => res.end('{"application":"RelayDesk","ready":true}'))
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  t.after(() => server.close())
  const flags = ['--lang=en', '--no-browser', '--port=' + server.address().port]
  const { stdout } = await run(windows ? 'cmd.exe' : '../' + launcher,
    windows ? ['/d', '/c', '..\\start.cmd', ...flags] : flags,
    { cwd, env: { ...process.env, CI: 'true' }, timeout: 15000 })
  assert.ok(stdout.includes('http://127.0.0.1:' + server.address().port + '/?lang=en'))
})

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
  // npm may list every platform in the hidden lock, even if the native binary is absent.
  const native = 'node_modules/@esbuild/' + process.platform + '-' + process.arch
  const binary = { optional: true, version: '1.0.0', integrity: 'native', os: [process.platform], cpu: [process.arch] }
  packages[native] = binary
  packages['node_modules/other-cpu'] = { ...binary, cpu: ['other'] }
  writeFileSync(join(web, 'package-lock.json'), JSON.stringify({ packages }))
  writeFileSync(join(web, 'node_modules/.package-lock.json'), JSON.stringify({ packages }))
  assert.equal(installed(web), false)
  mkdirSync(join(web, native), { recursive: true })
  writeFileSync(join(web, native, 'package.json'), JSON.stringify({ version: '1.0.0' }))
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
