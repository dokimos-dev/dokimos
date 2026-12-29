// Runs docusaurus-plugin-llms, then fixes what it copies from the Markdown source:
// version placeholders get the latest release, relative links become absolute links to
// other .md pages, and the imports of MDX components are removed. The option excludeImports
// of the plugin is no replacement, because it also removes the imports in code samples.
const fs = require("fs");
const path = require("path");
const llmsPlugin = require("docusaurus-plugin-llms").default ?? require("docusaurus-plugin-llms");

function markdownFiles(dir) {
  return fs
    .readdirSync(dir, { recursive: true })
    .filter((file) => file.endsWith(".md"))
    .map((file) => path.join(dir, file));
}

module.exports = function llmsPagesPlugin(context, options) {
  const plugin = llmsPlugin(context, options);
  return {
    ...plugin,
    name: "dokimos-llms-pages",
    async postBuild(props) {
      await plugin.postBuild(props);

      const { outDir, siteConfig } = props;
      const version = siteConfig.customFields.dokimosVersion;
      const clean = (text) =>
        text
          .replace(/^import .* from ['"].*['"];?\r?\n/gm, "")
          .replace(/\$\{(dokimos\.version|dokimosVersion)\}/g, version);
      // llms-full.txt does not say which page a line comes from, so remember the changed lines
      const linkedLines = new Map();

      for (const file of markdownFiles(path.join(outDir, "docs"))) {
        const pageUrl = `${siteConfig.url}/${path.relative(outDir, file).split(path.sep).join("/")}`;
        const absolute = (line) =>
          line.replace(/\]\((\.{1,2}\/[^)\s#]+)(#[^)\s]*)?\)/g, (_, target, anchor = "") => {
            const url = new URL(target, pageUrl).href;
            return `](${/\.\w+$/.test(target) ? url : `${url}.md`}${anchor})`;
          });
        const lines = fs.readFileSync(file, "utf8").split("\n");
        const linked = lines.map((line) => {
          const result = absolute(line);
          if (result !== line) linkedLines.set(line, result);
          return result;
        });
        fs.writeFileSync(file, clean(linked.join("\n")));
      }

      for (const name of ["llms.txt", "llms-full.txt"]) {
        const file = path.join(outDir, name);
        const lines = fs.readFileSync(file, "utf8").split("\n");
        fs.writeFileSync(file, clean(lines.map((l) => linkedLines.get(l) ?? l).join("\n")));
      }
    },
  };
};
