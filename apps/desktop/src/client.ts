import { invoke, isTauri } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { create } from 'zustand'
import type { Draft, NodeProfile } from './nodes'

export type Settings = { socksPort: number; checkUrl: string }
export type Status = {
  activeId: string | null
  startedAt: number | null
  latencyMs: number | null
  coreVersion: string | null
  logs: string[]
}
export type Snapshot = { nodes: NodeProfile[]; settings: Settings; defaults: Settings; status: Status }
type Action =
  | { type: 'import'; profiles: Draft[] }
  | { type: 'connect' | 'delete'; id: string }
  | { type: 'edit'; node: NodeProfile; password: string | null }
  | { type: 'configure'; settings: Settings }
  | { type: 'disconnect' | 'check' | 'refresh' }

type Client = {
  snapshot: Snapshot | null
  busy: Action['type'] | null
  error: string
  run: (action: Action) => Promise<Snapshot | null>
}

export const downloadConfig = (url: string) => invoke<string>('download_config', { url })

const request = (action: Action) => invoke<Snapshot>('request', { action })

export const useClient = create<Client>((set, get) => ({
  snapshot: null,
  busy: null,
  error: '',
  async run(action) {
    if (get().busy) return null
    if (!isTauri()) {
      set({
        snapshot: null,
        error: '桌面服务不可用',
      })
      return null
    }
    set({ busy: action.type })
    try {
      const snapshot = await request(action)
      set({ snapshot, error: '' })
      return snapshot
    } catch (error) {
      // A failed switch can leave the old profile running or disconnect it.
      const snapshot = action.type === 'refresh' ? null : await request({ type: 'refresh' }).catch(() => null)
      set({ snapshot, error: String(error) })
      return null
    } finally {
      set({ busy: null })
    }
  },
}))

export function observeClient() {
  if (!isTauri()) {
    void useClient.getState().run({ type: 'refresh' })
    return
  }
  // Tray actions run natively, even when the hidden webview is suspended.
  // Re-read the latest state after any in-flight window action finishes.
  let pending: string | undefined
  let disposed = false
  let generation = 0
  async function sync() {
    const before = useClient.getState()
    if (disposed || before.busy) return
    const current = ++generation
    try {
      const snapshot = await request({ type: 'refresh' })
      if (!disposed && current === generation && useClient.getState() === before) {
        const error = pending ?? before.error
        pending = undefined
        useClient.setState({ snapshot, error })
      }
    } catch {
      if (!disposed && current === generation && useClient.getState() === before) {
        useClient.setState({ error: '无法获取内核状态' })
      }
    }
  }
  const unsubscribe = useClient.subscribe((state, previous) => {
    if (previous.busy && !state.busy && pending !== undefined) void sync()
  })
  const listener = listen<string | null>('client-changed', ({ payload }) => {
    pending = payload ?? ''
    void sync()
  })
  window.addEventListener('focus', sync)
  void useClient.getState().run({ type: 'refresh' })
  return () => {
    disposed = true
    unsubscribe()
    window.removeEventListener('focus', sync)
    void listener.then((unlisten) => unlisten())
  }
}
