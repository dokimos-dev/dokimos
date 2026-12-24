-- Whether a lower score is better, so that comparisons can tell a regression from an improvement.
ALTER TABLE eval_results ADD COLUMN lower_is_better BOOLEAN NOT NULL DEFAULT FALSE;
