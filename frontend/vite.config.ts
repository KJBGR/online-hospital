import { fileURLToPath, URL } from 'node:url'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueDevTools from 'vite-plugin-vue-devtools'

// https://vite.dev/config/
export default defineConfig({
  plugins: [
    vue(),
    vueDevTools(),
  ],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    proxy: {
      // 后端一处 CORS 都没配（全仓没有 CorsConfigurationSource / @CrossOrigin），
      // 浏览器直连 28080 会被同源策略拦在预检那一步。代理是唯一不用改后端代码的连通方式，
      // 也让前端代码里只出现相对路径 '/api/...'，不散落后端地址。
      //
      // 目标端口是 28080 而不是 application.yml 里的 18080：18080 落在 Windows 的
      // TCP 保留区间 18057-18156 内，bind 会报 already in use 而 netstat 查不到任何占用者。
      // 开发时按 `SERVER_PORT=28080 mvn spring-boot:run` 起后端。
      '/api': {
        target: 'http://localhost:28080',
        changeOrigin: true,
      },
    },
  },
})
