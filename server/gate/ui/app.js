'use strict'
const $ = (id) => document.getElementById(id)
const KEY = 'panel-password'
let state = null
let previous = null
let rates = new Map()
let timer = 0
let messageTimer = 0

function message(text) {
  $('message').textContent = text
  $('message').hidden = false
  clearTimeout(messageTimer)
  messageTimer = setTimeout(() => ($('message').hidden = true), 5000)
}

async function api(method, path, body) {
  let response
  try {
    response = await fetch('api/' + path, {
      method,
      headers: { Authorization: 'Bearer ' + sessionStorage.getItem(KEY) },
      body: body && JSON.stringify(body),
    })
  } catch {
    throw new Error('无法连接面板，请检查代理是否已连接')
  }
  const data = await response.json().catch(() => ({ error: '服务器响应无效' }))
  if (response.status === 401 || response.status === 429) showLogin()
  if (!response.ok) throw new Error(data.error || '请求失败')
  return data
}

function showLogin() {
  sessionStorage.removeItem(KEY)
  clearTimeout(timer)
  state = previous = null
  for (const dialog of document.querySelectorAll('dialog[open]')) dialog.close('cancel')
  $('app').hidden = true
  $('login').hidden = false
  $('password').focus()
}

function bytes(n) {
  const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB']
  let i = 0
  while (n >= 1024 && i < units.length - 1) {
    n /= 1024
    i++
  }
  return (i && n < 100 ? n.toFixed(1) : Math.round(n)) + ' ' + units[i]
}

function element(tag, text, className) {
  const node = document.createElement(tag)
  if (text !== undefined) node.textContent = text
  if (className) node.className = className
  return node
}

function button(text, action, className) {
  const node = element('button', text, className)
  node.addEventListener('click', () => action().catch((error) => message(error.message)))
  return node
}

function field(list, title, value, detail) {
  const box = element('div')
  const description = element('dd', value)
  if (detail) description.append(element('small', detail))
  box.append(element('dt', title), description)
  list.append(box)
}

// Resolves to true only when the user picks the primary action.
function ask(id) {
  const dialog = $(id)
  dialog.returnValue = 'cancel'
  dialog.showModal()
  return new Promise((resolve) =>
    dialog.addEventListener('close', () => resolve(dialog.returnValue === 'ok'), { once: true }),
  )
}

function confirmAction(title, text, action) {
  $('confirmTitle').textContent = title
  $('confirmText').textContent = text
  $('confirmOk').textContent = action
  return ask('confirm')
}

async function showSecret(name, password) {
  const link = '://' + name + ':' + password + '@' + state.domain
  $('httpsLink').value = 'https' + link
  $('quicLink').value = 'quic' + link
  await ask('secret')
  $('httpsLink').value = $('quicLink').value = ''
}

const path = (name, suffix = '') => 'accounts/' + encodeURIComponent(name) + suffix

async function edit(account) {
  $('editTitle').textContent = account.name
  $('enabled').checked = !account.disabled
  $('allow').value = account.allow.map((p) => p.replace(/^([\d.]+)\/32$|^(.*:.*)\/128$/, '$1$2')).join('\n')
  $('maxIPs').value = account.maxIPs
  $('useMine').textContent = '加入我当前的 IP ' + state.ip
  if (!(await ask('edit'))) return
  await api('PUT', path(account.name), {
    disabled: !$('enabled').checked,
    allow: $('allow').value.split(/[\s,]+/).filter(Boolean),
    maxIPs: Number($('maxIPs').value),
  })
  message('已保存')
  await refresh()
}

