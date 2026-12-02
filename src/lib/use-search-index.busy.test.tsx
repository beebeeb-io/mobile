// @ts-nocheck — bun runs this; `bun:test` types aren't in the Expo tsconfig.
// memsafe 31 — a throwing fetchIndex leaves useSearchIndex usable and makes no PUT.
import { describe, expect, mock, test } from 'bun:test';
import React from 'react';
import TestRenderer, { act } from 'react-test-renderer';

(globalThis as any).IS_REACT_ACT_ENVIRONMENT = true;

const calls = { save: 0 };
mock.module('./crypto-context', () => ({
  useCrypto: () => ({ isUnlocked: true, getIndexKey: async () => new Uint8Array(32) }),
}));
mock.module('./delete-cascade', () => ({ subscribeFilesDeleted: () => () => {} }));
mock.module('./search-index', () => ({
  createEmptyIndex: () => ({ files: {} }),
  fetchIndex: async () => { throw new Error('server_busy'); },
  saveIndex: async () => { calls.save += 1; },
  searchIndex: () => [],
  removeIndexEntry: (i: any) => i,
  updateIndexEntry: (i: any) => i,
  updateIndexEntries: (i: any) => i,
}));

const { useSearchIndex } = await import('./use-search-index');

describe('useSearchIndex with a throwing fetchIndex', () => {
  test('stays usable, reports unavailable, never PUTs', async () => {
    let api: any;
    function Probe() { api = useSearchIndex(); return null; }
    await act(async () => { TestRenderer.create(React.createElement(Probe)); });
    await act(async () => { await new Promise((r) => setTimeout(r, 0)); });
    expect(api.ready).toBe(true);
    expect(api.unavailable).toBe(true);
    expect(api.search('x')).toEqual([]);
    expect(api.getIndexedIds().size).toBe(0);
    api.indexFile('f', { name: 'a' });
    api.indexFiles([{ fileId: 'f', entry: { name: 'a' } }]);
    api.unindexFile('f');
    await new Promise((r) => setTimeout(r, 1700));
    expect(calls.save).toBe(0);
  });
});
