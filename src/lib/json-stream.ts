/**
 * json-stream — read a JSON response body without ever building one string of
 * the whole body (task ir-17).
 *
 * Why: in Expo 57 the global fetch is Expo's native fetch; its `text()` and
 * `json()` hand the WHOLE body to JS as one native String. Hermes refuses a
 * string above 268,435,456 characters with a C++ exception inside
 * Promise.tryResolve that nothing can catch, and the app traps (TestFlight
 * build 259, ir-12 crash reports). GET /files/index of a ~200,000-file vault
 * is that size.
 *
 * Two readers live here:
 *   - `JsonRowStreamParser`: an incremental parser for a top-level object one
 *     of whose members is a (possibly huge) array of rows, e.g.
 *     `{ "hash": "…", "changed": true, "count": 3, "files": [ {…}, {…} ] }`.
 *     The array's elements are cut out one at a time and `JSON.parse`d on
 *     their own, so the longest string ever built is one row (or one decoded
 *     input slice). A row above `maxValueChars` is an error.
 *   - `Utf8SliceDecoder`: bytes to text in bounded slices; a multi-byte
 *     character split across two network chunks is carried to the next one.
 *
 * `readBoundedBodyText` / `readJsonRowsBody` adapt a fetch `Response` to them:
 * the body's stream reader when there is one, otherwise `arrayBuffer()` (tests,
 * an RN-fetch build) decoded in slices. Neither ever calls `text()` or `json()`.
 */

/** Largest single row (or other member value) the row parser accepts, in characters. */
export const MAX_JSON_ROW_CHARS = 1024 * 1024;
/** Bytes decoded into one string at a time. */
const DECODE_SLICE_BYTES = 64 * 1024;

export class JsonStreamError extends Error {
  constructor(
    public readonly code: 'row_too_large' | 'malformed' | 'truncated' | 'body_too_large',
    message: string,
  ) {
    super(message);
    this.name = 'JsonStreamError';
  }
}

// ---------------------------------------------------------------------------
// UTF-8
// ---------------------------------------------------------------------------

type TextDecoderLike = { decode: (input: Uint8Array) => string };

function makeDecoder(): TextDecoderLike | null {
  const Ctor = (globalThis as { TextDecoder?: new (label?: string) => TextDecoderLike }).TextDecoder;
  if (typeof Ctor !== 'function') return null;
  try {
    return new Ctor('utf-8');
  } catch {
    return null;
  }
}

