import { resolve } from 'node:path'
import { defineConfig, externalizeDepsPlugin } from 'electron-vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  main: {
    // These are only published as ES modules, which the bundled CommonJS code
    // can't load in Electron's Node version. So they have to be bundled too.
    plugins: [
      externalizeDepsPlugin({
        exclude: ['ts-mls', '@noble/ciphers', '@noble/curves', '@noble/hashes']
      })
    ],
    resolve: {
      alias: {
        '@shared': resolve('src/shared'),
        '@core': resolve('src/core'),
        '@proto': resolve('src/proto-gen')
      }
    }
  },
  preload: {
    plugins: [externalizeDepsPlugin()],
    resolve: {
      alias: {
        '@shared': resolve('src/shared')
      }
    }
  },
  renderer: {
    root: 'src/renderer',
    resolve: {
      alias: {
        '@renderer': resolve('src/renderer'),
        '@shared': resolve('src/shared')
      }
    },
    plugins: [react()]
  }
})
