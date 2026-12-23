/// <reference types="vitest/config" />
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// https://vite.dev/config/
export default defineConfig({
  // The camera phone serves the built page itself, so every address in it is relative.
  base: './',
  plugins: [react()],
  server: {
    port: 3000,
    host: true
  },
  test: {
    environment: 'jsdom',
    globals: true,
    // A time zone with daylight saving, so tests of calendar days mean the same on every computer.
    env: { TZ: 'Europe/Berlin' },
    setupFiles: ['./src/test-setup.ts']
  }
})
