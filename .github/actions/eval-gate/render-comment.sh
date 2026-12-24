#!/usr/bin/env bash
# Renders a GateResult JSON document (read from stdin) into a Markdown summary on stdout.
# Used by the eval-gate composite action to post a PR comment. Requires jq.
set -euo pipefail

json="$(cat)"

status=$(jq -r '.status' <<<"$json")
passed=$(jq -r '.passed' <<<"$json")
pairing=$(jq -r '.pairing' <<<"$json")
baseRate=$(jq -r 'if .baselinePassRate == null then "n/a" else (.baselinePassRate * 100 | round | tostring) + "%" end' <<<"$json")
candRate=$(jq -r '(.candidatePassRate * 100 | round | tostring) + "%"' <<<"$json")
delta=$(jq -r 'if .passRateDelta == null then "n/a" else ((.passRateDelta * 100) | round | tostring) + " pts" end' <<<"$json")
significant=$(jq -r '.significant' <<<"$json")
regressed=$(jq -r '.regressedCount' <<<"$json")
improved=$(jq -r '.improvedCount' <<<"$json")
added=$(jq -r '.addedCount' <<<"$json")
removed=$(jq -r '.removedCount' <<<"$json")
errored=$(jq -r '.erroredCount // 0' <<<"$json")
compared=$(jq -r '.comparedPass' <<<"$json")

case "$status" in
  PASS) header="✅ Eval gate passed" ;;
  FAIL) header="❌ Eval gate failed" ;;
  INCONCLUSIVE) header="⚠️ Eval gate inconclusive" ;;
  ERROR) header="⚠️ Eval gate error" ;;
  NO_BASELINE) header="ℹ️ Eval gate: no baseline" ;;
  *) header="Eval gate: $status" ;;
esac

# The HTML marker lets the action find and update its own comment instead of stacking new ones.
echo "<!-- dokimos-eval-gate -->"
echo "## $header"
echo
if [ "$status" = "NO_BASELINE" ]; then
  echo "No comparable baseline run was found, so there is nothing to regress against. This usually means it is the first run for this dataset version or branch."
  echo
fi
if [ "$status" = "ERROR" ]; then
  if [ "$compared" = "true" ]; then
    echo "Some items crashed, so the gate cannot tell whether quality changed. The other items show no regression."
  else
    echo "Some items crashed, so the gate cannot tell whether quality changed. No item could be compared."
    candRate="n/a"
  fi
  echo
fi
if [ "$status" = "INCONCLUSIVE" ]; then
  echo "A score got worse, but there are too few items to tell whether the change is real."
  echo
  jq -r '.inconclusiveDrops[]
    | "- \(.evaluator) \(.baselineMean)→\(.candidateMean) on \(.comparedItems) item(s). It takes at least about \(.itemsNeeded) items to show a change of this size."' <<<"$json"
  echo
fi
echo "| metric | value |"
echo "| --- | --- |"
echo "| pass rate | $baseRate → $candRate ($delta) |"
echo "| significant | $significant |"
echo "| regressed cases | $regressed |"
echo "| improved cases | $improved |"
echo "| added / removed | $added / $removed |"
if [ "$errored" -gt 0 ]; then
  echo "| errored items | $errored |"
fi
echo "| pairing | $pairing |"
echo

# Items left out of the comparison because the task or an evaluator threw.
errored_shown=$(jq -r '.erroredItems // [] | length' <<<"$json")
if [ "$errored_shown" -gt 0 ]; then
  echo "### Errored items"
  echo
  jq -r '.erroredItems[]
    | "- " + (if .datasetItemId != null then "item " + .datasetItemId else "row " + .index end)
      + ": \(.source) (\(.errorType))"' <<<"$json"
  if [ "$errored" -gt "$errored_shown" ]; then
    echo
    echo "_Showing $errored_shown of $errored errored items._"
  fi
  echo
fi

# Regressed evaluators, if any.
if [ "$(jq -r '.regressedEvaluators | length' <<<"$json")" -gt 0 ]; then
  echo "### Regressed evaluators"
  echo
  echo "| evaluator | baseline | candidate | delta | p |"
  echo "| --- | --- | --- | --- | --- |"
  jq -r '.regressedEvaluators[]
    | "| \(.evaluator) | \(.baselineMean // "n/a") | \(.candidateMean // "n/a") | \(.delta) | \(.pValue) |"' <<<"$json"
  echo
fi

# Items that scored worse once but not when the gate ran them again.
if [ "$(jq -r '.unconfirmedCases // [] | length' <<<"$json")" -gt 0 ]; then
  echo "### Not confirmed"
  echo
  echo "These items scored worse, but not when the gate ran them again."
  echo
  jq -r '.unconfirmedCases[]
    | "- " + (if .datasetItemId != null then "item " + .datasetItemId else "row " + (.index // "?") end)
      + ": " + ([.evaluatorDrops[] | "\(.evaluator) \(.baselineMean // "n/a")→\(.candidateMean // "n/a")"] | join(", "))' <<<"$json"
  echo
fi

# A few of the worst regressed cases.
case_count=$(jq -r '.cases | length' <<<"$json")
if [ "$case_count" -gt 0 ]; then
  echo "### Regressed cases"
  echo
  jq -r '.cases[]
    | "- " + (if .datasetItemId != null then "item " + .datasetItemId else "row " + (.index // "?") end)
      + ": " + ([.evaluatorDrops[] | "\(.evaluator) \(.baselineMean // "n/a")→\(.candidateMean // "n/a")"] | join(", "))' <<<"$json"
  if [ "$(jq -r '.casesTruncated' <<<"$json")" = "true" ]; then
    echo
    echo "_Showing $case_count of $regressed regressed cases._"
  fi
  echo
fi

# Coverage loss, changed thresholds, or a baseline that should be written again.
if [ "$(jq -r '.warnings // [] | length' <<<"$json")" -gt 0 ]; then
  echo "### Warnings"
  echo
  jq -r '.warnings[] | "- " + .' <<<"$json"
  echo
fi
