import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

// In development the dashboard talks to the API on :8080 through this proxy,
// so no CORS setup is needed. In production set VITE_API_URL instead.
export default defineConfig({
  plugins: [react(), tailwindcss()],
  build: { chunkSizeWarningLimit: 1000 },
  server: {
    proxy: {
      '^/(companies|cards|authorizations|network|simulator|events|ledger|engine|terminal|copilot|agent-cards|agent-approvals|risk|bank-payments|disputes|settlement)': {
        target: 'http://localhost:8080',
        changeOrigin: true,
      },
    },
  },
})
