import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'path';

export default defineConfig(({ mode }) => {
  // Read .env (and .env.local) so proxy ports come from the web env file,
  // not only the shell. `''` prefix loads ALL keys, not just VITE_*.
  // Real environment variables still take precedence (loadEnv preserves them).
  const env = loadEnv(mode, process.cwd(), '');

  const identityPort = env.NEXORA_IDENTITY_PORT || 8081;
  const corePort = env.NEXORA_CORE_PORT || 8080;
  // Sprint 4 (D-003): the staff review/correction/filing facade now lives on
  // capture-service. CAPTURE_WEB_PORT mirrors capture-service's
  // server.port default (8085); override in clients/web/.env if needed.
  const capturePort = env.CAPTURE_WEB_PORT || 8085;
  // Sprint 5: the staff connectors + F5 bulk-import facade lives on
  // connector-service. CONNECTOR_WEB_PORT mirrors connector-service's
  // server.port default (8086); override in clients/web/.env if needed.
  const connectorPort = env.CONNECTOR_WEB_PORT || 8086;

  return {
  plugins: [react()],
  resolve: {
    alias: {
      // import.meta.dirname (not __dirname): Vite 8's native config loader
      // (becoming the default) doesn't define __dirname for ESM configs.
      '@': path.resolve(import.meta.dirname, './src'),
      '@shared': path.resolve(import.meta.dirname, '../typescript-shared/src'),
    },
  },
  server: {
    proxy: {
      // Vite matches keys in order — most specific first.
      // Auth routes live on identity-service; the rest on core-app.
      // (Production: an API gateway owns this split, mirroring the same two targets.)
      // Ports come from clients/web/.env (NEXORA_IDENTITY_PORT / NEXORA_CORE_PORT).
      '/api/v1/auth': {
        target: `http://localhost:${identityPort}`,
        changeOrigin: true,
      },
      // Device review / auto-lock live on identity-service (not core-app).
      '/api/v1/devices': {
        target: `http://localhost:${identityPort}`,
        changeOrigin: true,
      },
      // Sprint 5: the connectors + F5 bulk-import sub-prefixes live on
      // connector-service's REST facade (a more specific split of the
      // shared /api/v1/staff prefix — MUST sit before the capture rule so
      // /api/v1/staff/connectors/… and /api/v1/staff/bulk-imports/… are
      // never served by the wrong service).
      '/api/v1/staff/connectors': {
        target: `http://localhost:${connectorPort}`,
        changeOrigin: true,
      },
      '/api/v1/staff/bulk-imports': {
        target: `http://localhost:${connectorPort}`,
        changeOrigin: true,
      },
      // Staff review-queue / correction / approval / filing (Sprint 4 D-003)
      // live on capture-service's REST facade, not core-app.
      '/api/v1/staff': {
        target: `http://localhost:${capturePort}`,
        changeOrigin: true,
      },
      '/api': {
        target: `http://localhost:${corePort}`,
        changeOrigin: true,
      },
    },
  },
  };
});