/** Plain-JS UTF-8 decode of a slice that holds only whole characters. */
function decodeUtf8Manual(bytes: Uint8Array): string {
  const parts: string[] = [];
  let units: number[] = [];
  const flush = () => {
    if (units.length > 0) {
      parts.push(String.fromCharCode.apply(null, units));
      units = [];
    }
  };
  let i = 0;
  while (i < bytes.length) {
    const b0 = bytes[i];
    let cp: number;
    if (b0 < 0x80) {
      cp = b0;
      i += 1;
    } else if (b0 >= 0xc0 && b0 < 0xe0 && i + 1 < bytes.length) {
      cp = ((b0 & 0x1f) << 6) | (bytes[i + 1] & 0x3f);
      i += 2;
    } else if (b0 >= 0xe0 && b0 < 0xf0 && i + 2 < bytes.length) {
      cp = ((b0 & 0x0f) << 12) | ((bytes[i + 1] & 0x3f) << 6) | (bytes[i + 2] & 0x3f);
      i += 3;
    } else if (b0 >= 0xf0 && b0 < 0xf8 && i + 3 < bytes.length) {
      cp = ((b0 & 0x07) << 18) | ((bytes[i + 1] & 0x3f) << 12) | ((bytes[i + 2] & 0x3f) << 6) | (bytes[i + 3] & 0x3f);
      i += 4;
    } else {
      cp = 0xfffd;
      i += 1;
    }
    if (cp > 0xffff) {
      cp -= 0x10000;
      units.push(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
    } else {
      units.push(cp);
    }
    if (units.length >= 8192) flush();
  }
  flush();
  return parts.join('');
}

/** Length of the prefix of `bytes` that ends on a whole UTF-8 character. */
function completeUtf8Length(bytes: Uint8Array): number {
  const n = bytes.length;
  // Walk back over at most 3 continuation bytes to the last lead byte.
  for (let back = 1; back <= Math.min(4, n); back += 1) {
    const b = bytes[n - back];
    if ((b & 0xc0) === 0x80) continue; // continuation byte
    const need = b < 0x80 ? 1 : b >= 0xf0 ? 4 : b >= 0xe0 ? 3 : b >= 0xc0 ? 2 : 1;
    return back >= need ? n : n - back;
  }
  return n;
}

/**
 * Bytes to text, one bounded slice at a time. A character cut across two
 * `push` calls is held back and finished by the next one.
 */
export class Utf8SliceDecoder {
  private carry: Uint8Array | null = null;
  private readonly decoder = makeDecoder();

  constructor(private readonly sliceBytes: number = DECODE_SLICE_BYTES) {}

  /** Decode `bytes`, calling `onText` with strings of at most `sliceBytes` characters. */
  push(bytes: Uint8Array, onText: (text: string) => void): void {
    let input = bytes;
    if (this.carry) {
      const joined = new Uint8Array(this.carry.length + bytes.length);
      joined.set(this.carry, 0);
      joined.set(bytes, this.carry.length);
      input = joined;
      this.carry = null;
    }
    let offset = 0;
    while (offset < input.length) {
      const end = Math.min(input.length, offset + this.sliceBytes);
      let slice = input.subarray(offset, end);
      const whole = completeUtf8Length(slice);
      if (whole < slice.length) {
        if (end === input.length) {
          // The tail of the input: keep the unfinished character for later.
          this.carry = slice.slice(whole);
        }
        slice = slice.subarray(0, whole);
      }
      if (slice.length > 0) onText(this.decode(slice));
      offset += slice.length;
      if (this.carry) break;
      if (slice.length === 0) {
        // A lone unfinished character inside the input (not at its end):
        // decode it as is (it is malformed) so the loop advances.
        const bad = input.subarray(offset, Math.min(input.length, offset + 1));
        onText(this.decode(bad));
        offset += bad.length;
      }
    }
  }

  /** End of input: an unfinished character is malformed; decode what is left. */
  finish(onText: (text: string) => void): void {
    if (this.carry && this.carry.length > 0) onText(this.decode(this.carry));
    this.carry = null;
  }

  private decode(bytes: Uint8Array): string {
    if (this.decoder) return this.decoder.decode(bytes);
    return decodeUtf8Manual(bytes);
  }
}

// ---------------------------------------------------------------------------
// Row parser
// ---------------------------------------------------------------------------

// Parser states.
const S_ROOT_START = 0;
const S_KEY_OR_END = 1;
const S_KEY_AFTER_COMMA = 2;
const S_AFTER_KEY = 3;
const S_VALUE_START = 4;
const S_ARRAY_FIRST = 5;
const S_ARRAY_ELEMENT = 6;
const S_ARRAY_AFTER_ELEMENT = 7;
const S_AFTER_VALUE = 8;
const S_DONE = 9;

// What kind of value is being cut out.
const K_CONTAINER = 0;
const K_STRING = 1;
const K_PRIMITIVE = 2;

// What the cut-out value is for.
const T_KEY = 0;
const T_FIELD = 1;
const T_ROW = 2;

function isWhitespace(c: number): boolean {
  return c === 0x20 || c === 0x0a || c === 0x0d || c === 0x09;
}

export interface JsonRowStreamOptions {
  /** The top-level member whose array elements are streamed as rows. */
  arrayKey: string;
  /** Called once per element of `arrayKey`, in order. */
  onRow: (row: unknown) => void;
  /** Largest row / member value accepted, in characters. */
  maxValueChars?: number;
  /**
   * Called once, when the row array opens, with the members that came before
   * it. Throw from it to refuse the body before a single row is read (the
   * caller then cancels the response).
   */
  onArrayStart?: (fieldsSoFar: Record<string, unknown>) => void;
  /**
   * Hand each row to `onRow` as its JSON text instead of a parsed value (the
   * caller passes it on, e.g. into SQLite, and never needs the object).
   */
  rawRows?: boolean;
}

export interface JsonRowStreamResult {
  /** Every top-level member except a streamed `arrayKey` array. */
  fields: Record<string, unknown>;
  /** True when `arrayKey` held an array (its rows went to `onRow`). */
  sawArray: boolean;
  rowCount: number;
}

/**
 * Incremental parser for `{ …, "<arrayKey>": [row, row, …], … }`. Feed it text
 * (`pushText`) or bytes (`pushBytes`) in any slices, then `finish()`.
 */
export class JsonRowStreamParser {
  private state: number = S_ROOT_START;
  private readonly maxValueChars: number;
  private readonly fields: Record<string, unknown> = {};
  private currentKey: string | null = null;
  private sawArray = false;
  private rowCount = 0;
  private longest = 0;
  private readonly decoder = new Utf8SliceDecoder();

  // The value being cut out (a key, a member value or a row).
  private capturing = false;
  private target: number = T_FIELD;
  private rawKind: number = K_PRIMITIVE;
  private rawDepth = 0;
  private rawInString = false;
  private rawEscape = false;
  private pieces: string[] = [];
  private piecesChars = 0;

  // Next backslash at or after the scan position in the current text, or -1.
  private backslashAt = -1;

  constructor(private readonly options: JsonRowStreamOptions) {
    this.maxValueChars = options.maxValueChars ?? MAX_JSON_ROW_CHARS;
  }

  /** The longest string this parser built (decoded slice or cut-out value). */
  get longestStringBuilt(): number {
    return this.longest;
  }

  /**
   * True once the root object has closed: the document is whole, whatever
   * happens to the connection afterwards.
   */
  get isComplete(): boolean {
    return this.state === S_DONE && !this.capturing;
  }

  /** Rows handed to `onRow` so far. */
  get rowsSoFar(): number {
    return this.rowCount;
  }

  pushBytes(bytes: Uint8Array): void {
    this.decoder.push(bytes, (text) => this.pushText(text));
  }

  pushText(text: string): void {
    this.note(text.length);
    const n = text.length;
    this.backslashAt = text.indexOf('\\');
    let i = 0;
    let segmentStart = this.capturing ? 0 : -1;
    while (i < n) {
      if (this.capturing) {
        if (segmentStart < 0) segmentStart = i;
        const end = this.scanValue(text, i);
        if (end < 0) {
          this.appendPiece(text.substring(segmentStart, n));
          return;
        }
        this.appendPiece(text.substring(segmentStart, end));
        segmentStart = -1;
        this.completeValue();
        i = end;
        continue;
      }
      const c = text.charCodeAt(i);
      if (isWhitespace(c)) {
        i += 1;
        continue;
      }
      i = this.structural(c, i);
      if (this.capturing) segmentStart = i;
    }
  }

  finish(): JsonRowStreamResult {
    this.decoder.finish((text) => this.pushText(text));
    if (this.capturing && this.rawKind === K_PRIMITIVE) {
      // A primitive at the very end has no terminator; it cannot be a
      // complete document (the root object is still open) but finish the
      // value so the error below names the real problem.
      this.completeValue();
    }
    if (this.state !== S_DONE) {
      throw new JsonStreamError('truncated', 'The server response ended before it was complete.');
    }
    return { fields: this.fields, sawArray: this.sawArray, rowCount: this.rowCount };
  }

  private note(length: number): void {
    if (length > this.longest) this.longest = length;
  }

  private malformed(): never {
    throw new JsonStreamError('malformed', 'The server response is not valid JSON.');
  }

  /** Handle one non-whitespace character outside any value. Returns the next index. */
  private structural(c: number, i: number): number {
    switch (this.state) {
      case S_ROOT_START:
        if (c !== 0x7b /* { */) this.malformed();
        this.state = S_KEY_OR_END;
        return i + 1;
      case S_KEY_OR_END:
      case S_KEY_AFTER_COMMA:
        if (c === 0x7d /* } */ && this.state === S_KEY_OR_END) {
          this.state = S_DONE;
          return i + 1;
        }
        if (c !== 0x22 /* " */) this.malformed();
        this.beginValue(T_KEY, c);
        return i + 1;
      case S_AFTER_KEY:
        if (c !== 0x3a /* : */) this.malformed();
        this.state = S_VALUE_START;
        return i + 1;
      case S_VALUE_START:
        if (c === 0x5b /* [ */ && this.currentKey === this.options.arrayKey) {
          this.sawArray = true;
          this.state = S_ARRAY_FIRST;
          this.options.onArrayStart?.(this.fields);
          return i + 1;
        }
        this.beginValue(T_FIELD, c);
        return this.rawKind === K_PRIMITIVE ? i : i + 1;
      case S_ARRAY_FIRST:
      case S_ARRAY_ELEMENT:
        if (c === 0x5d /* ] */ && this.state === S_ARRAY_FIRST) {
          this.state = S_AFTER_VALUE;
          return i + 1;
        }
        if (c === 0x5d || c === 0x2c) this.malformed();
        this.beginValue(T_ROW, c);
        return this.rawKind === K_PRIMITIVE ? i : i + 1;
      case S_ARRAY_AFTER_ELEMENT:
        if (c === 0x2c /* , */) {
          this.state = S_ARRAY_ELEMENT;
          return i + 1;
        }
        if (c === 0x5d /* ] */) {
          this.state = S_AFTER_VALUE;
          return i + 1;
        }
        return this.malformed();
      case S_AFTER_VALUE:
        if (c === 0x2c) {
          this.state = S_KEY_AFTER_COMMA;
          return i + 1;
        }
        if (c === 0x7d) {
          this.state = S_DONE;
          return i + 1;
        }
        return this.malformed();
      case S_DONE:
      default:
        return this.malformed();
    }
  }

  /** Start cutting out a value whose first character is `c` (already consumed unless primitive). */
  private beginValue(target: number, c: number): void {
    this.capturing = true;
    this.target = target;
    this.pieces = [];
    this.piecesChars = 0;
    this.rawEscape = false;
    if (c === 0x7b || c === 0x5b) {
      this.rawKind = K_CONTAINER;
      this.rawDepth = 1;
      this.rawInString = false;
      this.pieces.push(c === 0x7b ? '{' : '[');
      this.piecesChars = 1;
    } else if (c === 0x22) {
      this.rawKind = K_STRING;
      this.rawDepth = 0;
      this.rawInString = true;
      this.pieces.push('"');
      this.piecesChars = 1;
    } else if (c === 0x7d || c === 0x5d || c === 0x2c || c === 0x3a) {
      this.malformed();
    } else {
      this.rawKind = K_PRIMITIVE;
      this.rawDepth = 0;
      this.rawInString = false;
    }
  }

  private appendPiece(piece: string): void {
    if (piece.length === 0) return;
    this.piecesChars += piece.length;
    if (this.piecesChars > this.maxValueChars) {
      throw new JsonStreamError('row_too_large', 'One entry of the server response is too large.');
    }
    this.pieces.push(piece);
  }

  /**
   * Scan the value being cut out from `i`. Returns the index just past its
   * end, or -1 when `text` ran out first.
   */
  private scanValue(text: string, i: number): number {
    const n = text.length;
    if (this.rawKind === K_PRIMITIVE) {
      for (; i < n; i += 1) {
        const c = text.charCodeAt(i);
        if (c === 0x2c || c === 0x7d || c === 0x5d || isWhitespace(c)) return i;
      }
      return -1;
    }
    while (i < n) {
      if (this.rawInString) {
        if (this.rawEscape) {
          this.rawEscape = false;
          i += 1;
          continue;
        }
        const quote = text.indexOf('"', i);
        if (this.backslashAt !== -1 && this.backslashAt < i) this.backslashAt = text.indexOf('\\', i);
        const bs = this.backslashAt;
        if (bs !== -1 && (quote === -1 || bs < quote)) {
          this.rawEscape = true;
          i = bs + 1;
          continue;
        }
        if (quote === -1) return -1;
        i = quote + 1;
        this.rawInString = false;
        if (this.rawKind === K_STRING) return i;
        continue;
      }
      const c = text.charCodeAt(i);
      i += 1;
      if (c === 0x22) {
        this.rawInString = true;
      } else if (c === 0x7b || c === 0x5b) {
        this.rawDepth += 1;
      } else if (c === 0x7d || c === 0x5d) {
        this.rawDepth -= 1;
        if (this.rawDepth === 0) return i;
      }
    }
    return -1;
  }

  private completeValue(): void {
    this.capturing = false;
    const raw = this.pieces.length === 1 ? this.pieces[0] : this.pieces.join('');
    this.pieces = [];
    this.piecesChars = 0;
    this.note(raw.length);
    if (this.target === T_ROW && this.options.rawRows) {
      // The row's text goes on as it is; whoever stores it parses it.
      this.rowCount += 1;
      this.options.onRow(raw);
      this.state = S_ARRAY_AFTER_ELEMENT;
      return;
    }
    let value: unknown;
    try {
      value = JSON.parse(raw);
    } catch {
      this.malformed();
    }
    switch (this.target) {
      case T_KEY:
        this.currentKey = value as string;
        this.state = S_AFTER_KEY;
        return;
      case T_FIELD:
        if (this.currentKey !== null) this.fields[this.currentKey] = value;
        this.state = S_AFTER_VALUE;
        return;
      case T_ROW:
        this.rowCount += 1;
        this.options.onRow(value);
        this.state = S_ARRAY_AFTER_ELEMENT;
        return;
    }
  }
}

// ---------------------------------------------------------------------------
// Response adapters
// ---------------------------------------------------------------------------

type ByteReader = {
  read: () => Promise<{ done: boolean; value?: Uint8Array }>;
  cancel: (reason?: unknown) => Promise<void>;
};

function streamReader(response: Response): ByteReader | null {
  try {
    const body = response.body as unknown as { getReader?: () => ByteReader } | null;
    if (body && typeof body.getReader === 'function') return body.getReader();
  } catch {
    // An implementation without a readable body stream.
  }
  return null;
}

function toBytes(value: unknown): Uint8Array {
  if (value instanceof Uint8Array) return value;
  if (ArrayBuffer.isView(value)) return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
  if (value instanceof ArrayBuffer) return new Uint8Array(value);
  if (typeof value === 'string') {
    // Some polyfills hand strings; encode the (bounded) chunk.
    return new TextEncoder().encode(value);
  }
  return new Uint8Array(0);
}

function cancelQuietly(reader: ByteReader | null, response: Response): void {
  try {
    if (reader) {
      void reader.cancel().catch(() => {});
      return;
    }
    void response.body?.cancel().catch(() => {});
  } catch {
    // Not every body can be cancelled.
  }
}

/**
 * Feed every byte of the body to `onBytes`, via the stream reader when there is
 * one, otherwise `arrayBuffer()` in slices. `maxBytes` (optional) refuses a
 * body above it early (Content-Length) or as soon as the count passes it.
 * `register` receives a canceller for the caller's deadline.
 */
export async function forEachBodyChunk(
  response: Response,
  onBytes: (bytes: Uint8Array) => void,
  options: {
    maxBytes?: number;
    register?: (cancel: () => void) => void;
    /** Awaited after each chunk: the reader does not ask for the next one until it settles. */
    afterChunk?: () => Promise<void> | void;
  } = {},
): Promise<number> {
  const { maxBytes } = options;
  const tooLarge = () => new JsonStreamError('body_too_large', 'The server response is too large.');
  if (maxBytes !== undefined) {
    const declared = Number(response.headers?.get?.('content-length') ?? NaN);
    if (Number.isFinite(declared) && declared > maxBytes) {
      cancelQuietly(streamReader(response), response);
      throw tooLarge();
    }
  }
  const reader = streamReader(response);
  options.register?.(() => cancelQuietly(reader, response));
  let total = 0;
  if (reader) {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      const bytes = toBytes(value);
      total += bytes.length;
      if (maxBytes !== undefined && total > maxBytes) {
        cancelQuietly(reader, response);
        throw tooLarge();
      }
      if (bytes.length > 0) {
        try {
          onBytes(bytes);
          if (options.afterChunk) await options.afterChunk();
        } catch (error) {
          // The consumer refused the body (malformed, too large, not wanted):
          // stop the download instead of leaving it to run on unread.
          cancelQuietly(reader, response);
          throw error;
        }
      }
    }
    return total;
  }
  const buffer = new Uint8Array(await response.arrayBuffer());
  if (maxBytes !== undefined && buffer.length > maxBytes) throw tooLarge();
  for (let offset = 0; offset < buffer.length; offset += DECODE_SLICE_BYTES) {
    onBytes(buffer.subarray(offset, Math.min(buffer.length, offset + DECODE_SLICE_BYTES)));
    if (options.afterChunk) await options.afterChunk();
  }
  return buffer.length;
}

