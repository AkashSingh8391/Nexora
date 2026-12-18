// Vitest setup (loaded via setupFiles in vitest.config.ts).
// jest-dom matchers (toBeVisible, toHaveAttribute, ...) for component tests.
import '@testing-library/jest-dom/vitest';

// Vitest's jsdom environment does not always hoist `localStorage` to
// globalThis, but the zustand persist middleware (`createJSONStorage(() =>
// localStorage)`) reads it on every state change. Provide an in-memory
// fallback so store tests run without a real browser.
import { webcrypto } from 'node:crypto';

if (typeof globalThis.localStorage === 'undefined') {
  const store = new Map<string, string>();
  const fallback: Storage = {
    getItem: (k) => (store.has(k) ? (store.get(k) as string) : null),
    setItem: (k, v) => {
      store.set(k, String(v));
    },
    removeItem: (k) => {
      store.delete(k);
    },
    clear: () => {
      store.clear();
    },
    key: (i) => [...store.keys()][i] ?? null,
    get length() {
      return store.size;
    },
  };
  try {
    (globalThis as unknown as { localStorage: Storage }).localStorage = fallback;
  } catch {
    // Node (>= 22) declares `localStorage` as a getter-only global when
    // `--localstorage-file` is absent: the assignment throws
    // "Cannot redefine property". The descriptor is configurable, so
    // redefining it as a data property is the legal alternative.
    try {
      Object.defineProperty(globalThis, 'localStorage', { value: fallback, configurable: true, writable: true });
    } catch {
      // Not redefinable at all — the node-environment suites
      // (e.g. connector.live.test.ts) don't exercise zustand persist
      // writes, so a read-only-undefined global is acceptable there.
    }
  }
}

// The vitest jsdom environment (Node vmThreads pool) exposes a `crypto`
// global WITHOUT `subtle` — the upload-batch SHA-256 pre-check
// (`crypto.subtle.digest`) crashes with "Cannot read properties of
// undefined (reading 'digest')". Install Node's WebCrypto so the real
// digest path is exercised.
if (typeof globalThis.crypto !== 'undefined' && !globalThis.crypto.subtle) {
  try {
    Object.defineProperty(globalThis, 'crypto', { value: webcrypto, configurable: true, writable: true });
  } catch {
    // crypto is not redefinable in some environments — only affects the
    // SHA-256 pre-check, which degrades to the backend's content gate.
  }
}
