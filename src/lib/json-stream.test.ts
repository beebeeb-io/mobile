// @ts-nocheck
/**
 * Task ir-17 proof (a): the row parser never builds a string bigger than one
 * row, however the body is cut, and gives the rows JSON.parse would.
 */
import { describe, expect, test } from 'bun:test';
import { JsonRowStreamParser, JsonStreamError, MAX_JSON_ROW_CHARS, Utf8SliceDecoder } from './json-stream';

const SLICE = 64 * 1024;

/** A deterministic row with escapes and multi-byte characters in its strings. */
function row(i: number) {
  return {
    id: `00000000-0000-4000-8000-${String(i).padStart(12, '0')}`,
    name_encrypted: `né漢😀 "q" \\ / \n\t${i}`,
    size_bytes: i * 7,
    is_folder: i % 50 === 0,
    chunk_count: i % 9,
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-02T00:00:00.000Z',
    parent_id: i % 3 === 0 ? null : `p-${i % 1000}`,
    is_media: i % 2 === 0,
    storage_location: { country: 'Deutschland ü', country_code: 'DE' },
  };
}

const encoder = new TextEncoder();

/** The body as a sequence of byte chunks, built without one big string. */
function* bodyChunks(count: number, chunkRows = 2_000): Generator<Uint8Array> {
  yield encoder.encode(`{"hash":"h-\\u00e9-${count}","changed":true,"count":${count},"files":[`);
  for (let start = 0; start < count; start += chunkRows) {
    const parts: string[] = [];
    for (let i = start; i < Math.min(count, start + chunkRows); i += 1) {
      // Some rows with \u escapes as the server may send them.
      const json = JSON.stringify(row(i));
      parts.push(i % 7 === 0 ? json.replace(/é/g, '\\u00e9') : json);
    }
    yield encoder.encode((start === 0 ? '' : ',') + parts.join(',\n '));
  }
  yield encoder.encode('],"next_cursor":null}');
}

/** Re-cut a chunk sequence into exact `size`-byte slices. */
function* reslice(chunks: Iterable<Uint8Array>, size: number): Generator<Uint8Array> {
  let pending = new Uint8Array(size);
  let fill = 0;
  for (const chunk of chunks) {
    let offset = 0;
    while (offset < chunk.length) {
      const take = Math.min(size - fill, chunk.length - offset);
      pending.set(chunk.subarray(offset, offset + take), fill);
      fill += take;
      offset += take;
      if (fill === size) {
        yield pending;
        pending = new Uint8Array(size);
        fill = 0;
      }
    }
  }
  if (fill > 0) yield pending.subarray(0, fill);
}

function concat(chunks: Iterable<Uint8Array>): Uint8Array {
  const list = [...chunks];
  const out = new Uint8Array(list.reduce((n, c) => n + c.length, 0));
  let offset = 0;
  for (const c of list) {
    out.set(c, offset);
    offset += c.length;
  }
  return out;
}

function parseSlices(slices: Iterable<Uint8Array>, maxValueChars?: number) {
  const rows: unknown[] = [];
  const parser = new JsonRowStreamParser({ arrayKey: 'files', onRow: (r) => rows.push(r), maxValueChars });
  for (const slice of slices) parser.pushBytes(slice);
  const result = parser.finish();
  return { rows, result, longest: parser.longestStringBuilt };
}

