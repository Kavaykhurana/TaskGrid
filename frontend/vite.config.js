import { readFileSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";

export default {
  server: { proxy: { "/api/": "http://localhost:8080" } },
  plugins: [{
    name: "cache-public-shell",
    writeBundle({ dir }, bundle) {
      const assets = Object.keys(bundle).filter(path => path.startsWith("assets/") &&
        (/\.(js|css)$/.test(path) || path.includes("-latin-wght-")));
      const version = createHash("sha256").update(readFileSync(dir + "/index.html")).digest("hex").slice(0, 16);
      const manifest = { name: "taskgrid-" + version, urls: ["/", ...assets.map(path => "/" + path)] };
      writeFileSync(dir + "/sw.js", "const shell=" + JSON.stringify(manifest) + ";\n" + readFileSync("sw.js", "utf8"));
    },
  }],
};
