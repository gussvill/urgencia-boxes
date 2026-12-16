import { expect, it } from 'vitest'

it('fails clearly when the host page omits the application root', async () => {
  await expect(import('../src/main')).rejects.toThrow('Application root is missing')
})
