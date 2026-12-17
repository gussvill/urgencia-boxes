import type { Operations } from './contract'

interface CallOptions<K extends keyof Operations> {
  params?: Operations[K]['params']
  body?: Operations[K]['body']
  csrfToken?: string
  key?: string
}

export class ServiceFailure extends Error {}

export function call<K extends keyof Operations>(id: K, options: CallOptions<K> = {}): Promise<Operations[K]['response']> {
  return Promise.reject(new Error(`${id} is not available${options.key ?? ''}`))
}
