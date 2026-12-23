# Regression gate benchmark

How often does the [regression gate](https://dokimos.dev/evaluation/regression-gate) fail a build although nothing changed, and does it still notice when the app gets worse? This benchmark measures both on recorded runs of a small agent with a real model.

## Results

Each number comes from 2,000 simulated builds with Dokimos 0.35.0.

### The app did not change

| Gate | Builds that fail | Extra agent runs per build |
|---|---|---|
| One baseline run, no recheck (as in 0.34.0) | 81.9% | 0 |
| Five baseline runs, no recheck | 90.1% | 0 |
| One baseline run, with recheck | 11.0% | 4.4 |
| **Five baseline runs, with recheck (default)** | **2.0%** | 18.7 |

The recheck does most of the work. The five baseline runs only help together with it. They also cost 96 extra agent runs each time you write the baseline.

### The app got worse in every run

| Change | Builds that fail, default gate | Extra agent runs per build |
|---|---|---|
| The prompt lost the shop rules | 100% | 6.7 |
| The order tool is missing | 100% | 0 |
| A cheaper model | 100% | 28.8 |
| The order tool returns wrong data for one order | 100% | 34.8 |

The other three gates also fail all of these builds. When the order tool is missing, so many answers are wrong that the gate fails without a recheck.

The cheaper model shows why an average is not enough. Its overall pass rate is the same as before (85%), because it got better at some messages and worse at others. It no longer answers "When do I get my refund?" or whether a lamp bought six weeks ago can be returned, and asks for an order number instead. The gate names both messages.

### The app is wrong only some of the time

This is the weak spot. Here, one message about an order gets a wrong answer in only some of the runs:

| Wrong in | Builds that fail | Builds that name the message |
|---|---|---|
| 10% of its runs | 2.1% | 0.2% |
| 30% of its runs | 2.4% | 0.7% |
| 50% of its runs | 8.5% | 7.2% |
| 70% of its runs | 35.7% | 35.0% |
| 90% of its runs | 85.6% | 85.3% |

**The default gate misses most changes that go wrong only some of the time.** That is the price of the low false alarm rate.

## How it works

The app is a Spring AI support agent for a small shop. It has two tools and runs on `gpt-5.4-mini`. The dataset has 24 customer messages. Two evaluators score each answer: `ToolCorrectnessEvaluator` checks the tool calls, and an `LLMJudgeEvaluator` on `gpt-4.1-mini` compares the answer with a reference. The app is not perfect: about 15% of its answers fail a check, eight of the 24 messages pass only some of the time, and one never passes.

`Record` ran the unchanged app 40 times on each message, and each changed app 11 times. For the wrong order, it ran only the two messages about that order, and the replay uses unchanged runs for the rest. That is 1,774 agent runs, for about $1 at list prices. `Replay` then runs the real gate on random draws from the recording. A single build never uses a recorded run twice.

The first and the last row of the first table, the four changes and the goals (at most 5% false alarms, at least 80% of the changes caught) were fixed before the recording. The other gates and the changes that happen only some of the time were added later, after a review.

## Limits

- This is one small app, one dataset and one model provider. Your numbers will differ.
- The results depend on the messages. When we drew other sets from the same 24 messages, the 2% ranged from below 1% to about 3.5%, and the 82% from about 45% to 95%.
- Some messages are ambiguous. For example, a reference expects a number that the customer did not ask for. Five such messages cause most of the 82%. Clearer messages would lower it.
- Each simulated build draws a new baseline. A real project keeps one. Most single baselines gave fewer than 2% false alarms, but about 1 in 20 gave more than 5%.
- The defaults of the gate were chosen on an earlier recording of a similar shop assistant with the same model.

## Run it yourself

The replay needs no API key:

```bash
mvn -q compile exec:java -Dexec.mainClass=Replay -Dexec.args="recordings/runs.jsonl 2000"
```

It takes one to two minutes. Add `-Ddokimos.version=...` to try another version, from 0.35.0 on.

To record new runs, set `OPENAI_API_KEY`. The arguments are the output file, the runs per message for the unchanged and for the changed apps, and a cost limit in US dollars. Prices are set in `Record.java`.

```bash
mvn -q compile exec:java -Dexec.mainClass=Record -Dexec.args="recordings/new.jsonl 40 11 1.70"
```
