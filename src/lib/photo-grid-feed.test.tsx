// @ts-nocheck — react-test-renderer harness.
/**
 * ir-14 — Photos open must not rebuild and re-send the whole grid on every
 * metadata step, and the created_at sort must parse each date once.
 */
import { describe, expect, test } from 'bun:test';
import React, { useMemo, useState } from 'react';
import { act, create } from 'react-test-renderer';
import {
  GRID_FEED_DEBOUNCE_MS,
  parseCreatedAt,
  sortByCreatedAtDesc,
  sortDescByKey,
  useDebouncedSnapshot,
} from './photo-grid-feed';

globalThis.IS_REACT_ACT_ENVIRONMENT = true;

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

function generatePhotos(count: number) {
  const photos = [];
  const base = Date.UTC(2020, 0, 1);
  for (let i = 0; i < count; i += 1) {
    // Deterministic mix: ISO strings, epoch seconds, epoch ms, duplicates,
    // empty and unparsable values (both sort as 0).
    const t = base + ((i * 7919) % 100_000) * 60_000;
    let created_at: string;
    switch (i % 7) {
      case 0: created_at = String(Math.floor(t / 1000)); break;
      case 1: created_at = String(t); break;
      case 2: created_at = i % 70 === 2 ? 'not a date' : new Date(t).toISOString(); break;
      case 3: created_at = i % 91 === 3 ? '' : ` ${new Date(t).toISOString()} `; break;
      default: created_at = new Date(t).toISOString();
    }
    photos.push({ id: `p${i}`, created_at });
  }
  return photos;
}

describe('sortByCreatedAtDesc', () => {
  const photos = generatePhotos(50_000);

  test('parses each created_at exactly once (50,000 photos)', () => {
    let calls = 0;
    const counting = (value) => {
      calls += 1;
      return parseCreatedAt(value);
    };
    sortByCreatedAtDesc(photos, counting);
    expect(calls).toBe(50_000);
  });

  test('order is identical to the old in-comparator parse', () => {
    const old = photos
      .slice()
      .sort((a, b) => (parseCreatedAt(b.created_at)?.getTime() ?? 0) - (parseCreatedAt(a.created_at)?.getTime() ?? 0));
    const next = sortByCreatedAtDesc(photos);
    expect(next.map((p) => p.id)).toEqual(old.map((p) => p.id));
  });

  test('does not mutate its input', () => {
    const input = photos.slice(0, 100);
    const before = input.map((p) => p.id);
    sortByCreatedAtDesc(input);
    expect(input.map((p) => p.id)).toEqual(before);
  });

  test('sortDescByKey matches the old preparePhotoEntries comparator, NaN dates included', () => {
    const entries = photos.slice(0, 5_000);
    const key = (e) => new Date(e.created_at).getTime();
    const old = entries.slice().sort((a, b) => key(b) - key(a));
    let calls = 0;
    const next = sortDescByKey(entries, (e) => {
      calls += 1;
      return key(e);
    });
    expect(calls).toBe(5_000);
    expect(next.map((p) => p.id)).toEqual(old.map((p) => p.id));
  });
});

// A stand-in for NativePhotosGridView: counts each new `items` prop.
const gridItemsSent: unknown[] = [];
function MockNativeGrid({ items }) {
  if (gridItemsSent[gridItemsSent.length - 1] !== items) gridItemsSent.push(items);
  return null;
}

let setters = null;

// Mirrors PhotosScreen's nativePhotoItems wiring: groups are live, the
// metadata maps reach the grid through useDebouncedSnapshot.
function Harness({ photos }) {
  const [decryptedNames, setDecryptedNames] = useState({});
  const [decryptedMimeTypes, setDecryptedMimeTypes] = useState({});
  const [thumbnailUris, setThumbnailUris] = useState({});
  const [photoKitAssetMap, setPhotoKitAssetMap] = useState(new Map());
  const [, setUnrelated] = useState(0);
  setters = { setDecryptedNames, setDecryptedMimeTypes, setThumbnailUris, setPhotoKitAssetMap, setUnrelated };
  const groups = useMemo(() => [{ key: '2026-12', label: 'December 2026', data: photos }], [photos]);
  const gridFeed = useDebouncedSnapshot({ decryptedNames, decryptedMimeTypes, thumbnailUris, photoKitAssetMap });
  const items = useMemo(() => {
    const out = [];
    for (const group of groups) {
      for (const photo of group.data) {
        out.push({
          id: photo.id,
          displayName: gridFeed.decryptedNames[photo.id] ?? null,
          mimeType: gridFeed.decryptedMimeTypes[photo.id] ?? null,
          thumbnailUri: gridFeed.thumbnailUris[photo.id] ?? null,
          localAssetId: gridFeed.photoKitAssetMap.get(photo.id) ?? null,
          monthKey: group.key,
          monthLabel: group.label,
        });
      }
    }
    return out;
  }, [gridFeed, groups]);
  return <MockNativeGrid items={items} />;
}

