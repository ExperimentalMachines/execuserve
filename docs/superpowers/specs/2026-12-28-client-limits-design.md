# Limits per API key

Status: built 2026-12-28, released in 0.1.5. Written 2026-12-28.

## Intent

Several people hold valid keys to one phone. The owner wants to cap what a specific key can take,
so that one person's spam, runaway script or endless answer does not make the phone useless to the
others, or keep it hot all day.

## What to limit

**Time on the phone, not tokens per second.** The phone runs one request at a time, so the thing a
key takes from everyone else is the time it holds that one lane. Tokens do not measure it: 1,000
tokens cost 0.6 s to read on the NPU, 7 s to read on the CPU, 40 s to write in a short chat and
105 s to write at 2,300 tokens of context (docs/results/2026-09-29 and 2026-10-06).

A tokens-per-second cap makes things worse. A throttled key still holds the lane while it sleeps
between tokens, so everyone behind it waits longer.

## What other servers do

Read in their source on 2026-12-28.

| Server | Limit | Per key or user | When over |
|---|---|---|---|
| vLLM `8cd4b9d` | requests in flight, prompt tokens not yet read | no; its security guide sends rate limiting to a reverse proxy | 503 |
| SGLang `ed85976` | requests queued and running | no | 503 |
| Ollama `7475358` | parallel requests, queue of 512 | no | 503 |
| llama.cpp `7635c1f` | parallel slots; the queue has no bound | no, though it takes several keys | waits |
| TGI `b4adbf2` | concurrent requests | no | 429 |
| llama-swap `fc633eb` | concurrent requests, in total and per model | no | 429 |
| LocalAI `aa116c2` | requests and tokens in a rolling window | **per user**, not per key | 429, `Retry-After` |
| LiteLLM `76997d2` (gateway) | requests/min, tokens/min, parallel requests | **per key** | 429 |
| Envoy AI Gateway `cd76f74` | input, output, cached or weighted tokens per window | **per client header** | 429; a running answer finishes |

No inference engine here limits a key. The gateways do, in tokens, because they sit in front of
servers that batch and bill by the token. Neither is true of this phone. I found none that slows a
key down to a set number of tokens per second.

## Evidence

Today, on the real engine with a fake model: one key's four requests all run before another key's
first one; one long answer makes a waiting key fail with a queue timeout; and a client that hangs
up after 1.0 s of generating is recorded with 0 tokens and 0 ms, so a token budget would never see
it.

A simulation at this phone's measured speeds, two ordinary people and one abuser, four hours. Each
cell is the others' median wait for a first token, and the share of their requests that failed. With
no abuser it is 8 s and 0%.

| | Endless answers | Long prompts | Hangs up at 100 s |
|---|---|---|---|
| Today | 120 s, 92% | 117 s, 20% | 120 s, 80% |
| 1,000 tokens a minute | 120 s, 90% | 67 s, 2% | 120 s, 80% |
| 8,000 tokens an hour | 11 s, 16% | 8 s, 0% | 120 s, 80% |
| Writing held to 5 tokens/s | 120 s, 99% | 120 s, 23% | 120 s, 80% |
| Turns between keys only | 120 s, 71% | 30 s, 0% | 91 s, 6% |
| **This design, 5 min an hour** | **10 s, 0%** | **11 s, 0%** | **10 s, 0%** |

Against long prompts an hourly token budget does as well; it fails on the other two. The slowest 5%
wait up to 57 s with this design, against 29 s with no abuser. The conclusions held at AC-power CPU
speeds, at NPU speeds, and with a flatter slowdown.

It is a model, not a test on the phone: one language model loaded, no heat, and only the abuser
limited.

## Design

1. **Phone time, per key.** "N minutes an hour", or no limit. The allowance refills all the time and
   holds N minutes at most, so a key that has been quiet can use N minutes at once, and up to 2N in
   its first hour. A run costs the wall time it held the lane: loading its model, reading, writing,
   and also when it failed or the client hung up. It costs at least 1 second, so a stream of
   one-token pings, each of which throws away another key's cache, is not free. A request that never
   reached the lane costs nothing.
2. **Charged when a run ends**, before the next one is picked. Nothing is estimated or reserved. A key
   with any time left may start, so it can go below zero by one run, and then waits longer.
3. **A key with nothing left gets 429** (`rate_limit_exceeded`), before its body is read. When a run
   takes the key below zero, its other waiting requests are refused then too. A streamed request that
   has waited 15 s has already been answered 200, so its refusal is an error event in the stream.
