// Runs docusaurus-plugin-llms, then fixes what it copies from the Markdown source:
// version placeholders get the latest release, and relative links on the .md pages
// become absolute links to other .md pages.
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
      const setVersion = (text) =>
        text.replace(/\$\{(dokimos\.version|dokimosVersion)\}/g, version);

      for (const name of ["llms.txt", "llms-full.txt"]) {
        const file = path.join(outDir, name);
        fs.writeFileSync(file, setVersion(fs.readFileSync(file, "utf8")));
      }

      for (const file of markdownFiles(path.join(outDir, "docs"))) {
        const pageUrl = `${siteConfig.url}/${path.relative(outDir, file).split(path.sep).join("/")}`;
        const text = fs
          .readFileSync(file, "utf8")
          .replace(/\]\((\.{1,2}\/[^)\s#]+)(#[^)\s]*)?\)/g, (_, target, anchor = "") => {
            const url = new URL(target, pageUrl).href;
            return `](${/\.\w+$/.test(target) ? url : `${url}.md`}${anchor})`;
          });
        fs.writeFileSync(file, setVersion(text));
      }
    },
  };
};
