import { MemoryKeyStorage, NamedKeyStorage, type KeyStorage } from '@core/mls/identity'

const PREFIX = 'portochat:key:'

/**
 * Keeps encryption keys in localStorage. Some browsers block that, for example
 * in private windows. The keys then only last until the page is closed, and
 * others are warned about a changed key the next time.
 */
export function createBrowserKeyStorage(): KeyStorage {
  let storage: KeyStorage
  try {
    localStorage.setItem(PREFIX, '')
    localStorage.removeItem(PREFIX)
    storage = new NamedKeyStorage(
      (name) => localStorage.getItem(PREFIX + name),
      (name, value) => localStorage.setItem(PREFIX + name, value)
    )
  } catch {
    storage = new MemoryKeyStorage()
  }
  return storage
}
