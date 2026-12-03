import { cpSync, mkdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
for (const name of ["cmaps", "standard_fonts", "wasm"]) {
  const src = fileURLToPath(
    new URL(`../node_modules/pdfjs-dist/${name}`, import.meta.url),
  );
  const dest = fileURLToPath(
    new URL(`../public/pdfjs/${name}`, import.meta.url),
  );
  mkdirSync(dest, { recursive: true });
  cpSync(src, dest, { recursive: true });
}
