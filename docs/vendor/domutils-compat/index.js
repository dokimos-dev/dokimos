// domutils 3 has security problems that only version 4.1 fixes, but the released cheerio does not work with
// version 4, because it no longer re-exports these functions of domhandler. This package adds them back.
// Remove it, and its entry in "overrides", when cheerio releases a version that depends on domutils 4.
const { hasChildren, isCDATA, isComment, isDocument, isTag, isText } = require("domhandler");

module.exports = {
  ...require("domutils-4"),
  hasChildren,
  isCDATA,
  isComment,
  isDocument,
  isTag,
  isText,
};
