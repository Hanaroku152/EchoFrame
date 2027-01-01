const { defineConfig } = require('@playwright/test')

const baseURL = 'http://127.0.0.1:46160/EchoFrame/'

module.exports = defineConfig({
  testDir: './tests/browser',
  fullyParallel: true,
  workers: 2,
  forbidOnly: true,
  reporter: [['list'], ['html', { open: 'never' }]],
  use: { baseURL, reducedMotion: 'reduce', screenshot: 'on' },
  webServer: {
    command: 'node scripts/preview-pages.cjs',
    env: { PORT: '46160' },
    url: baseURL
  }
})
