import { useEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { Alert, App, Button, Dropdown, Modal, Spin, type MenuProps } from 'antd'
import { XProvider } from '@ant-design/x'
import zhCN from 'antd/locale/zh_CN'
import xCN from '@ant-design/x/locale/zh_CN'
import { Ellipsis, Plus, Search, Settings, X } from 'lucide-react'
import { observeClient, useClient, type Snapshot, type Status } from './client'
import { duration, endpoint, linkPrefix, type NodeProfile } from './nodes'
import { NodeEditor, Preferences } from './Forms'
import './style.css'

type Editor = { node?: NodeProfile; initialUrl?: string }
const tools = {
  settings: '偏好设置',
  logs: '运行日志',
}

function More({
  label,
  items,
  disabled,
  icon: Icon = Ellipsis,
}: {
  icon?: typeof Ellipsis
  label: string
  items: MenuProps['items']
  disabled?: boolean
}) {
  return (
    <Dropdown menu={{ items }} trigger={['click']} placement="bottomRight" disabled={disabled} autoFocus>
      <button className="icon" aria-label={label} title={label} aria-haspopup="menu" disabled={disabled}>
        <Icon />
      </button>
    </Dropdown>
  )
}

function Elapsed({ since }: { since: number }) {
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(timer)
  }, [])
  return <time>{duration(now - since)}</time>
}

function Connection({ status }: { status: Status }) {
  const { busy } = useClient()
  const active = !!status.activeId
  const pending = busy === 'connect' || busy === 'disconnect'
  const failed = active && status.latencyMs === null
  let label = active ? '已连接' : '未连接'
  if (!status.coreVersion) label = '内核不可用'
  else if (busy === 'connect') label = active ? '正在切换' : '正在连接'
  else if (busy === 'disconnect') label = '正在断开'
  else if (failed) label = '检测失败'
  return (
    <div className="connection">
      <span role="status" className={failed || pending ? 'pending' : active ? 'online' : ''}>
        {label}
      </span>
      {status.startedAt && !pending && <Elapsed since={status.startedAt} />}
    </div>
  )
}

function SocksAddress({ port }: { port: number }) {
  const { message } = App.useApp()
  const address = '127.0.0.1:' + port
  async function copy() {
    try {
      await navigator.clipboard.writeText(address)
      message.success('已复制 ' + address)
    } catch {
      message.error('无法访问剪贴板')
    }
  }
  return (
    <footer>
      <button title="复制地址" aria-label={'复制 SOCKS5 地址 ' + address} onClick={copy}>
        SOCKS5 <code>{address}</code>
      </button>
    </footer>
  )
}

function Logs({ status }: { status: Status }) {
  const { run, busy } = useClient()
  return (
    <>
      <div className="log-heading">
        <span>{status.coreVersion ? 'naive ' + status.coreVersion : '未检测到内核'}</span>
        <Button type="text" loading={busy === 'refresh'} onClick={() => void run({ type: 'refresh' })}>
          刷新
        </Button>
      </div>
      <pre>{status.logs.length ? status.logs.slice().reverse().join('\n') : '暂无记录'}</pre>
    </>
  )
}

function Row({
  status,
  node,
  edit,
  connect,
  selected,
}: {
  status: Status
  node: NodeProfile
  edit: () => void
  connect: () => void
  selected: boolean
}) {
  const { busy, run } = useClient()
  const { modal } = App.useApp()
  const active = node.id === status.activeId
  const address = endpoint(node)
  function remove() {
    modal.confirm({
      centered: true,
      icon: null,
      title: '删除节点「' + node.name + '」？',
      content: '同时移除本机保存的密码。远端服务不受影响。',
      okButtonProps: { danger: true },
      okText: '删除',
      cancelText: '取消',
      onOk: async () => {
        await run({ type: 'delete', id: node.id })
      },
    })
  }
  return (
    <li data-selected={selected || undefined}>
      <div className="profile">
        <b title={node.name}>{node.name}</b>
        <small title={address}>
          {node.protocol.toUpperCase()} · {address}
        </small>
      </div>
      {active && (
        <button
          className="latency"
          aria-label="检测连接"
          title="重新检测连接"
          disabled={!!busy}
          onClick={() => void run({ type: 'check' })}
        >
          {busy === 'check' ? '检测中' : status.latencyMs === null ? '重试' : status.latencyMs + ' ms'}
        </button>
      )}
      <Button
        className="connect"
        type={active ? 'primary' : 'default'}
        loading={(selected && busy === 'connect') || (active && busy === 'disconnect')}
        disabled={!!busy || (!active && !status.coreVersion)}
        onClick={active ? () => void run({ type: 'disconnect' }) : connect}
      >
        {active ? '断开' : status.activeId ? '切换' : '连接'}
      </Button>
      <More
        label={'更多 ' + node.name}
        disabled={!!busy}
        items={[
          ...(active
            ? [{ key: 'check', label: '检测连接', onClick: () => void run({ type: 'check' }) }]
            : []),
          { key: 'edit', label: '编辑节点', disabled: active, onClick: edit },
          { key: 'delete', label: '删除节点', disabled: active, danger: true, onClick: remove },
        ]}
      />
    </li>
  )
}

function Desktop() {
  const { snapshot, busy, error, run } = useClient()
  useEffect(observeClient, [])
  if (snapshot) return <NodeList {...snapshot} />
  return (
    <main>
      {error ? (
        <Alert
          type="error"
          title={error}
          action={
            <Button loading={!!busy} onClick={() => void run({ type: 'refresh' })}>
              重试
            </Button>
          }
        />
      ) : (
        <div className="center">
          <Spin />
        </div>
      )}
    </main>
  )
}

