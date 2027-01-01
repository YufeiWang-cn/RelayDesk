import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:net'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../', import.meta.url))
const windows = process.platform === 'win32'
const host = '127.0.0.1'
const marker = 'server/target/.relaydesk-launch'
const jar = 'server/target/relaydesk-0.1.0.jar'

export function options(args) {
  let port = 8080
  for (const arg of args) {
    if (['--no-browser', '--rebuild', '--build-only'].includes(arg)) continue
    const match = /^--port=([1-9]\d{0,4})$/.exec(arg)
    if (!match || Number(match[1]) > 65535) throw new Error('用法：start.cmd [--port=8080] [--no-browser] [--rebuild] [--build-only]')
    port = Number(match[1])
  }
  return { port, browser: !args.includes('--no-browser'), rebuild: args.includes('--rebuild'), buildOnly: args.includes('--build-only') }
}

// Include paths and bytes. Switching branches or restoring old timestamps must not reuse stale code.
function digest(paths) {
  const hash = createHash('sha256')
  function add(name) {
    if (!existsSync(name)) return
    if (statSync(name).isDirectory()) {
      for (const entry of readdirSync(name).sort()) add(name + '/' + entry)
    } else {
      hash.update(name + '\0').update(createHash('sha256').update(readFileSync(name)).digest())
    }
  }
  paths.forEach(add)
  return hash.digest('hex')
}

export function sources() {
  const web = readFileSync('web/build-inputs.txt', 'utf8').trim().split(/\r?\n/)
  return digest(['server/pom.xml', 'server/src', 'server/build-support', ...web.map(file => 'web/' + file)])
}

function run(command, ...args) {
  // npm and Maven ship as .cmd files on Windows. Only fixed build commands go through cmd.exe.
  const batch = windows && (command === 'npm' || command === 'mvn')
  const result = batch
    ? spawnSync('cmd.exe', ['/d', '/c', command + '.cmd', ...args], { stdio: 'inherit' })
    : spawnSync(command, args, { stdio: 'inherit' })
  if (result.error || result.status !== 0) throw new Error(command + ' 执行失败，请检查安装、网络和上方输出。')
}

// npm ci replaces node_modules. Keep an existing installation when it matches the project lock.
export function installed(web = 'web') {
  const json = file => JSON.parse(readFileSync(web + '/' + file, 'utf8'))
  try {
    const wanted = json('package-lock.json').packages
    const actual = json('node_modules/.package-lock.json').packages
    const manifest = json('package.json')
    for (const field of ['dependencies', 'devDependencies']) {
      if (JSON.stringify(manifest[field]) !== JSON.stringify(wanted[''][field])) return false
    }
    return Object.entries(wanted).every(([name, pkg]) => !name || pkg.optional ||
      (actual[name]?.integrity === pkg.integrity && json(name + '/package.json').version === pkg.version))
  } catch {
    return false
  }
}

function build(force) {
  const before = sources()
  if (!force && existsSync(marker) && existsSync(jar) &&
      readFileSync(marker, 'utf8') === before + ':' + digest([jar])) return
  console.log('正在构建并验证 RelayDesk，首次运行需要安装依赖。')
  run('javac', '-version')
  run('mvn', '-v')
  if (!installed()) run('npm', '--prefix', 'web', 'ci', '--prefer-offline', '--no-audit', '--no-fund')
  run('npm', '--prefix', 'web', 'run', 'build')
  run('mvn', '-B', '-ntp', '-f', 'server/pom.xml', '-Pweb', 'clean', 'verify')
  if (before !== sources() || !existsSync(jar)) throw new Error('构建期间源码发生变化或缺少 JAR，请重新启动。')
  writeFileSync(marker, before + ':' + digest([jar]))
}

async function portFree(port) {
  return new Promise((resolve, reject) => {
    const server = createServer()
    server.once('error', error => error.code === 'EADDRINUSE' ? resolve(false) : reject(error))
    server.listen(port, host, () => server.close(() => resolve(true)))
  })
}

async function ready(base) {
  try {
    const response = await fetch(base + '/api/readiness', { signal: AbortSignal.timeout(2000), redirect: 'error' })
    const data = await response.json()
    return response.ok && data?.application === 'RelayDesk' && data.ready === true
  } catch { return false }
}

function show(base, browser) {
  console.log('RelayDesk 已就绪，访问 ' + base)
  if (!browser) return
  const opener = windows ? 'explorer.exe' : process.platform === 'darwin' ? 'open' : 'xdg-open'
  const child = spawn(opener, [base], { stdio: 'ignore' })
  child.on('error', () => console.log('请在浏览器打开 ' + base))
  child.unref()
}

async function main() {
  process.chdir(root)
  const { port, browser, rebuild, buildOnly } = options(process.argv.slice(2))
  const base = 'http://' + host + ':' + port
  if (!buildOnly && !await portFree(port)) {
    if (!rebuild && await ready(base)) {
      console.log('复用此端口正在运行的 RelayDesk，本次未检查本地改动。更新源码后请先停止原服务。')
      return show(base, browser)
    }
    throw new Error('端口 ' + port + ' 已占用，请先关闭原服务，或用 --port=8081 指定空闲端口。')
  }
  run('java', '-version')
  build(rebuild)
  if (buildOnly) return

  console.log('正在启动 ' + base + '，按 Ctrl+C 可停止服务。')
  const server = spawn('java', ['-jar', jar, '--server.address=' + host, '--server.port=' + port], { stdio: 'inherit' })
  // Java receives the console's Ctrl+C too. Let its shutdown hook flush H2 before this process exits.
  process.once('SIGINT', () => {})
  process.once('SIGTERM', () => server.kill('SIGTERM'))
  let finished = false
  const ended = new Promise((resolve, reject) => {
    server.once('error', error => { finished = true; reject(error) })
    server.once('exit', (code, signal) => {
      finished = true
      process.exitCode = code ?? (signal === 'SIGTERM' || signal === 'SIGINT' ? 0 : 1)
      resolve()
    })
  })
  async function waitForStartup() {
    while (!finished) {
      if (await ready(base) && !finished) return show(base, browser)
      await delay(500)
    }
  }
  await Promise.race([waitForStartup(), ended])
  await ended
}

if (process.argv[1] && realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => {
    console.error('RelayDesk 启动失败。' + error.message)
    process.exitCode = 1
  })
}
