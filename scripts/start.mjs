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

const flags = '[--lang=zh|en] [--port=8080] [--no-browser] [--rebuild] [--build-only]'
const messages = {
  zh: {
    usage: '用法：start.cmd / ./start.command / ./start.sh ' + flags,
    requirement: tool => '需要 ' + tool + '。请检查安装、PATH 和 JAVA_HOME，然后重新打开终端。',
    failed: tool => tool + ' 执行失败，请检查安装、网络和上方输出。',
    build: '正在构建并验证 RelayDesk，首次运行需要安装依赖。',
    invalidBuild: '构建期间源码发生变化或缺少 JAR，请重新启动。',
    cached: '已复用上次验证的 JAR。',
    reused: '复用此端口正在运行的 RelayDesk，本次未检查本地改动。更新源码后请先停止原服务。',
    occupied: port => '端口 ' + port + ' 已占用，请先关闭原服务，或用 --port=8081 指定空闲端口。',
    start: url => '正在启动 ' + url + '，按 Ctrl+C 可停止服务。',
    ready: 'RelayDesk 已就绪，访问 ',
    open: '请在浏览器打开 ',
    error: 'RelayDesk 启动失败。',
  },
  en: {
    usage: 'Run start.cmd / ./start.command / ./start.sh ' + flags,
    requirement: tool => 'RelayDesk requires ' + tool + '. Check the installation, PATH and JAVA_HOME, then reopen the terminal.',
    failed: tool => tool + ' failed. Check the installation, network and output above.',
    build: 'Building and checking RelayDesk. The first run installs dependencies.',
    invalidBuild: 'The source changed during the build or the JAR is missing. Run the launcher again.',
    cached: 'Reusing the verified JAR.',
    reused: 'Reusing RelayDesk on this port without checking local changes. Stop the running server after updating the source.',
    occupied: port => 'Port ' + port + ' is in use. Stop that service or select a free port with --port=8081.',
    start: url => 'Starting ' + url + '. Press Ctrl+C to stop the server.',
    ready: 'RelayDesk is ready at ',
    open: 'Open this address in your browser: ',
    error: 'RelayDesk could not start. ',
  },
}

const args = process.argv.slice(2)
const language = args.find(arg => /^--lang=(zh|en)$/.test(arg))?.slice(7)
const msg = messages[language ?? (Intl.DateTimeFormat().resolvedOptions().locale.startsWith('zh') ? 'zh' : 'en')]