function card(account) {
  const node = element('section', undefined, 'account')
  node.dataset.name = account.name
  const top = element('div', undefined, 'top')
  const title = element('div', account.name, 'name')
  const online = account.online.length
  title.append(
    account.disabled
      ? element('span', '已停用', 'tag off')
      : element('span', online ? '在线' : '离线', online ? 'tag on' : 'tag'),
  )
  if (account.env) title.append(element('span', account.primary ? '主账号' : '.env 账号', 'tag'))
  const actions = element('div', undefined, 'actions')
  if (!account.primary) actions.append(button('设置', () => edit(account)))
  actions.append(
    button('清零流量', async () => {
      if (!(await confirmAction('清零流量', '清除 ' + account.name + ' 的累计流量？', '清零'))) return
      await api('DELETE', path(account.name, '/traffic'))
      await refresh()
    }),
  )
  if (!account.env) {
    actions.append(
      button('重置密码', async () => {
        const text = account.name + ' 的旧链接会立即失效，正在使用的连接会断开。'
        if (!(await confirmAction('重置密码', text, '重置'))) return
        const { password } = await api('POST', path(account.name, '/password'))
        await showSecret(account.name, password)
        await refresh()
      }),
      button(
        '删除',
        async () => {
          const text = '删除 ' + account.name + ' 后，正在使用的连接会立即断开，流量统计也会清除。'
          if (!(await confirmAction('删除账号', text, '删除'))) return
          await api('DELETE', path(account.name))
          await refresh()
        },
        'danger',
      ),
    )
  }
  top.append(title, actions)

  const list = element('dl')
  const rate = rates.get(account.name)
  field(list, '下载', bytes(account.down), rate && bytes(rate.down) + '/s')
  field(list, '上传', bytes(account.up), rate && bytes(rate.up) + '/s')
  const limit = account.maxIPs ? '最多 ' + account.maxIPs + ' 个 IP' : '数量不限'
  const ips = account.online.map((o) => o.ip + '（' + o.tunnels + ' 条连接）').join('、')
  field(list, '在线 IP', ips || '无', limit)
  field(list, '允许来源', account.allow.length ? account.allow.length + ' 条规则' : '不限制')
  node.append(top, list)
  return node
}

function render() {
  const online = state.accounts.filter((a) => a.online.length).length
  $('summary').textContent = state.accounts.length + ' 个账号，' + online + ' 个在线 · 你的 IP ' + state.ip
  // Rebuilding the list drops the keyboard focus. Return it to the same button.
  const focused = document.activeElement
  const name = focused?.closest('.account')?.dataset.name
  $('accounts').replaceChildren(...state.accounts.map(card))
  if (name === undefined) return
  const cards = [...document.querySelectorAll('.account')]
  const buttons = cards.find((c) => c.dataset.name === name)?.querySelectorAll('button') ?? []
  const target = [...buttons].find((b) => b.textContent === focused.textContent) ?? $('add')
  target.focus({ preventScroll: true })
}

async function refresh() {
  clearTimeout(timer)
  try {
    state = await api('GET', 'state')
    const now = performance.now()
    rates = new Map()
    for (const a of state.accounts) {
      const old = previous?.accounts.get(a.name)
      if (!old || a.up < old.up || a.down < old.down) continue
      const seconds = (now - previous.at) / 1000
      rates.set(a.name, { up: (a.up - old.up) / seconds, down: (a.down - old.down) / seconds })
    }
    previous = { at: now, accounts: new Map(state.accounts.map((a) => [a.name, a])) }
    $('login').hidden = true
    $('app').hidden = false
    render()
  } finally {
    if (sessionStorage.getItem(KEY)) timer = setTimeout(poll, 3000)
  }
}

const poll = () => (document.hidden ? (timer = setTimeout(poll, 3000)) : refresh().catch((e) => message(e.message)))

$('loginForm').addEventListener('submit', (event) => {
  event.preventDefault()
  sessionStorage.setItem(KEY, $('password').value)
  $('password').value = ''
  refresh().catch((error) => message(error.message))
})
$('logout').addEventListener('click', showLogin)
$('add').addEventListener('click', async () => {
  $('newName').value = ''
  try {
    if (!(await ask('create'))) return
    const name = $('newName').value
    const { password } = await api('POST', 'accounts', { name })
    await showSecret(name, password)
    await refresh()
  } catch (error) {
    message(error.message)
  }
})
$('useMine').addEventListener('click', () => {
  const lines = $('allow').value.split(/[\s,]+/).filter(Boolean)
  if (!lines.includes(state.ip)) lines.push(state.ip)
  $('allow').value = lines.join('\n')
})
// Not submit buttons, because Enter activates the first submit button of a form.
for (const node of document.querySelectorAll('[data-cancel]')) {
  node.addEventListener('click', () => node.closest('dialog').close('cancel'))
}
for (const node of document.querySelectorAll('[data-copy]')) {
  node.addEventListener('click', () => {
    // The Clipboard API is unavailable because the page is plain HTTP inside the tunnel.
    $(node.dataset.copy).select()
    if (!document.execCommand('copy')) return
    node.textContent = '已复制'
    setTimeout(() => (node.textContent = '复制'), 1500)
  })
}
if (sessionStorage.getItem(KEY)) refresh().catch((error) => message(error.message))
else showLogin()
