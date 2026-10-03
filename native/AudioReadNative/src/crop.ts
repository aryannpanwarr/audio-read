/**
 * The part of every PDF page that is read: fractions cut from each edge, saved
 * per book. Native code skips text outside it (DocumentModule, PageCrop.kt).
 */
export type PageCrop = {top: number; bottom: number; left: number; right: number};

export const NO_CROP: PageCrop = {top: 0, bottom: 0, left: 0, right: 0};

/** Matches PageCrop.kt: at most 45% from any edge. */
export const MAX_EDGE = 0.45;

export function cropOf(book: {
  cropTop?: number;
  cropBottom?: number;
  cropLeft?: number;
  cropRight?: number;
}): PageCrop {
  return {
    top: book.cropTop ?? 0,
    bottom: book.cropBottom ?? 0,
    left: book.cropLeft ?? 0,
    right: book.cropRight ?? 0,
  };
}

export const isCropped = (c: PageCrop) => c.top > 0 || c.bottom > 0 || c.left > 0 || c.right > 0;

export function describeCrop(c: PageCrop): string {
  if (!isCropped(c)) return 'Reading the whole page';
  const parts = (
    [
      ['top', c.top],
      ['bottom', c.bottom],
      ['left', c.left],
      ['right', c.right],
    ] as const
  )
    .filter(([, v]) => v > 0)
    .map(([edge, v]) => `${edge} ${Math.round(v * 100)}%`);
  return `Skipping ${parts.join(', ')}`;
}
