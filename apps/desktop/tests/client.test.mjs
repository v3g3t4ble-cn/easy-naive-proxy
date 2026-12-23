import assert from 'node:assert/strict'
import test from 'node:test'
import { useClient } from '../src/client.ts'

test('without the desktop backend the client never supplies a local snapshot', async () => {
  assert.equal(useClient.getState().snapshot, null)
  assert.equal(await useClient.getState().run({ type: 'refresh' }), null)
  const { snapshot, error } = useClient.getState()
  assert.equal(snapshot, null)
  assert.ok(error)
})
