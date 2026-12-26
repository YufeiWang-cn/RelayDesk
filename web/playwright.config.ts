import { defineConfig } from '@playwright/test'

const baseURL = 'http://127.0.0.1:18479'

export default defineConfig({
  testDir: './e2e',
  workers: 1,
  use: {
    baseURL,
    viewport: { width: 1440, height: 960 },
    locale: 'zh-CN',
    ...(process.env.PW_CHANNEL ? { channel: process.env.PW_CHANNEL } : {}),
  },
  webServer: {
    command: 'java -jar ../server/target/relaydesk-0.1.0.jar --server.port=18479 --spring.datasource.url=jdbc:h2:mem:browser',
    // The servlet can accept requests while the startup runner is still seeding.
    url: baseURL + '/api/tasks/RD-1008',
    reuseExistingServer: false,
    timeout: 90000,
  },
})
