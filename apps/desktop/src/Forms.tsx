import { useState } from 'react'
import { Alert, Button, Form, Input, InputNumber, Modal } from 'antd'
import { downloadConfig, useClient, type Settings } from './client'
import { importProfiles, type NodeInput, type NodeProfile } from './nodes'

const required = [{ required: true, message: '必填' }]
const portProps = { min: 1, max: 65535, precision: 0, controls: false } as const

export function NodeEditor({
  node,
  initialUrl = '',
  close,
  saved,
}: {
  node?: NodeProfile
  initialUrl?: string
  close: () => void
  saved: (id: string) => void
}) {
  const [form] = Form.useForm<NodeInput>()
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const run = useClient((state) => state.run)

  async function submit(values: NodeInput) {
    if (saving) return
    setSaving(true)
    setError('')
    try {
      let result
      if (node && !values.url.trim()) {
        result = await run({ type: 'edit', node: { ...node, name: values.name.trim() }, password: null })
      } else {
        const profiles = await importProfiles(values, downloadConfig)
        if (node) {
          if (profiles.length !== 1) throw new Error('编辑时只能导入一个节点')
          const { password, ...profile } = profiles[0]
          result = await run({ type: 'edit', node: { ...profile, id: node.id }, password })
        } else {
          result = await run({ type: 'import', profiles })
        }
      }
      if (!result) {
        setError(useClient.getState().error || '保存失败')
        useClient.setState({ error: '' })
        return
      }
      saved(node?.id ?? result.nodes[result.nodes.length - 1].id)
      close()
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e))
    } finally {
      setSaving(false)
    }
  }

  return (
    <Modal
      open
      centered
      title={node ? '编辑节点' : '添加节点'}
      width={416}
      onCancel={() => !saving && close()}
      onOk={() => form.submit()}
      okText={node ? '保存' : '添加'}
      cancelButtonProps={{ disabled: saving }}
      confirmLoading={saving}
      mask={{ closable: false }}
      keyboard={!saving}
      closable={false}
    >
      <Form
        form={form}
        colon={false}
        initialValues={{ name: node?.name ?? '', url: initialUrl }}
        onFinish={submit}
        onValuesChange={() => setError('')}
        onKeyDown={(event) => {
          if (event.key !== 'Enter' || event.nativeEvent.isComposing) return
          event.preventDefault()
          form.submit()
        }}
        disabled={saving}
        requiredMark={false}
        autoComplete="off"
      >
        <Form.Item name="name" label="名称" rules={[{ required: true, whitespace: true, message: '必填' }]}>
          <Input maxLength={100} autoFocus />
        </Form.Item>
        <Form.Item name="url" label="URL" rules={node ? [] : required}>
          <Input.Password
            autoComplete="new-password"
            placeholder={node ? '未更改' : undefined}
            spellCheck={false}
            onPaste={(event) => {
              if (/[\r\n]/.test(event.clipboardData.getData('text/plain').trim())) {
                event.preventDefault()
                setError('一次只能填写一个 URL')
              }
            }}
          />
        </Form.Item>
      </Form>
      {error && <Alert type="error" title={error} />}
    </Modal>
  )
}

export function Preferences({
  settings,
  defaults,
  connected,
  close,
}: {
  settings: Settings
  defaults: Settings
  connected: boolean
  close: () => void
}) {
  const [form] = Form.useForm<Settings>()
  const { busy, run } = useClient()
  const [error, setError] = useState('')
  async function save(values: Settings) {
    if (await run({ type: 'configure', settings: values })) close()
    else if (useClient.getState().snapshot) {
      setError(useClient.getState().error)
      useClient.setState({ error: '' })
    }
  }
  return (
    <Form
      colon={false}
      requiredMark={false}
      form={form}
      initialValues={settings}
      onFinish={save}
      disabled={connected}
    >
      <Form.Item label="SOCKS5" name="socksPort" rules={required}>
        <InputNumber {...portProps} prefix="127.0.0.1:" />
      </Form.Item>
      <Form.Item label="检测地址" name="checkUrl" rules={required}>
        <Input spellCheck={false} />
      </Form.Item>
      {error && <Alert type="error" title={error} />}
      <div className="buttons">
        <Button type="text" onClick={() => form.setFieldsValue(defaults)}>
          恢复默认值
        </Button>
        <Button type="primary" htmlType="submit" loading={busy === 'configure'}>
          保存设置
        </Button>
      </div>
    </Form>
  )
}
