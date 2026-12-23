# Regression gate benchmark

How often does the [regression gate](https://dokimos.dev/evaluation/regression-gate) fail a build although nothing changed, and does it still notice when the app gets worse? This benchmark measures both on recorded runs of a real agent.

## Results

2,000 simulated builds per row, with Dokimos 0.35.0 and the default settings:

| The app | One run, no recheck | With recheck | Extra agent runs per build |
|---|---|---|---|
| did not change | 81.9% fail | **2.0% fail** | 18.7 |
| lost the shop rules in its prompt | 100% fail | 100% fail | 6.7 |
| lost its order tool | 100% fail | 100% fail | 0 |
| uses a cheaper model | 100% fail | 100% fail | 28.8 |
| gets wrong data for one order | 100% fail | 100% fail | 34.8 |

"One run" passes the result to `assertNoRegression(experiment.run())`. The baseline then holds one run per message, and nothing is checked again. The gate in 0.34.0 worked like this and gives the same numbers. "With recheck" passes the experiment, as in `assertNoRegression(experiment)`. The baseline holds five runs, and the gate runs suspicious messages up to ten more times.

The cheaper model shows why an average is not enough. Its overall pass rate is the same as before (85%). But it no longer answers "When do I get my refund?" and asks for an order number instead. The gate finds that message.

## How it works

The app is a Spring AI support agent for a small shop. It has two tools and runs on `gpt-5.4-mini`. The dataset has 24 customer messages. Two evaluators score each answer: `ToolCorrectnessEvaluator` checks the tool calls, and an `LLMJudgeEvaluator` on `gpt-4.1-mini` compares the answer with a reference. The app is not perfect: about 15% of its answers fail a check, eight of the 24 messages pass only some of the time, and one never passes.

`Record` ran the unchanged app 40 times on each message, and each changed app 11 times. That is 1,774 agent runs, for about $1 at list prices. `Replay` then runs the real gate on random draws from the recording. A single build never uses a recorded run twice.

The design, the changes and the goals (at most 5% false alarms, at least 80% of the changes caught) were fixed before the recording. One pilot run per message came first, and the dataset did not change after it.

## Limits

- This is one small app, one dataset and one model provider. Your numbers will differ.
- The simulated builds share the same recorded runs, so 2,000 builds are less evidence than 2,000 separate experiments.
- The four changes break at least one message almost every time. A change that makes an answer wrong only now and then is harder to catch.
- The recheck costs extra model calls. The table shows how many.

## Run it yourself

The replay needs no API key:

```bash
mvn -q compile exec:java -Dexec.mainClass=Replay -Dexec.args="recordings/runs.jsonl 2000"
```

Add `-Ddokimos.version=...` to try another version, from 0.35.0 on.

To record new runs, set `OPENAI_API_KEY`. The arguments are the output file, the runs per message for the unchanged and for the changed apps, and a cost limit in US dollars. Prices are set in `Record.java`.

```bash
mvn -q compile exec:java -Dexec.mainClass=Record -Dexec.args="recordings/new.jsonl 40 11 1.70"
```