/**
 * The whole body as text, refused above `maxBytes`. The result is one string,
 * so `maxBytes` must stay far below the Hermes string limit.
 */
export async function readBoundedBodyText(
  response: Response,
  maxBytes: number,
  register?: (cancel: () => void) => void,
): Promise<string> {
  const decoder = new Utf8SliceDecoder();
  const parts: string[] = [];
  const onText = (text: string) => {
    parts.push(text);
  };
  await forEachBodyChunk(response, (bytes) => decoder.push(bytes, onText), { maxBytes, register });
  decoder.finish(onText);
  return parts.join('');
}

/**
 * Parse a `{ …, "<arrayKey>": [rows] }` body row by row. Returns the
 * top-level object with `arrayKey` set to the rows (when it was an array).
 */
export async function readJsonRowsBody<T>(
  response: Response,
  arrayKey: string,
  register?: (cancel: () => void) => void,
  /** Throw from it to refuse the body before its rows (see `onArrayStart`). */
  onArrayStart?: (fieldsSoFar: Record<string, unknown>) => void,
): Promise<T> {
  const rows: unknown[] = [];
  const parser = new JsonRowStreamParser({ arrayKey, onRow: (row) => rows.push(row), onArrayStart });
  await readToDocumentEnd(response, parser, { register });
  const { fields, sawArray } = parser.finish();
  return (sawArray ? { ...fields, [arrayKey]: rows } : fields) as T;
}

