/// <reference types="vitest" />
import { defineConfig, loadEnv } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";

// Override with ui/.env.local, e.g. VITE_API_TARGET=http://192.168.1.10:8080
declare const process: any;

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), "");
  const api = env.VITE_API_TARGET || "http://localhost:8080";
  return {
    plugins: [react(), tailwindcss()],
    build: {
      rollupOptions: {
        output: {
          manualChunks(id) {
            if (id.includes("@xyflow") || id.includes("@dagrejs") || id.includes("dagre")) {
              return "flow";
            }
            if (id.includes("node_modules")) {
              return "vendor";
            }
          },
        },
      },
    },
    server: {
      port: Number(env.VITE_DEV_PORT || 3000),
      host: true,
      proxy: {
        "/api": { target: api, changeOrigin: true },
        "/ws": { target: api.replace(/^http/, "ws"), ws: true },
      },
    },
    test: {
      environment: "jsdom",
      setupFiles: ["./src/test-setup.ts"],
      globals: true,
    },
  };
});
