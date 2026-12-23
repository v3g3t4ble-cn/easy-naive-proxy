import test from 'node:test'
import assert from 'node:assert/strict'
import { endpoint, duration, importProfiles } from '../src/nodes.ts'

const config = { name: '自定义', url: 'https://config.example/nodes?token=private' }

test('parse single upstream and decode escaped credentials once', async () => {
  const [node] = await importProfiles(
    { name: ' 山 ', url: 'quic://one%40two:pa%25ss%2Ctest@[::1]:8443#old' },
    assert.fail,
  )
  assert.deepEqual(node, {
    id: '',
    name: '山',
    host: '::1',
    port: 8443,
    username: 'one@two',
    password: 'pa%ss,test',
    protocol: 'quic',
  })
  assert.equal(endpoint(node), '[::1]:8443')
})
test('require a name and one URL before downloading anything', async () => {
  let calls = 0
  const download = async () => {
    calls++
    return 'https://name:pass@example.org'
  }
  for (const name of ['', ' \t', 'x'.repeat(101), 'a\0b']) {
    await assert.rejects(importProfiles({ ...config, name }, download), /节点名称/)
  }
  for (const url of [
    '',
    '{"proxy":"https://name:pass@example.org"}',
    'NAIVE_DOMAIN=example.org\nNAIVE_USER=a\nNAIVE_PASSWORD=b',
    Buffer.from('https://name:pass@example.org').toString('base64'),
    'https://a:b@one.example\nhttps://c:d@two.example',
    'https://source.example/' + 'a'.repeat(8192),
  ]) {
    await assert.rejects(importProfiles({ ...config, url }, download), /URL 无效/)
  }
  assert.equal(calls, 0)
})

test('errors do not reveal credentials or accept chains', async () => {
  for (const data of [
    'https://user:secret@x:65536',
    'https://user:secret@x/a',
    'http://user:secret@x',
    'quic://user:secret@a,https://b',
    '{"proxy":["a","b"]}',
    'https://user:secret@x:0',
    'https://x',
    'NAIVE_PASSWORD=secret',
  ]) {
    await assert.rejects(
      importProfiles(config, async () => data),
      (err) => !String(err).includes('secret'),
    )
  }
})
test('hours do not reset at midnight', () => {
  assert.equal(duration(90061000), '25:01:01')
  assert.equal(duration(-10), '00:00:00')
})

test('node links stay local and accept naive variants and override labels', async () => {
  for (const [prefix, protocol] of [
    ['naive', 'https'],
    ['naive+https', 'https'],
    ['NAIVE+QUIC', 'quic'],
    ['quic', 'quic'],
    ['https', 'https'],
  ]) {
    const [n] = await importProfiles(
      { name: '节点 A', url: prefix + '://a%40b:p%40ss@[::1]:9443#节点 B' },
      assert.fail,
    )
    assert.deepEqual(n, {
      id: '',
      name: '节点 A',
      host: '::1',
      port: 9443,
      protocol,
      username: 'a@b',
      password: 'p@ss',
    })
  }
  let calls = 0
  for (const url of [
    'https://user:secret@host/path',
    'https://user:@host',
    'http://user:secret@host',
    'file:///private',
  ]) {
    await assert.rejects(
      importProfiles({ name: '自定义', url }, () => {
        calls++
        return ''
      }),
      (e) => !String(e).includes('secret'),
    )
  }
  assert.equal(calls, 0)
})

test('download one config only, use supplied URL, ignore listeners and reject nested URLs', async () => {
  const [n] = await importProfiles(config, async (value) => {
    assert.equal(value, config.url)
    return '{"listen":"socks://0.0.0.0:1234","proxy":"https://a:b@example.org#Main"}'
  })
  assert.equal(n.host, 'example.org')
  assert.equal(n.name, config.name)
  assert.ok(!('listen' in n))
  const [env] = await importProfiles(
    config,
    async () => 'NAIVE_DOMAIN=env.example\nNAIVE_USER=a\nNAIVE_PASSWORD=b\nNAIVE_IMAGE=no',
  )
  assert.equal(env.host, 'env.example')
  assert.equal(env.username, 'a')
  assert.equal(env.password, 'b')
  assert.equal(env.name, config.name)
  let calls = 0
  await assert.rejects(
    importProfiles(config, async () => {
      calls++
      return 'https://other.example/file?token=private'
    }),
    (e) => !String(e).includes('private'),
  )
  assert.equal(calls, 1)
})

test('read plain and base64 UTF-8 subscriptions, reject malformed and excessive batches', async () => {
  const text = 'https://a:b@one.example#一\r\n\nnaive+quic://u:p@two.example:444#二'
  for (const format of [
    text,
    Buffer.from(text).toString('base64'),
    Buffer.from(text).toString('base64url'),
  ]) {
    const nodes = await importProfiles({ name: '测试', url: 'http://127.0.0.1/list' }, async () => format)
    assert.deepEqual(
      nodes.map((n) => [n.name, n.port, n.protocol]),
      [
        ['测试 1', 443, 'https'],
        ['测试 2', 444, 'quic'],
      ],
    )
  }
  const long = await importProfiles({ ...config, name: '长'.repeat(100) }, async () => text)
  assert.equal(long[1].name, '长'.repeat(98) + ' 2')
  for (const input of [
    '',
    '<html>password</html>',
    text + '\ninvalid',
    'x'.repeat(524289),
    'https://a:b@example.org\n'.repeat(257),
  ]) {
    await assert.rejects(importProfiles(config, async () => input))
  }
})
