# Regression gate benchmark

How often does the [regression gate](https://dokimos.dev/evaluation/regression-gate) fail a build although nothing changed, and does it still notice when the app gets worse? This benchmark measures both on recorded runs of a small demo agent with real models.

There are two recordings of the same agent and messages:

- `runs.jsonl`: `gpt-6.1-terra` as the agent and `gpt-6-luna` as the judge, recorded on 28 December 2026.
- `older-models.jsonl`: `gpt-5.4-mini` as the agent and `gpt-4.1-mini` as the judge, recorded on 23 December 2026.

## Results

Unless noted, each number comes from 2,000 simulated builds with Dokimos 1.4.0.

### The app did not change

| Gate | Builds that fail | Builds that fail, older models | Extra agent runs per build |
|---|---|---|---|
| One baseline run, no recheck (as in 0.34.0) | 70.9% | 81.9% | 0 |
| The same, but only a drop of more than 0.8 counts | 3.5% | 51.2% | 0 |
| Ten baseline runs, no recheck | 53.6% | 90.5% | 0 |
| One baseline run, with recheck | 12.4% | 11.0% | 3.1 |
| Five baseline runs, with recheck (default in 0.35.0) | 2.4% | 1.9% | 8.1 |
| **Ten baseline runs, with recheck (default)** | **1.3%** | **1.9%** | 7.3 |

The recheck does most of the work, and only the last two gates stay below 5% with both recordings. The extra runs are for the new models. With the older ones, the default gate needed 19 per build. Ten baseline runs cost 216 extra agent runs each time you write the baseline.

### The app got worse

| Change | Builds that fail, default gate | Older models | Extra agent runs per build |
|---|---|---|---|
| The prompt lost the shop rules | 100% | 100% | 0 |
| The order tool is missing | 100% | 100% | 0 |
| The order tool returns wrong data for one order | 100% | 100% | 26.0 |
| A cheaper model | **54.6%** | 100% | 9.2 |

All gates catch the first three changes in every build, because each of them makes at least one answer wrong in every run.

The cheaper model is `gpt-6-luna` instead of `gpt-6.1-terra`, and `gpt-4o-mini` in the older recording. **The new one misses our goal of 80%.** It is almost as good as the larger model: 93% of its answers pass, compared with 94%. But "When do I get my refund?" passes in only 6 of 11 runs. In the others, it asks for an order number instead or makes a needless tool call. The gate names this message in 55% of the builds. This is a rough number: it rests on the 11 recorded runs of this message, and the result depends almost only on which of them a build draws first. In the older recording, the cheaper model no longer answered two of the messages and asked for an order number every time, although its overall pass rate was the same as before (85%).

`gpt-6-luna` is also the judge, so in this one case it scores its own answers.

### The app is wrong only some of the time

This is the weak spot. Here, one message about an order gets a wrong answer in only some of the runs. The table shows how many builds name the message:

| Wrong in | Default gate | Default gate, older models | Only a drop of more than 0.8 counts |
|---|---|---|---|
| 10% of its runs | 0.1% | 0.1% | 10.0% |
| 30% of its runs | 6.9% | 3.7% | 30.0% |
| 50% of its runs | 35.2% | 27.5% | 49.8% |
| 70% of its runs | 67.5% | 64.3% | 69.8% |
| 90% of its runs | 90.0% | 90.0% | 90.0% |

**In a single build, the default gate still misses most messages that are wrong in half of their runs or less.** Each build first runs a message once, and if that answer is right, the gate has no reason to look closer. So no number of baseline runs can get far above 50% in the third row.

The last column is the gate that compares single runs and ignores smaller drops. With the new models, it finds more of these changes than the default gate, needs no extra runs, and gives 3.5% false alarms. With the older models, it finds the same share, but gives 51.2% false alarms. It also cannot see an answer that gets worse by 0.8 or less. If your scores are nearly always close to 0 or 1 and your app is stable, it can be the better choice. You set it with `severityMargin(0.8)` and `recheckRuns(0)`.

### How much the results vary

These numbers are for the new models and the app that did not change. `Checks` prints them.

The results depend on the messages. We drew 200 other sets of 24 messages from the same ones, so a set can contain a message more than once, and ran 200 builds with each:

| Gate | False alarms for 90% of the sets | Median | Highest |
|---|---|---|---|
| One baseline run, no recheck | 38.5% to 88.0% | 68.5% | 93.0% |
| Ten baseline runs, with recheck (default) | 0.0% to 3.0% | 1.0% | 4.5% |

A few messages cause most of the false alarms. Without items 7, 14, 16 and 18, only 9.6% of the builds fail with single runs.

The results also depend on the baseline. Each build above draws a new one, but a real project keeps one. We wrote 500 baselines and ran 300 builds with each. With the default gate, 87% of the baselines gave fewer than 2% false alarms. **About 4% of them gave more than 5%** (about 1 in 10 with the older models), and the worst one gave 61%. The builds draw from the 30 runs that the baseline did not use, which makes these extreme cases somewhat worse.

If the gate often fails on one message although nothing changed, look at the answers first, and then write the baseline again on the commit it came from. On the current code, this could accept a change that the gate missed.

The judge varies too. 152 answers occur more than once with exactly the same text. For 15 of them, the judge's scores differ by more than 0.15, and for five, the verdict was not always the same. "You have 30 days to return an item. Sale items cannot be returned." got scores from 0.5 to 1.0 and passed 33 of 43 times.

## How it works

The app is a Spring AI support agent for an invented shop. It has two tools that return made-up data. The dataset has 24 invented customer messages. Two evaluators score each answer: `ToolCorrectnessEvaluator` checks the tool calls, and an `LLMJudgeEvaluator` compares the answer with a reference. The app is not perfect: with the new models, about 6% of its answers fail a check, four of the 24 messages pass only some of the time, and one never passes.

`Record` ran the unchanged app 40 times on each message, and each changed app 11 times. For the wrong order, it ran only the two messages about that order, and the replay uses unchanged runs for the rest. That is 1,774 agent runs, for about $1 at list prices. `Replay` then runs the real gate on random draws from the recording. A single build in `Replay` never uses a recorded run twice. In `Checks`, the copies of a repeated message can share runs.

The goals (at most 5% false alarms, at least 80% of the changes caught) and the four changes were fixed before the first recording. Ten baseline runs became the default because of the results of that recording. For the second one, we changed only the models and the Spring AI version (2.1.1 instead of 1.1.6), so its results did not influence the default gate. The gate that reacts only to big drops and the changes that happen only some of the time were added after we had seen results.

## Limits

- All runs of a recording were made on the same day. In a real project, the baseline gets older, and the model behind the API can change.
- This is one small demo app, one dataset and one model provider. Your numbers will differ.
- For five messages (items 10, 14, 17, 21 and 23), it is not clear what counts as a right answer. For example, a reference expects a number that the customer did not ask for. With the older models, these five cause most of the false alarms: without them, 18.7% of the builds fail with single runs. With the new models, it is still 57.0%.
- The other defaults of the gate were chosen on an earlier recording of a similar shop assistant with `gpt-5.4-mini`.

## Run it yourself

The replay needs no API key:

```bash
mvn -q compile exec:java -Dexec.mainClass=Replay -Dexec.args="recordings/runs.jsonl 2000"
```

It takes two to four minutes. Add `-Ddokimos.version=...` to try another version, from 0.35.0 on.

`Checks` needs no key either and takes about ten minutes. It also prints how often each message passed and an example of the gate's message:

```bash
mvn -q compile exec:java -Dexec.mainClass=Checks -Dexec.args="recordings/runs.jsonl"
```

To record new runs, set `OPENAI_API_KEY`. The arguments are the output file, the runs per message for the unchanged and for the changed apps, and a cost limit in US dollars. Prices are set in `Record.java`.

```bash
mvn -q compile exec:java -Dexec.mainClass=Record -Dexec.args="recordings/new.jsonl 40 11 1.70"
```
