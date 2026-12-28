/** The middle of a score range as form text, or "" while the range is incomplete. */
export function middleOfRange(min: string, max: string): string {
  const range = parseRange(min, max);
  if (!range) return "";
  return String(Number(((range.min + range.max) / 2).toPrecision(12)));
}

/** Reads the score fields of a judge form. An empty threshold means that every valid score passes. */
export function parseScoreFields(
  min: string,
  max: string,
  threshold: string
):
  | { minScore: number; maxScore: number; threshold?: number; error?: never }
  | { error: string } {
  const range = parseRange(min, max);
  if (!range) {
    return { error: "Min score must be a number below max score." };
  }
  const scores = { minScore: range.min, maxScore: range.max };
  if (threshold.trim() === "") return scores;
  const value = Number(threshold);
  if (!fitsRange(value, range.min, range.max)) {
    return {
      error: `Threshold must be between ${range.min} and ${range.max}.`,
    };
  }
  return { ...scores, threshold: value };
}

export function fitsRange(value: number, min: number, max: number): boolean {
  return value >= min && value <= max;
}

function parseRange(
  min: string,
  max: string
): { min: number; max: number } | null {
  if (min.trim() === "" || max.trim() === "") return null;
  const range = { min: Number(min), max: Number(max) };
  return range.min < range.max ? range : null;
}
