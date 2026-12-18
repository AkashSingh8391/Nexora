import { defineConfig } from 'vitest/config';
import path from 'path';

// §15.2: Vitest runs component/logic tests in a jsdom environment.
// Config is kept separate from vite.config.ts (which owns build + dev proxy);
// Vitest picks this up automatically.
export default defineConfig({
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src'),
      '@shared': path.resolve(__dirname, '../typescript-shared/src'),
    },
  },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}'],
    setupFiles: ['./src/test/setup.ts'],
    // The default 'threads' pool cannot start the runner on newer Node
    // (26): "Vitest failed to find the runner". Forks spawn a real child
    // process per worker and work reliably — keep the pool explicit.
    pool: 'forks',
  },
});
