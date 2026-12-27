// The cart lives in the browser only: it holds no seat and never submits by itself.

export function cartStorageKey(subject: string, termId: string): string {
  return `unieee:enrollment-cart:${subject}:${termId}`;
}

export function readCart(key: string): number[] {
  try {
    return JSON.parse(localStorage.getItem(key) ?? '[]') as number[];
  } catch {
    return [];
  }
}

export function writeCart(key: string, sectionIds: number[]): void {
  try {
    localStorage.setItem(key, JSON.stringify(sectionIds));
  } catch {
    // Storage blocked or full: the cart then lasts only until the page is left.
  }
}
