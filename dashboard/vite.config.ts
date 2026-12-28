import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

const service = "http://localhost:8080";

export default defineConfig({
  plugins: [react()],
  build: {
    // Spring Boot serves whatever is here. Git ignores it.
    outDir: "../service/src/main/resources/static",
    emptyOutDir: true,
    // The service only allows files from its own address, and an inlined font is not one.
    assetsInlineLimit: 0,
  },
  server: { proxy: { "/api": service, "/logout": service, "/oauth2": service } },
});
