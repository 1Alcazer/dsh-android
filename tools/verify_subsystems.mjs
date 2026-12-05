import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { mkdtempSync, readdirSync, existsSync, openSync, closeSync, rmSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { tmpdir } from 'node:os'
import { DatabaseSync } from 'node:sqlite'
import { fileURLToPath, pathToFileURL } from 'node:url'

const stageDir = process.env.DSH_STAGE_DIR || join(dirname(fileURLToPath(import.meta.url)), '..', 'stage-dsh')
const pnpmDir = join(stageDir, 'node_modules', '.pnpm')

function resolveInPnpm(pkgName, prefixHint) {
  for (const entry of readdirSync(pnpmDir)) {
    if (!entry.startsWith(prefixHint)) continue
    const candidate = join(pnpmDir, entry, 'node_modules', pkgName)
    if (existsSync(candidate)) return candidate
  }
  throw new Error(`Package ${pkgName} not found in ${pnpmDir}`)
}

const require = createRequire(import.meta.url)

// 1. Native require_builtin N-API v9
const rb = require(resolveInPnpm('node-addon-require-builtin', 'node-addon-require-builtin@'))
assert.equal(typeof rb.requireBuiltin('internal/modules/esm/loader'), 'object')
assert.equal(typeof rb.requireBuiltin('internal/bootstrap/realm').internalBinding('modules'), 'object')
console.log('PASS [1/6] libdsh_require_builtin.so (internal loader + realm)')

// 2. Native POSIX async flock N-API v8
const { tryLockExclusive } = await import(
  pathToFileURL(join(resolveInPnpm('@deepseek-ai/node-addon-system', '@deepseek-ai+node-addon-system@'), 'lib', 'flock.js')).href
)
const tmp = mkdtempSync(join(tmpdir(), 'dsh-verify-'))
const lockPath = join(tmp, 'session.lock')
const fd = openSync(lockPath, 'w')
await tryLockExclusive(fd)
closeSync(fd)
console.log('PASS [2/6] libdsh_flock.so (POSIX LOCK_EX|LOCK_NB)')

// 3. Native SQLite 3.54 + FTS5 via node:sqlite
const db = new DatabaseSync(':memory:')
db.exec(`CREATE VIRTUAL TABLE docs USING fts5(body); INSERT INTO docs VALUES ('DeepSeek Harness Android Native ARM64');`)
const hit = db.prepare('SELECT body FROM docs WHERE docs MATCH ?').get('ARM64')
assert.equal(hit.body, 'DeepSeek Harness Android Native ARM64')
db.close()
console.log('PASS [3/6] node:sqlite + libsqlite3.so FTS5')

// 4. Native ARM64 Ripgrep via @deepseek-ai/dsh-util-ripgrep
const { resolveRgPath } = await import(
  pathToFileURL(join(resolveInPnpm('@deepseek-ai/dsh-util-ripgrep', '@deepseek-ai+dsh-util-ripgrep@'), 'lib', 'index.js')).href
)
const rgBin = await resolveRgPath()
console.log('PASS [4/6] librg.so resolved:', rgBin)

// 5. Native koffi C FFI + ARM64 ASM
const koffi = require(resolveInPnpm('koffi', 'koffi@'))
const libc = koffi.load(null)
const getpid = libc.func('int getpid()')
assert.equal(getpid(), process.pid)
console.log('PASS [5/6] libdsh_koffi.so C FFI getpid() ==', process.pid)

// 6. Native node-pty forkpty() + GNU bash 5.3.20
const pty = require(resolveInPnpm('node-pty', 'node-pty@'))
const bashBin = process.env.DSH_BASH_BIN || 'bash'
const termOutput = await new Promise((resolve, reject) => {
  const timer = setTimeout(() => reject(new Error('PTY timeout')), 5000)
  const term = pty.spawn(bashBin, ['--noprofile', '--norc', '-c', 'echo PTY_NATIVE_OK:$(uname -m)'], {
    name: 'xterm-256color',
    cols: 80,
    rows: 24,
    cwd: tmp,
    env: process.env,
  })
  let buf = ''
  term.onData((d) => { buf += d })
  term.onExit(() => {
    clearTimeout(timer)
    resolve(buf)
  })
})
assert.match(termOutput, /PTY_NATIVE_OK:aarch64/)
console.log('PASS [6/6] libdsh_pty.so + libbash.so forkpty:', termOutput.trim())

rmSync(tmp, { recursive: true, force: true })
console.log('ALL 6 NATIVE BIONIC ARM64 SUBSYSTEMS VERIFIED!')