export function options(args) {
  let port = 8080
  let lang
  for (const arg of args) {
    if (['--no-browser', '--rebuild', '--build-only'].includes(arg)) continue
    if (/^--lang=(zh|en)$/.test(arg) && !lang) {
      lang = arg.slice(7)
      continue
    }
    const match = /^--port=([1-9]\d{0,4})$/.exec(arg)
    if (!match || Number(match[1]) > 65535) throw new Error(msg.usage)
    port = Number(match[1])
  }
  return { port, browser: !args.includes('--no-browser'), rebuild: args.includes('--rebuild'), buildOnly: args.includes('--build-only'),
    ...(lang ? { lang } : {}) }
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

function execute(command, args, stdio) {
  // npm and Maven ship as .cmd files on Windows. Only fixed build commands go through cmd.exe.
  const batch = windows && (command === 'npm' || command === 'mvn')
  return batch
    ? spawnSync('cmd.exe', ['/d', '/c', command + '.cmd', ...args], { stdio, encoding: 'utf8' })
    : spawnSync(command, args, { stdio, encoding: 'utf8' })
}

function run(command, ...args) {
  const result = execute(command, args, 'inherit')
  if (result.error || result.status !== 0) throw new Error(msg.failed(command))
}

const requirements = {
  node: 'Node.js ^20.19.0 / >=22.12.0',
  java: 'Java 17+',
  javac: 'JDK 17+ (javac)',
  mvn: 'Maven 3.6.3+ (Java 17+)',
  npm: 'npm 7+',
}

// Keep in sync with web/package.json and the Spring Boot parent in server/pom.xml.
export function supported(tool, output) {
  if (tool === 'node') {
    const [major, minor] = output.split('.').map(Number)
    return major === 20 && minor >= 19 || major === 22 && minor >= 12 || major > 22
  }
  if (tool === 'npm') return Number(output.match(/^(\d+)\./m)?.[1]) >= 7
  if (tool === 'java') return Number(output.match(/(?:java|openjdk) version "(\d+)/i)?.[1]) >= 17
  if (tool === 'javac') return Number(output.match(/javac (\d+)/)?.[1]) >= 17
  if (tool !== 'mvn') return false
  const version = output.match(/Apache Maven (\d+)\.(\d+)\.(\d+)/)
  const java = output.match(/Java version:\s*(\d+)/i)
  if (!version || !java || Number(java[1]) < 17) return false
  const [, major, minor, patch] = version.map(Number)
  return major > 3 || major === 3 && (minor > 6 || minor === 6 && patch >= 3)
}

function check(tool, flag) {
  const result = execute(tool, [flag], 'pipe')
  const output = (result.stdout + '\n' + result.stderr).replace(/\x1b\[[\d;]*m/g, '')
  if (result.status !== 0 || !supported(tool, output)) throw new Error(msg.requirement(requirements[tool]))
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
    return Object.entries(wanted).every(([name, pkg]) => {
      if (!name) return true
      // Vite's native esbuild and Rollup packages are marked optional even on the current CPU.
      // A copied node_modules or a change from Rosetta to native Node needs a fresh install.
      if (pkg.optional && !(pkg.os?.includes(process.platform) && pkg.cpu?.includes(process.arch))) return true
      if (pkg.optional && process.platform === 'linux' && name.endsWith('-musl')) return true
      return actual[name]?.integrity === pkg.integrity && json(name + '/package.json').version === pkg.version
    })
  } catch {
    return false
  }
}

function build(force) {
  const before = sources()
  if (!force && existsSync(marker) && existsSync(jar) &&
      readFileSync(marker, 'utf8') === before + ':' + digest([jar])) return console.log(msg.cached)
  console.log(msg.build)
  check('javac', '-version')
  check('mvn', '-v')
  check('npm', '-v')
  if (!installed()) run('npm', '--prefix', 'web', 'ci', '--include=dev', '--include=optional', '--prefer-offline', '--no-audit', '--no-fund')
  run('npm', '--prefix', 'web', 'run', 'build')
  run('mvn', '-B', '-ntp', '-f', 'server/pom.xml', '-Pweb', 'clean', 'verify')
  if (before !== sources() || !existsSync(jar)) throw new Error(msg.invalidBuild)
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
  console.log(msg.ready + base)
  if (!browser) return
  const opener = windows ? 'explorer.exe' : process.platform === 'darwin' ? 'open' : 'xdg-open'
  const child = spawn(opener, [base], { stdio: 'ignore' })
  child.on('error', () => console.log(msg.open + base))
  child.on('exit', code => { if (!windows && code) console.log(msg.open + base) })
  child.unref()
}

async function main() {
  process.chdir(root)
  const { port, browser, rebuild, buildOnly, lang } = options(args)
  if (!supported('node', process.versions.node)) throw new Error(msg.requirement(requirements.node))
  const base = 'http://' + host + ':' + port
  const url = lang ? base + '/?lang=' + lang : base
  if (!buildOnly && !await portFree(port)) {
    if (!rebuild && await ready(base)) {
      console.log(msg.reused)
      return show(url, browser)
    }
    throw new Error(msg.occupied(port))
  }
  check('java', '-version')
  build(rebuild)
  if (buildOnly) return

  console.log(msg.start(url))
  const server = spawn('java', ['-jar', jar, '--server.address=' + host, '--server.port=' + port], { stdio: 'inherit' })
  // Windows delivers Ctrl+C directly to Java. On Unix a signal may target just the wrapper.
  let stopping = false
  function stop(signal) {
    stopping = true
    if (!windows || signal !== 'SIGINT') server.kill(signal)
  }
  process.once('SIGINT', () => stop('SIGINT'))
  process.once('SIGTERM', () => stop('SIGTERM'))
  let finished = false
  const ended = new Promise((resolve, reject) => {
    server.once('error', error => { finished = true; reject(error) })
    server.once('exit', (code, signal) => {
      finished = true
      const interrupted = [130, 143, 3221225786, -1073741510].includes(code) || ['SIGTERM', 'SIGINT'].includes(signal)
      process.exitCode = stopping && interrupted ? 0 : (code ?? 1)
      if (process.exitCode) console.error(msg.error + msg.failed('java'))
      resolve()
    })
  })
  async function waitForStartup() {
    while (!finished) {
      if (await ready(base) && !finished) return show(url, browser)
      await delay(500)
    }
  }
  await Promise.race([waitForStartup(), ended])
  await ended
}

if (process.argv[1] && realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => {
    console.error(msg.error + error.message)
    process.exitCode = 1
  })
}
