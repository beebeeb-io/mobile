/**
 * photo-listing-notice — the one line the Photos tab shows about its listing
 * when that listing is not simply whole and current (fix-all 2026-12-14, M2).
 *
 * The grid always shows the rows it has. This line says why there may be more
 * to come, or that the last load stopped early, and whether Retry is offered.
 * Pure, so the copy is testable without the screen.
 */
import type { MediaLibraryStatus } from './media-library';

export interface PhotoListingNotice {
  text: string;
  /** Offer a Retry action (the load stopped; nothing is running). */
  retry: boolean;
}

export function photoListingNotice(status: MediaLibraryStatus | null): PhotoListingNotice | null {
  if (!status) return null;
  const count = status.rows.toLocaleString();
  if (status.loading) {
    // A refresh of a listing that is already whole needs no line: the grid is complete as it is.
    if (status.complete) return null;
    return { text: status.rows > 0 ? `Loading your library… ${count} so far` : 'Loading your library…', retry: false };
  }
  if (!status.error) return null;
  if (!status.complete) {
    return {
      text: status.rows > 0 ? `Couldn't load your whole library. Showing ${count}.` : "Couldn't load your library.",
      retry: true,
    };
  }
  return { text: "Couldn't refresh your library. Showing what was loaded before.", retry: true };
}
