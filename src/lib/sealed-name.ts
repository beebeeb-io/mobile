/**
 * The file's sealed name from the server: the record that carries the chunk-format pin a v2 file's
 * content decrypts under. Undefined when offline or on any failure (callers then read v1 only).
 * api is loaded on demand so the offline paths do not depend on it at import time.
 */
export async function fetchSealedName(fileId: string): Promise<string | undefined> {
  try {
    const { getFile } = await import('./api');
    return (await getFile(fileId)).name_encrypted;
  } catch {
    return undefined;
  }
}
