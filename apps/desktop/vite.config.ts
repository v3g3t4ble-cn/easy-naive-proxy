import { defineConfig } from 'vite'

export default defineConfig({
  build: {
    target: ['es2022', 'safari16'],
    // The bundle is loaded from the application itself, without network I/O.
    chunkSizeWarningLimit: 1000,
    rolldownOptions: {
      onwarn(warning, warn) {
        // This is a client-only webview with no React Server Components.
        if (warning.code === 'MODULE_LEVEL_DIRECTIVE' && warning.message.includes('use client')) return
        warn(warning)
      },
    },
  },
})
