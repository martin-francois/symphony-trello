// Commits of these types reach contributors only. A change that breaks something for people who run
// Symphony is a feat, fix, perf, refactor or revert, also when it touches the build.
const CONTRIBUTOR_TYPES = ["build", "chore", "ci", "docs", "style", "test"];

const breakingChangeAffectsUsers = ({ header, type, notes }) => {
  const breaking = notes.length > 0 || /^\w+(\(.*\))?!:/.test(header ?? "");
  return [
    !breaking || !CONTRIBUTOR_TYPES.includes(type),
    `a breaking change must affect people who run Symphony, so "${type}" cannot be breaking: ` +
      'remove "!" and "BREAKING CHANGE:", or use feat or fix if users must act',
  ];
};

module.exports = {
  defaultIgnores: false,
  extends: ["@commitlint/config-conventional"],
  plugins: [{ rules: { "breaking-change-affects-users": breakingChangeAffectsUsers } }],
  rules: {
    "body-max-line-length": [0],
    "footer-max-line-length": [0],
    "breaking-change-affects-users": [2, "always"],
  },
};
