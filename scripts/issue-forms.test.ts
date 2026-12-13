import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import {parse} from "yaml";

interface Field {
  id?: string;
  type: string;
  attributes: {label?: string; options?: {label: string; required?: boolean}[]};
}

for (const form of ["bug_report", "feature_request"]) {
  test(`${form} lets the reporter volunteer without bypassing triage`, () => {
    const path = new URL(`../.github/ISSUE_TEMPLATE/${form}.yml`, import.meta.url);
    const {labels, body}: {labels: string[]; body: Field[]} = parse(readFileSync(path, "utf8"));
    assert.ok(labels.includes("needs triage"));
    const disclosure = body.findIndex(field => field.id === "ai-assistance");
    assert.ok(disclosure > 0);
    const offer = body[disclosure - 1];
    assert.equal(offer?.id, "implementation-interest");
    assert.equal(offer.type, "checkboxes");
    assert.equal(offer.attributes.label, "Implementation");
    assert.deepEqual(offer.attributes.options, [{
      label: "I'd like to work on this. If it's accepted, a maintainer will assign it to me.",
      required: false,
    }]);
  });
}
