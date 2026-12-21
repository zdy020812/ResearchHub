import { defineConfig, loadEnv } from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig(({ mode }) => {
  // 隔离验收可指向临时后端，开发环境默认使用本机服务。
  const backend =
    loadEnv(mode, ".", "RESEARCHHUB_").RESEARCHHUB_API_TARGET || "http://127.0.0.1:18080";
  return {
    plugins: [react()],
    server: {
      port: 5174,
      strictPort: true,
      proxy: {
        "/api": { ws: true, target: backend },
        "/actuator": { target: backend },
      },
    },
  };
});