/**
 * Feed the body to `parser`. A connection that breaks AFTER the document's
 * closing brace lost nothing: that read error is dropped. (Production,
 * 2026-12-14: the server ended every streamed list without the transfer's
 * terminator, so the client had the whole list and still threw it away.)
 */
async function readToDocumentEnd(
  response: Response,
  parser: JsonRowStreamParser,
  options: { register?: (cancel: () => void) => void; afterChunk?: () => Promise<void> | void },
): Promise<void> {
  try {
    await forEachBodyChunk(response, (bytes) => parser.pushBytes(bytes), options);
  } catch (error) {
    if (error instanceof JsonStreamError || !parser.isComplete) throw error;
  }
}

export interface JsonRowBatchesResult {
  /** Every top-level member except the streamed array. */
  fields: Record<string, unknown>;
  /** True when `arrayKey` held an array. */
  sawArray: boolean;
  /** Rows handed to `onBatch` in total. */
  rows: number;
}

/**
 * Parse a `{ …, "<arrayKey>": [rows] }` body and hand the rows on in batches,
 * as JSON array TEXT, while the body is still arriving. Nothing is
 * accumulated: memory is one batch. `onBatch` is awaited before more of the
 * body is read. Batches already handed on stay handed on when the body then
 * fails; the rejection carries how far it got (`rowsDelivered`).
 */