describe('JsonRowStreamParser (task ir-17)', () => {
  test('a small sample gives exactly what JSON.parse gives, for slices cut at every byte', () => {
    const bytes = concat(bodyChunks(40, 7));
    const expected = JSON.parse(new TextDecoder().decode(bytes));
    for (const size of [1, 2, 3, 5, 7, 13, 64, 1000]) {
      const { rows, result } = parseSlices(reslice([bytes], size));
      expect({ ...result.fields, files: rows }).toEqual(expected);
      expect(result.sawArray).toBe(true);
    }
  });

  test('500,000 rows in 64 KB slices: every row as generated, longest string at most 1 MB', () => {
    const count = 500_000;
    // JSON.parse on a small sample of the same generator agrees with row().
    const sample = JSON.parse(new TextDecoder().decode(concat(bodyChunks(30, 4))));
    expect(sample.files).toEqual(Array.from({ length: 30 }, (_, i) => row(i)));

    let seen = 0;
    let mismatches = 0;
    const parser = new JsonRowStreamParser({
      arrayKey: 'files',
      onRow: (r) => {
        // Compare every row without holding 500,000 expected objects.
        const expected = row(seen);
        const got = r as ReturnType<typeof row>;
        if (
          got.id !== expected.id ||
          got.name_encrypted !== expected.name_encrypted ||
          got.size_bytes !== expected.size_bytes ||
          got.parent_id !== expected.parent_id ||
          got.storage_location.country !== expected.storage_location.country
        ) {
          mismatches += 1;
        }
        seen += 1;
      },
    });
    let slices = 0;
    for (const slice of reslice(bodyChunks(count), SLICE)) {
      expect(slice.length).toBeLessThanOrEqual(SLICE);
      parser.pushBytes(slice);
      slices += 1;
    }
    const result = parser.finish();
    expect(slices).toBeGreaterThan(1000);
    expect(seen).toBe(count);
    expect(result.rowCount).toBe(count);
    expect(mismatches).toBe(0);
    expect(result.fields).toEqual({ hash: `h-é-${count}`, changed: true, count, next_cursor: null });
    expect(parser.longestStringBuilt).toBeLessThanOrEqual(MAX_JSON_ROW_CHARS);
  }, 120_000);

  test('a row above 1 MB is an error, not a string', () => {
    const big = `{"changed":true,"files":[{"id":"${'x'.repeat(MAX_JSON_ROW_CHARS)}"}]}`;
    let caught: unknown = null;
    const parser = new JsonRowStreamParser({ arrayKey: 'files', onRow: () => {} });
    try {
      for (const slice of reslice([encoder.encode(big)], SLICE)) parser.pushBytes(slice);
      parser.finish();
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(JsonStreamError);
    expect((caught as JsonStreamError).code).toBe('row_too_large');
    expect(parser.longestStringBuilt).toBeLessThanOrEqual(MAX_JSON_ROW_CHARS);
  });

  test('changed:false with no files, an empty array, and a null array', () => {
    expect(parseSlices([encoder.encode('{"hash":"h","changed":false,"count":0}')]).result).toEqual({
      fields: { hash: 'h', changed: false, count: 0 },
      sawArray: false,
      rowCount: 0,
    });
    const empty = parseSlices([encoder.encode(' { "files" : [ ] , "n" : -1.5e3 } ')]);
    expect(empty.result.sawArray).toBe(true);
    expect(empty.rows).toEqual([]);
    expect(empty.result.fields).toEqual({ n: -1500 });
    expect(parseSlices([encoder.encode('{"files":null}')]).result.fields).toEqual({ files: null });
  });

  test('a truncated or malformed body throws', () => {
    expect(() => parseSlices([encoder.encode('{"files":[{"id":"a"},')])).toThrow(JsonStreamError);
    expect(() => parseSlices([encoder.encode('[1,2]')])).toThrow(JsonStreamError);
    expect(() => parseSlices([encoder.encode('{"files":[{"id":}]}')])).toThrow(JsonStreamError);
    expect(() => parseSlices([encoder.encode('{"a":1}x')])).toThrow(JsonStreamError);
  });
});

describe('Utf8SliceDecoder', () => {
  test('multi-byte characters cut across pushes decode intact', () => {
    const text = 'aé漢😀z'.repeat(50);
    const bytes = encoder.encode(text);
    for (const size of [1, 2, 3, 4, 5]) {
      const decoder = new Utf8SliceDecoder(size + 3);
      const out: string[] = [];
      for (const slice of reslice([bytes], size)) decoder.push(slice, (t) => out.push(t));
      decoder.finish((t) => out.push(t));
      expect(out.join('')).toBe(text);
    }
  });
});
