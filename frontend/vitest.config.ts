import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  test: {
    environment: 'happy-dom',
    include: [
      'src/**/__tests__/**/*.test.ts',
      'src/**/*.test.ts',
      'tests/unit/**/*.test.ts',
    ],
    exclude: ['node_modules/**', 'dist/**', 'tests/e2e/**', '.test-tools/**'],
    css: false,
    restoreMocks: true,
    clearMocks: true,
    testTimeout: 10000,
  },
})