export async function readJsonRowBatches(
  response: Response,
  arrayKey: string,
  onBatch: (rowsJson: string, count: number) => Promise<void> | void,
  options: { batchRows?: number; register?: (cancel: () => void) => void } = {},
): Promise<JsonRowBatchesResult> {
  const batchRows = Math.max(1, options.batchRows ?? 1_000);
  let pending: string[] = [];
  let delivered = 0;
  const parser = new JsonRowStreamParser({
    arrayKey,
    rawRows: true,
    onRow: (row) => {
      pending.push(row as string);
    },
  });
  const flush = async (all: boolean) => {
    while (pending.length >= batchRows || (all && pending.length > 0)) {
      const batch = pending.splice(0, batchRows);
      await onBatch(`[${batch.join(',')}]`, batch.length);
      delivered += batch.length;
    }
  };
  try {
    await readToDocumentEnd(response, parser, { register: options.register, afterChunk: () => flush(false) });
    const { fields, sawArray } = parser.finish();
    await flush(true);
    return { fields, sawArray, rows: delivered };
  } catch (error) {
    // Whole rows that arrived before the failure are still good rows.
    await flush(true).catch(() => {});
    if (error && typeof error === 'object') (error as { rowsDelivered?: number }).rowsDelivered = delivered;
    throw error;
  }
}
