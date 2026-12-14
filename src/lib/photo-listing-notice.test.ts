// @ts-nocheck
import { describe, expect, test } from 'bun:test';

import { photoListingNotice } from './photo-listing-notice';

const status = (over = {}) => ({ rows: 0, complete: false, loading: false, error: null, ...over });

describe('photoListingNotice', () => {
  test('no mirror, or a whole and current listing: no line', () => {
    expect(photoListingNotice(null)).toBeNull();
    expect(photoListingNotice(status({ rows: 40_533, complete: true }))).toBeNull();
    expect(photoListingNotice(status({ rows: 0, complete: true }))).toBeNull();
  });

  test('the first load says how far it is, with no Retry', () => {
    expect(photoListingNotice(status({ loading: true }))).toEqual({ text: 'Loading your library…', retry: false });
    expect(photoListingNotice(status({ loading: true, rows: 12_000 }))).toEqual({
      text: `Loading your library… ${(12_000).toLocaleString()} so far`,
      retry: false,
    });
  });

  test('refreshing a whole listing shows nothing', () => {
    expect(photoListingNotice(status({ loading: true, complete: true, rows: 5 }))).toBeNull();
  });

  test('a load that stopped early names what is shown and offers Retry', () => {
    const err = new Error('The network connection was lost.');
    expect(photoListingNotice(status({ error: err, rows: 2_000 }))).toEqual({
      text: `Couldn't load your whole library. Showing ${(2_000).toLocaleString()}.`,
      retry: true,
    });
    expect(photoListingNotice(status({ error: err }))).toEqual({ text: "Couldn't load your library.", retry: true });
    // The transport's own words never appear.
    expect(photoListingNotice(status({ error: err, rows: 1 }))?.text).not.toContain('network connection');
  });

  test('a refresh that failed keeps the old listing and says so', () => {
    expect(photoListingNotice(status({ error: new Error('x'), complete: true, rows: 9 }))).toEqual({
      text: "Couldn't refresh your library. Showing what was loaded before.",
      retry: true,
    });
  });
});