describe('native grid items during Photos open', () => {
  const photos = generatePhotos(5_000);

  test('10 metadata and thumbnail bursts inside one window send items at most twice', async () => {
    gridItemsSent.length = 0;
    let tree;
    await act(async () => { tree = create(<Harness photos={photos} />); });
    expect(gridItemsSent.length).toBe(1);

    for (let burst = 0; burst < 10; burst += 1) {
      await act(async () => {
        const slice = photos.slice(burst * 500, burst * 500 + 500);
        if (burst % 2 === 0) {
          setters.setDecryptedNames((prev) => {
            const next = { ...prev };
            for (const p of slice) next[p.id] = `${p.id}.jpg`;
            return next;
          });
          setters.setDecryptedMimeTypes((prev) => {
            const next = { ...prev };
            for (const p of slice) next[p.id] = 'image/jpeg';
            return next;
          });
        } else {
          setters.setThumbnailUris((prev) => {
            const next = { ...prev };
            for (const p of slice) next[p.id] = `file:///thumbs/${p.id}.jpg`;
            return next;
          });
          setters.setPhotoKitAssetMap((prev) => {
            const next = new Map(prev);
            for (const p of slice) next.set(p.id, `asset-${p.id}`);
            return next;
          });
        }
      });
      await sleep(10);
    }
    // Still inside the window: nothing new sent yet.
    expect(gridItemsSent.length).toBe(1);

    await act(async () => { await sleep(GRID_FEED_DEBOUNCE_MS + 150); });
    expect(gridItemsSent.length).toBeLessThanOrEqual(2);
    expect(gridItemsSent.length).toBe(2);
    const last = gridItemsSent[gridItemsSent.length - 1];
    expect(last.length).toBe(5_000);
    expect(last[0].displayName).toBe(`${photos[0].id}.jpg`);
    expect(last[4_999].thumbnailUri).toBe(`file:///thumbs/${photos[4_999].id}.jpg`);
    expect(last[4_999].localAssetId).toBe(`asset-${photos[4_999].id}`);

    // Re-renders with unchanged maps send nothing.
    await act(async () => { setters.setUnrelated((n) => n + 1); });
    await act(async () => { await sleep(GRID_FEED_DEBOUNCE_MS + 50); });
    expect(gridItemsSent.length).toBe(2);

    await act(async () => { tree.unmount(); });
  });

  test('a steady stream still reaches the grid within the max wait', async () => {
    gridItemsSent.length = 0;
    let tree;
    await act(async () => { tree = create(<Harness photos={photos.slice(0, 200)} />); });
    // One change every 100 ms for 1.4 s: the trailing window never goes
    // quiet, so only the 1 s max wait can flush.
    for (let i = 0; i < 14; i += 1) {
      await act(async () => {
        setters.setThumbnailUris((prev) => ({ ...prev, [`p${i}`]: `file:///t/${i}.jpg` }));
      });
      await act(async () => { await sleep(100); });
    }
    expect(gridItemsSent.length).toBeGreaterThanOrEqual(2);
    expect(gridItemsSent.length).toBeLessThanOrEqual(3);
    await act(async () => { await sleep(GRID_FEED_DEBOUNCE_MS + 100); });
    const last = gridItemsSent[gridItemsSent.length - 1];
    expect(last[13].thumbnailUri).toBe('file:///t/13.jpg');
    await act(async () => { tree.unmount(); });
  });
});
