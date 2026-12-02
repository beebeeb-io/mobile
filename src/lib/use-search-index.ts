/**
 * useSearchIndex — fetches the encrypted vault search index once the vault
 * is unlocked, holds it in state, and exposes `search(query)` for incremental
 * client-side querying as the user types.
 *
 * Mutating helpers (`indexFile`, `unindexFile`) keep the in-memory index up
 * to date when the user uploads or deletes files. Persistence to the server
 * is debounced — the index is uploaded at most once per `SAVE_DEBOUNCE_MS`
 * after the last edit so a burst of uploads doesn't trigger a burst of PUTs.
 */

import { useCallback, useEffect, useRef, useState } from 'react'
import { useCrypto } from './crypto-context'
import {
  createEmptyIndex,
  fetchIndex,
  removeIndexEntry,
  saveIndex,
  searchIndex,
  updateIndexEntry,
  updateIndexEntries,
  type SearchIndex,
  type SearchIndexEntry,
  type SearchResult,
} from './search-index'
import { subscribeFilesDeleted } from './delete-cascade'

const SAVE_DEBOUNCE_MS = 1500

export interface UseSearchIndex {
  /** True once the first fetch attempt has settled (success OR failure). */
  ready: boolean
  /** True when the index read failed or the server was busy (memsafe 31): there
   *  is no in-memory index, search returns nothing, and nothing is rebuilt or
   *  PUT, so the server's real index is never overwritten by an empty one. */
  unavailable: boolean
  /** Run a client-side query against the in-memory index. */
  search: (query: string) => SearchResult[]
  /** Insert/update an entry; schedules a debounced server save. */
  indexFile: (fileId: string, entry: SearchIndexEntry) => void
  /** Insert/update a batch with one full-index clone and one save schedule. */
  indexFiles: (entries: readonly { fileId: string; entry: SearchIndexEntry }[]) => void
  /** Remove an entry; schedules a debounced server save. */
  unindexFile: (fileId: string) => void
  /** Ids currently present in the in-memory index — for the full-vault reconcile
   *  (task 0778A) that back-fills files added on another client. */
  getIndexedIds: () => Set<string>
  /** Snapshot of the in-memory index entries (decrypted name + parent per id).
   *  Used by the move picker (0796) as the cached, complete folder source. */
  allEntries: () => Record<string, SearchIndexEntry>
}

export function useSearchIndex(): UseSearchIndex {
  const { isUnlocked, getIndexKey } = useCrypto()
  const indexRef = useRef<SearchIndex | null>(null)
  const indexKeyRef = useRef<Uint8Array | null>(null)
  const [ready, setReady] = useState(false)
  const [unavailable, setUnavailable] = useState(false)
  const saveTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)

  // Fetch the index from the server as soon as the vault is unlocked. If the
  // user signs out and back in we throw away the previous in-memory copy and
  // refetch with the new master key.
  useEffect(() => {
    if (!isUnlocked) {
      indexRef.current = null
      indexKeyRef.current = null
      setReady(false)
      setUnavailable(false)
      return
    }

    let cancelled = false
    void (async () => {
      try {
        const indexKey = await getIndexKey()
        if (cancelled) return
        indexKeyRef.current = indexKey

        const fetched = await fetchIndex(indexKey)
        if (cancelled) return
        indexRef.current = fetched ?? createEmptyIndex()
        setUnavailable(false)
      } catch {
        // fetchIndex throws on a busy or failed read (memsafe 29). Do NOT
        // install an empty index: indexFile would schedule a PUT of it and
        // overwrite the server's real index. Leave it null (search -> [],
        // indexFile/unindexFile no-op, no save) until the next unlock.
        if (!cancelled) setUnavailable(true)
      } finally {
        if (!cancelled) setReady(true)
      }
    })()

    return () => { cancelled = true }
  }, [isUnlocked, getIndexKey])

  const scheduleSave = useCallback(() => {
    if (saveTimerRef.current) clearTimeout(saveTimerRef.current)
    saveTimerRef.current = setTimeout(() => {
      saveTimerRef.current = null
      const idx = indexRef.current
      const key = indexKeyRef.current
      if (!idx || !key) return
      void saveIndex(idx, key).catch(() => { /* swallow */ })
    }, SAVE_DEBOUNCE_MS)
  }, [])

  const search = useCallback((query: string): SearchResult[] => {
    const idx = indexRef.current
    if (!idx) return []
    return searchIndex(idx, query)
  }, [])

  const getIndexedIds = useCallback((): Set<string> => {
    const idx = indexRef.current
    return new Set(idx ? Object.keys(idx.files) : [])
  }, [])

  const allEntries = useCallback((): Record<string, SearchIndexEntry> => {
    return indexRef.current?.files ?? {}
  }, [])

  const indexFile = useCallback((fileId: string, entry: SearchIndexEntry) => {
    if (!indexRef.current) return
    indexRef.current = updateIndexEntry(indexRef.current, fileId, entry)
    scheduleSave()
  }, [scheduleSave])

  const indexFiles = useCallback((entries: readonly { fileId: string; entry: SearchIndexEntry }[]) => {
    if (!indexRef.current || entries.length === 0) return
    indexRef.current = updateIndexEntries(
      indexRef.current,
      entries.map(({ fileId, entry }) => [fileId, entry] as const),
    )
    scheduleSave()
  }, [scheduleSave])

  const unindexFile = useCallback((fileId: string) => {
    if (!indexRef.current) return
    indexRef.current = removeIndexEntry(indexRef.current, fileId)
    scheduleSave()
  }, [scheduleSave])

  // 0818 — the delete-cascade dispatcher (a plain module) can't reach this
  // hook's in-memory index + key, so it publishes deleted ids to a bus we
  // subscribe to here. This closes the 0817 search-index seam: a delete (local
  // OR sync-arrived, subtree-expanded) drops every affected entry, fixing the
  // "web-deleted file stays searchable / folder-delete misses descendants" hole.
  useEffect(() => {
    const unsubscribe = subscribeFilesDeleted((ids) => {
      const idx = indexRef.current
      if (!idx) return
      let next = idx
      let changed = false
      for (const id of ids) {
        if (next.files[id]) {
          next = removeIndexEntry(next, id)
          changed = true
        }
      }
      if (changed) {
        indexRef.current = next
        scheduleSave()
      }
    })
    return unsubscribe
  }, [scheduleSave])

  // Flush any pending save when the consumer unmounts (best-effort).
  useEffect(() => {
    return () => {
      if (saveTimerRef.current) {
        clearTimeout(saveTimerRef.current)
        saveTimerRef.current = null
      }
    }
  }, [])

  return { ready, unavailable, search, indexFile, indexFiles, unindexFile, getIndexedIds, allEntries }
}