4. **`Retry-After`** is when the allowance is back above zero. Above 60 s, `x-should-retry: false` goes
   with it: Anthropic's Python SDK would otherwise sleep for all of it, and OpenAI's Node SDK would
   ignore it and retry in seconds.
5. **Turns between keys**, for every key, with no setting. The next request is the oldest one of the
   key whose last turn began longest ago; a key that has not had a turn goes first, and ties go by
   arrival. The preference for a model already in memory, and its 10 s bound, apply to that order as
   they do to today's.
6. **A limited key gives way.** Once it has been writing for 60 s and another key is waiting, the
   answer ends at its next token with `finish_reason: "length"`, as `max_tokens` would end it. Never
   while it loads or reads, never when nobody waits, and never for a key without a limit.
7. **A limited key may not load or unload models directly**, whatever its permissions say: those
   commands hold the lane too and are not charged. Its requests still load the model they ask for.
8. **After a restart** the allowance is worked out again from the run history, which already keeps each
   run's key and times, failed runs included. The key's limit is the only new thing stored.

What the owner sees, under Settings, API keys, Permissions, for each key:

```
Phone time          No limit | 5 | 10 | 15 | 30 minutes an hour
Left now            3 min 20 s
```

For scale, on Qwen3-1.7B on battery, 5 minutes buys about 13 questions that each re-read a
1,400-token conversation and get a 150-token answer.

A key's own limit and what is left appear in its `/v1/execuserve/status`, and never another key's.

### Defaults

No limit, for old keys and new. The owner limits the person they mean to. Turns apply to everyone.

Open: codex and agy would both limit new keys from the start, because an owner who pairs a guest's
browser may assume the phone is protected when it is not. The cost is that the owner's own new app
stops after a few minutes until they raise its limit.

## Approaches

- **Tokens per minute or per hour, like the gateways.** Familiar, and an hourly budget does stop some
  abuse. But one number means anything from seconds to hours of phone, and hang-ups cost nothing.
- **Fewer requests at once.** The server already allows 4 per key. Once keys take turns, 1 at once and
  4 at once came out identical in the simulation, so it is not worth a second setting per key.
- **Phone time in any rolling hour.** The same protection for the others, but it locks a normal person
  out for long stretches: asking once a minute on a 5 minute limit, the longest gap between answers
  was 42 minutes, against 8 with a refilling allowance.
- **Phone time that refills, with turns** (this one). One setting, in the unit that is scarce.

## Reviewed by codex and agy

Three rounds. Both chose lane time on their own before seeing any draft, then attacked two drafts.
agy checked this final text and found no blockers; codex had reached its usage limit by then.
Taken from them: the refilling allowance, the 1 second minimum, charging before the next pick,
refusing waiting requests as soon as a key runs out, the exact turn order, no direct loads for a
limited key, giving way only while writing, and what a stream can still say after 15 s. Both also
said to drop a separate "requests at once" setting. Not taken:

- **A limit on every new key by default** (both). It is the owner's decision; see Defaults.
- **A crash-safe ledger that reserves time in advance** (codex; agy agrees it is not needed). A crash
  forgives the run in progress, and the model that crashed is refused until the owner retries it
  (`NativeCrashGuard`).

## Not solved

- A key without a limit can still hold the lane for the full 10 minute request timeout.
- One person with two keys has two limits. Only the owner can make keys.
- Two people taking turns on one model each lose their cache. The runtime holds one conversation.
- With "open loopback" on, any app on the phone can ask without a key, and so without a limit.
- Clearing the run history and restarting gives every key a full allowance. So does an hour with more
  than 10,000 runs, which is all the history keeps.

## Left to the builder

- The run history loads in the background: wait for it before the first request is admitted.
- Giving way needs its own flag: `cancelled` ends a run as a failure, and this one succeeds.
- `x-should-retry` must be exposed to browsers beside `Retry-After` (`Routes.kt:111`).
- `ClientId` can carry the limit from the server to the engine, as the key's permissions are carried
  to the routes.
- Tests: the charge (finished, failed, hung up, never started), the refusal and its `Retry-After`,
  turn order with and without a resident model, giving way only when awaited, the restart, and the
  stored form of an old key.
- ARCHITECTURE.md describes the queue as FIFO in three places (lines 184, 203 and 519).
