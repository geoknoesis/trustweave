import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import react from '@vitejs/plugin-react'
import { build, defineConfig, type Plugin } from 'vite'

const rootDir = fileURLToPath(new URL('.', import.meta.url))

/**
 * Bundles `src/content/contentScript.ts` into a completely self-contained IIFE
 * (`dist/content.js`) with zero top-level ES `import` statements, as required for
 * Chrome Manifest V3 classic content / `chrome.scripting.executeScript` injection.
 */
function buildContentScriptIife(): Plugin {
  let running = false
  return {
    name: 'trustweave-build-content-script-iife',
    apply: 'build',
    async closeBundle() {
      if (running) return
      running = true
      try {
        await build({
          configFile: false,
          publicDir: false,
          logLevel: 'warn',
          build: {
            outDir: resolve(rootDir, 'dist'),
            emptyOutDir: false,
            sourcemap: false,
            minify: true,
            rollupOptions: {
              input: resolve(rootDir, 'src/content/contentScript.ts'),
              output: {
                format: 'iife',
                entryFileNames: 'content.js',
                footer: 'globalThis.__trustweaveLastScan;',
              },
            },
          },
        })
      } finally {
        running = false
      }
    },
  }
}

export default defineConfig({
  base: './',
  publicDir: 'public',
  plugins: [react(), buildContentScriptIife()],
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    sourcemap: false,
    target: 'es2022',
    rollupOptions: {
      input: {
        popup: resolve(rootDir, 'popup.html'),
        approve: resolve(rootDir, 'approve.html'),
        background: resolve(rootDir, 'src/background/serviceWorker.ts'),
      },
      output: {
        entryFileNames: (chunk) => {
          if (chunk.name === 'background') return 'background.js'
          return 'assets/[name]-[hash].js'
        },
        chunkFileNames: 'assets/[name]-[hash].js',
        assetFileNames: 'assets/[name]-[hash][extname]',
      },
    },
  },
})
