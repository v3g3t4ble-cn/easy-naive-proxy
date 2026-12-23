// Obtain exactly one executable from a checksum-pinned upstream release.
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const tag = 'v154.0.8037.49-5'
const platforms = {
  'aarch64-apple-darwin': [
    'mac-arm64-arm64',
    '8b330140e0fed15fae71732cefee16f052325c30352ae3e5638a1e9f9d54d542',
  ],
  'x86_64-apple-darwin': ['mac-x64-x64', 'a3904193bd8d099eb034366c19a019f22573171aeece34e8d0206a92f0b8141d'],
  'aarch64-unknown-linux-gnu': [
    'linux-arm64',
    '8f4d917fa39a5d8cf1c17fc12ffd99ba84c015b62b43461d09cc074ca4114d8d',
  ],
  'x86_64-unknown-linux-gnu': [
    'linux-x64',
    '80214dfea1767f6ecf63a3a79dc9f48b203460f51abc609357fff48dd5844c7d',
  ],
  'x86_64-pc-windows-msvc': ['win-x64', '36d14c117ed052c8d04d10a30db083423ad4e423c012c2ef2ca7286ec06afbbc'],
}
const host = execFileSync('rustc', ['--print', 'host-tuple'], { encoding: 'utf8' }).trim()
const folder = fileURLToPath(new URL('../src-tauri/binaries/', import.meta.url))
mkdirSync(folder, { recursive: true })
const suffix = host.includes('windows') ? '.exe' : ''
const target = join(folder, 'naive-' + host + suffix)
if (process.env.NAIVE_BIN) {
  copyFileSync(process.env.NAIVE_BIN, target)
} else {
  if (!platforms[host]) throw new Error('请设置 NAIVE_BIN 指向当前平台编译好的 naive')
  const [platform, expected] = platforms[host]
  const stem = 'naiveproxy-' + tag + '-' + platform
  const asset = stem + (suffix ? '.zip' : '.tar.xz')
  const dir = mkdtempSync(join(tmpdir(), 'easy-naive-'))
  try {
    const archive = join(dir, asset)
    const url = 'https://github.com/klzgrad/naiveproxy/releases/download/' + tag + '/' + asset
    execFileSync('curl', ['--disable', '-fsSL', '--retry', '2', '--max-time', '180', '-o', archive, url])
    const hash = createHash('sha256').update(readFileSync(archive)).digest('hex')
    if (hash !== expected) throw new Error('NaiveProxy 压缩包校验失败')
    execFileSync('tar', ['-xf', archive, '-C', dir, stem + '/naive' + suffix])
    copyFileSync(join(dir, stem, 'naive' + suffix), target)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
}
chmodSync(target, 0o755)
console.log(execFileSync(target, ['--version'], { encoding: 'utf8' }).trim(), host)
