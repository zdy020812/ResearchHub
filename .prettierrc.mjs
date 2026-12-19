import java from "./frontend/node_modules/prettier-plugin-java/dist/index.mjs";
import xml from "./frontend/node_modules/@prettier/plugin-xml/src/plugin.js";

// One configuration for Java, React/TypeScript, styles, and Maven XML.
// Explicit imports keep plugin resolution stable from the root or frontend directory.
export default {
  plugins: [java, xml],
  printWidth: 100,
  tabWidth: 2,
  useTabs: false,
  semi: true,
  singleQuote: false,
  trailingComma: "all",
  endOfLine: "lf",
  embeddedLanguageFormatting: "off",
  xmlWhitespaceSensitivity: "ignore",
};
