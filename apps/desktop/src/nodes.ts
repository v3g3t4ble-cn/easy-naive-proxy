export type NodeProfile = {
  id: string
  name: string
  host: string
  port: number
  protocol: 'https' | 'quic'
  username: string
}
export type Draft = NodeProfile & { password: string }
export type NodeInput = { name: string; url: string }

export function endpoint(node: NodeProfile) {
  const host = node.host.includes(':') ? '[' + node.host + ']' : node.host
  return host + ':' + node.port
}

// Only import one upstream. Never import local listeners, debug options or commands.
function parseProfile(input: string): Omit<Draft, 'name'> {
  const source = input.trim()
  const invalid = new Error('节点配置无效或缺少凭据')
  try {
    if (source.startsWith('NAIVE_') || source.startsWith('#')) {
      const env: Record<string, string> = {}
      for (const line of source.split(/\r?\n/)) {
        const field = line.match(/^NAIVE_(USER|DOMAIN|PASSWORD)=([a-zA-Z0-9._~-]+)$/)
        if (field) env[field[1]] = field[2]
      }
      if (!env.DOMAIN || !env.USER || !env.PASSWORD) throw invalid
      return {
        id: '',
        protocol: 'https',
        port: 443,
        host: env.DOMAIN,
        username: env.USER,
        password: env.PASSWORD,
      }
    }
    let proxy = source.startsWith('{') ? JSON.parse(source).proxy : source
    if (Array.isArray(proxy) && proxy.length === 1) proxy = proxy[0]
    if (typeof proxy !== 'string' || /[,\s\\]/.test(proxy.split('#', 1)[0])) throw invalid
    const prefix = proxy.match(/^(?:naive\+)?(https|quic):\/\/|^naive:\/\//i)
    if (!prefix) throw invalid
    const protocol = prefix[1]?.toLowerCase() === 'quic' ? 'quic' : 'https'
    const parsed = new URL('https://' + proxy.slice(prefix[0].length))
    if (
      !parsed.username ||
      !parsed.password ||
      parsed.pathname !== '/' ||
      parsed.search ||
      parsed.port === '0'
    )
      throw invalid
    const host = parsed.hostname.replace(/^\[|\]$/g, '')
    return {
      id: '',
      host,
      port: Number(parsed.port || 443),
      protocol,
      username: decodeURIComponent(parsed.username),
      password: decodeURIComponent(parsed.password),
    }
  } catch {
    // Native parse exceptions may include the URI with its credentials.
    throw invalid
  }
}

export const linkPrefix = /^(?:http|naive|(?:naive\+)?(?:https|quic)):\/\//i

// Never turn an invalid node URI containing credentials into a network request.
export function isConfigUrl(source: string) {
  if (!/^https?:\/\/[^/\s]/i.test(source) || /[\s\\]/.test(source)) return false
  if (source.split(/[?#]/, 1)[0].includes('@')) return false
  try {
    const url = new URL(source)
    return !!url.hostname && !url.username && !url.password && url.port !== '0'
  } catch {
    return false
  }
}

export async function importProfiles(input: NodeInput, download: (url: string) => Promise<string>) {
  const name = input.name.trim()
  const chars = Array.from(name)
  if (!name || chars.length > 100 || /\p{Cc}/u.test(name)) throw new Error('节点名称需要 1 至 100 个字符')
  const url = input.url.trim()
  if (!linkPrefix.test(url) || /\p{Cc}/u.test(url) || url.length > 8192) throw new Error('URL 无效')
  const profiles = isConfigUrl(url) ? parseConfig(await download(url)) : [parseProfile(url)]
  if (profiles.length === 1) return [{ ...profiles[0], name }]
  return profiles.map((profile, i) => {
    const suffix = ' ' + (i + 1)
    return { ...profile, name: chars.slice(0, 100 - suffix.length).join('') + suffix }
  })
}

// A downloaded file is only parsed as data. Never follow nested config URLs.
function parseConfig(contents: string) {
  let body = contents.trim()
  if (!body || body.length > 524288) throw new Error('节点配置为空或过大')
  if (!linkPrefix.test(body) && /^[A-Za-z0-9+/_\s-]+={0,2}$/.test(body) && !body.startsWith('NAIVE_')) {
    try {
      const encoded = body.replace(/-/g, '+').replace(/_/g, '/')
      body = new TextDecoder('utf-8', { fatal: true })
        .decode(Uint8Array.from(atob(encoded), (ch) => ch.charCodeAt(0)))
        .trim()
    } catch {
      throw new Error('节点配置无效')
    }
  }
  if (!linkPrefix.test(body)) return [parseProfile(body)]
  const lines = body
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)
  if (lines.length > 256) throw new Error('一次最多导入 256 个节点')
  return lines.map((line) => {
    if (!linkPrefix.test(line)) throw new Error('节点链接无效')
    return parseProfile(line)
  })
}

export function duration(ms: number) {
  const total = Math.max(0, Math.floor(ms / 1000))
  return [Math.floor(total / 3600), Math.floor(total / 60) % 60, total % 60]
    .map((n) => String(n).padStart(2, '0'))
    .join(':')
}