function NodeList({ nodes, status, settings, defaults }: Snapshot) {
  const { busy, error, run } = useClient()
  const [tool, setTool] = useState<keyof typeof tools | null>(null)
  const [editor, setEditor] = useState<Editor | null>(null)
  const [query, setQuery] = useState<string | null>(null)
  const [selected, select] = useState('')
  const list = useRef<HTMLUListElement>(null)
  useEffect(() => {
    if (selected && query === null) {
      list.current?.querySelector('[data-selected]')?.scrollIntoView({ block: 'nearest' })
    }
  }, [selected, query])

  const add = () => setEditor({})
  const close = () => setTool(null)
  const filter = query?.trim().toLowerCase()
  const matches = filter
    ? nodes.filter((n) => [n.name, endpoint(n), n.protocol].some((s) => s.toLowerCase().includes(filter)))
    : nodes

  useEffect(() => {
    if (editor || tool || busy) return
    function shortcuts(e: KeyboardEvent) {
      if (e.target instanceof Element && e.target.closest('[role=dialog]')) return
      if (!(e.metaKey || e.ctrlKey) || e.altKey || e.shiftKey || e.defaultPrevented) return
      if (e.key === 'f' && nodes.length) setQuery('')
      else if (e.key === 'n') setEditor({})
      else if (e.key === ',') setTool('settings')
      else return
      e.preventDefault()
    }
    function pasteLink(event: ClipboardEvent) {
      if (event.defaultPrevented || document.querySelector('[role=dialog]')) return
      if (event.target instanceof Element && event.target.closest('input, textarea, [contenteditable]'))
        return
      const source = event.clipboardData?.getData('text/plain').trim()
      if (!source || /[\r\n]/.test(source) || !linkPrefix.test(source)) return
      event.preventDefault()
      setEditor({ initialUrl: source })
    }
    window.addEventListener('paste', pasteLink)
    window.addEventListener('keydown', shortcuts)
    return () => {
      window.removeEventListener('paste', pasteLink)
      window.removeEventListener('keydown', shortcuts)
    }
  }, [editor, tool, busy, nodes.length])

  return (
    <main>
      <header>
        {query !== null && nodes.length ? (
          <div className="search">
            <Search />
            <input
              aria-label="搜索节点"
              autoFocus
              placeholder="搜索节点"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === 'Escape') setQuery(null)
              }}
            />
            <button className="icon" aria-label="关闭搜索" onClick={() => setQuery(null)}>
              <X />
            </button>
          </div>
        ) : (
          <>
            <Connection status={status} />
            <div className="actions">
              {nodes.length > 1 && (
                <button className="icon" aria-label="搜索节点" title="搜索节点" onClick={() => setQuery('')}>
                  <Search />
                </button>
              )}
              {nodes.length > 0 && (
                <button
                  className="icon"
                  aria-label="添加节点"
                  title="添加节点"
                  onClick={add}
                  disabled={!!busy}
                >
                  <Plus />
                </button>
              )}
              <More
                label="更多操作"
                icon={Settings}
                disabled={!!busy}
                items={[
                  { key: 'settings', label: tools.settings, onClick: () => setTool('settings') },
                  { key: 'logs', label: tools.logs, onClick: () => setTool('logs') },
                ]}
              />
            </div>
          </>
        )}
      </header>
      {error && !editor && !tool && (
        <Alert type="error" title={error} closable={{ onClose: () => useClient.setState({ error: '' }) }} />
      )}
      {!nodes.length && (
        <div className="center empty">
          <Button type="primary" icon={<Plus />} onClick={add}>
            添加节点
          </Button>
        </div>
      )}
      {nodes.length > 0 && (
        <>
          {matches.length ? (
            <ul ref={list} aria-label="节点">
              {matches.map((node) => (
                <Row
                  key={node.id}
                  node={node}
                  status={status}
                  edit={() => setEditor({ node })}
                  selected={selected === node.id}
                  connect={() => {
                    select(node.id)
                    setQuery(null)
                    void run({ type: 'connect', id: node.id })
                  }}
                />
              ))}
            </ul>
          ) : (
            <div className="center">未找到匹配节点</div>
          )}
          <SocksAddress port={settings.socksPort} />
        </>
      )}
      {tool && (
        <Modal open centered width={448} title={tools[tool]} onCancel={close} footer={null}>
          {tool === 'settings' && (
            <Preferences
              settings={settings}
              defaults={defaults}
              connected={!!status.activeId}
              close={close}
            />
          )}
          {tool === 'logs' && <Logs status={status} />}
        </Modal>
      )}
      {editor && (
        <NodeEditor
          {...editor}
          close={() => setEditor(null)}
          saved={(id) => {
            select(id)
            setQuery(null)
          }}
        />
      )}
    </main>
  )
}

createRoot(document.getElementById('root')!).render(
  <XProvider
    button={{ autoInsertSpace: false }}
    locale={{ ...xCN, ...zhCN }}
    theme={{
      token: {
        colorPrimary: '#222326',
        colorText: '#202124',
        colorTextSecondary: '#72757b',
        colorBorder: '#dddfe2',
        colorBgMask: 'rgba(14, 16, 22, 0.18)',
        borderRadius: 7,
        controlHeight: 32,
        fontSize: 13,
        fontFamily: '-apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif',
      },
      components: {
        Button: { primaryShadow: 'none', defaultShadow: 'none' },
        Modal: { borderRadiusLG: 12 },
        Input: { activeShadow: '0 0 0 2px #2223260d' },
      },
    }}
  >
    <App message={{ maxCount: 1, duration: 1.5 }}>
      <Desktop />
    </App>
  </XProvider>,
)
