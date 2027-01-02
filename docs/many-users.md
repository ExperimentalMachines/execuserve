# Serving many users at once

Until 0.1.6 ExecuServe answered one request at a time and kept one conversation per model. With two or more users every turn threw away the other's conversation, and the tenth user waited for nine whole replies. This page says what replaced that, what was removed, and what was measured.

## Why the exported model had to change

An ExecuTorch export of a language model holds its conversation inside: the KV cache is a buffer of the graph, planned for one batch row and one window. Nothing outside can give it a second conversation. So a new kind of export, the *shared step* (`tools/executorch/shared`), leaves history, positions, masks and the window out of the graph:

```
forward(tokens [1, S], rows [R]) -> logits [R, vocabulary]
```

`S` tokens may belong to any mix of requests. Two operators of our own look up what each token may see: `execuserve::attend` reads keys and values from pages, `execuserve::short_conv` reads LFM2's convolution state. Every matrix product is still XNNPACK's, and gets one larger batch in place of several small ones, which is where the speed comes from. One file serves any window and any number of conversations.

## The parts

| Part | Where | Does |
|---|---|---|
| `SharedStep` | `android/executorch/src/main/cpp` | Holds pages and states, computes a step, picks tokens. Decides nothing. |
| `PagePool`, `PageBudget` | `shared/engine` | Pages of 16 tokens with 8-bit keys and values; which can be read again instead of computed; which to forget when memory is short, across all models. |
| `SharedBatch` | `shared/engine` | Who takes part in each step. |
| `Pace` | `shared/engine` | Learns what a step costs on this phone, as warm as it is now. |
| `Engine` | `shared/engine` | Admission, the queue for models that hold one conversation, limits, time charged. |

## Decisions

- **No fixed number of slots.** A step takes as many writers as should fit in `crowdStepMs` (400 ms), going by what the last steps cost. It is a target, not a promise, and most steps are far shorter. A phone that slows down in the heat carries fewer at once. The others wait their turn or rest, and nothing is cut off. A document that waits to be read takes no writer's place.
- **A thread for each large core, or for all cores where fewer than half are large, and never more than Android allows cores.** ExecuTorch counts the large ones when the app starts: 6 of 8 on a Galaxy S24 Ultra and 2 of 8 on a Galaxy A16, as seen there. By its rule it is 6 on a Pixel 10, 4 on a Pixel 9 and all 8 on a Galaxy S25 Ultra and a Tab S10+. So the A16 gets 8 threads, and 2 for a step of a single token, which take less time for it (numbers below). Which cores they run on is left to Android. What Android allows is looked at before every step: an app that is not on screen loses half of its cores on the S24 Ultra (below), and threads without a core hold up all the others. A thread count set by hand replaces the first number, not the second.
- **Prompts are read beside the replies**, a part in each step within `readStepMs` (300 ms), so a long document does not freeze everyone. A key that already had more of the phone than all who are being written to, an agent with a pile of documents, gets what should fit in `writeStepMs`, and room for 16 tokens a step at least, so that it still gets on.
- **Conversations stay in memory** in pages found by the page before and the exact tokens, as in vLLM, though by comparison and not by hash. The oldest unused go first. LFM2 can only resume where a copy of its state was kept: the end of each prompt, every 8 pages of a long one, and the newest page of a reply.
- **Pages are never shared between API keys.** The time to a first token would tell one key what another had asked.
- **Fairness is between keys, not requests.** Every key's first request comes before any key's second. The same goes for reading prompts. The firsts are read in the order of how long their key has waited for its turn, how long they take to read and how much more of the phone their key already had. One that was begun is read to its end: in turns of a slice each, everybody's first word would come with the last one's. Those that take less than what is left of the one being read do not wait for it. They come before it in up to half of what is read in a step, the shortest first, so a question does not sit out the documents of others and the documents still get on.
- **Short memory pushes out the newest**, whose text is read again once all of it fits. The longest served is never pushed out by newer ones, or it might never end. Between two models it is the request that was sent later that gives way.
- **Heat turns nobody away before Android says `CRITICAL`.** At `SEVERE` the phone lowers its own clocks, steps take longer, and the 400 ms target puts fewer replies in each. At `CRITICAL` requests in a shared model stop where they are and go on when the phone is cooler, or end once the pause took as long as a request may (ten minutes unless set otherwise); one that has a model to itself ends; new ones are refused, and those that had not begun wait in the queue for their usual time. At `SHUTDOWN` the paused ones end too. A phone can go on at `CRITICAL`, and two did for 8 of 10 minutes (below, measured without this rule). The maintainer chose to pause there (2 January 2027): one skin sensor read 50 °C, a served phone may be in a hand or on a bed, and some phones may never report `EMERGENCY`.
- **New requests are taken in between steps, a few at a time.** Turning a long document into tokens takes the phone's compute lane. Once 50 ms have gone to that, the next step comes first; one long text can still take longer than that by itself. Keys take turns there too. Before, sixty documents that came at once held up everyone who was being written to.
- **One that does not fit lets smaller ones pass, for 10 seconds.** After that it holds them back, and takes the memory of later requests of other models, or it would wait as long as short ones keep coming. vLLM and SGLang stop at the first for which there is no memory.
- **Users of two models are served at once if both fit in memory**, a step of each in turn. The setting for how many models to keep in memory is about those nobody is using. What conversations hold counts as taken. A model that does not fit beside the busy one waits until that one's replies are done; after 10 seconds nobody new is taken ahead of it. Until a model was opened once, its name (`-shared-`) says whether it can share; one that does not say so waits for its turn the first time.
- **No cap on replies at once.** What does not fit in a step waits its turn. A request for a model that holds one conversation is refused at once when its estimated wait is longer than `queueTimeoutMs`.
- **A key's limit is charged as steps are computed**, by its share of each. A key near its limit cannot start many requests at once and overspend.

## Next to vLLM, SGLang and llama.cpp

Read in their code on 2026-12-30 (vLLM `4fd2e10`, SGLang `f46066d`, llama.cpp `533fce6`), and checked against it a second time by Codex. All three compute many requests in one step and let others join between steps; so does this. The table gives what each does by default or in short; most of it can be configured.

| Question | vLLM | SGLang | llama.cpp server | Here |
|---|---|---|---|---|
| How much goes into a step | At most a set number of tokens, running requests first | A set size for parts of a prompt, optionally adjusted, beside other budgets | At most `n_batch` tokens, for 4 slots unless set | What should fit in a set time, by what steps cost on this phone now |
| Finding a known beginning | Blocks by a chain of hashes | A radix tree | A free slot with a similar enough prompt, else the one unused longest; saved prompts | Pages by the page before and the exact tokens |
| Several that begin alike, sent at once | A later one finds the blocks that are done by then | Those that share a beginning with one ahead of them are put further back | One can wait for another that is being read, and share its beginning | One is read to its end, the others look again at each step |
| Models with a state (LFM2, Mamba) | Copies of the state at points of the prompt | Copies of the state, optionally in 8 bits | Up to 32 checkpoints a slot | Copies at the end of a prompt, every 8 pages, and the newest page of a reply |
| Memory full | The last to start, or the lowest priority, goes back to waiting and is computed again | One chosen by how long its reply and prompt are goes back to waiting | The newest that can be is paused and computed again | The last in line goes back and is computed again |
| Order | First come, or a given priority | A choice of policies: first come, longest known beginning, shortest prompt, waiting time against length | First come | Every key's first request, then waiting time, length and what the key already had |
| Keeping users apart in the cache | By `cache_salt`, if the caller sends one | By `extra_key` or `cache_salt`, likewise | Not by API key, in the paths read | Always, by API key |

Where: `scheduler.py`, `kv_cache_utils.py` and `single_type_kv_cache_manager.py` in vLLM; `planner.py`, `schedule_batch.py`, `radix_cache.py` and `mamba_checkpoint_pool.py` in SGLang; `server-slot-sched.cpp` and `server-context.cpp` in llama.cpp.

What was taken: a batch that changes at every step and copies of the state (all three), pages with a chain of parents and computing again instead of swapping (vLLM), waiting time against length (SGLang).

What was left out, and why:

- **A fixed token budget and a fixed number of slots.** The phone and the tablet of our study read a prompt at 104 and 157 tokens a second, and a phone slows down as it warms. A set time follows that; a set number does not.
- **The longest known beginning first.** It favours whoever is already in a conversation over a new user. SGLang limits that with a bounded window and with age; here the order starts from the key instead.
- **Giving reading all that the writers leave of a large step.** vLLM serves the running requests first and then reads with what is left of its token budget. Here the time for writers can be used up by them, and then a question is read only 16 tokens a step. That is what made people beside busy clients and documents wait longer with 400 ms (below). A larger share for reading was tried in the simulation only, where it made whole replies much later, and was not taken.
- **A tree of prefixes.** Pages that know the page before them find the same beginnings to within a page of 16 tokens, with a map.
- **Sharing the same beginning between API keys.** The text a chat template puts before the first message could be shared safely, as nobody wrote it. It is 30 tokens with Llama 3.2, of which one page of 16 is whole, and 4 or fewer with Gemma 3, Qwen3 and LFM2.5: too little for another rule in the one place that keeps users apart. An app that gives each of its users a key pays more, since its instructions are read once for each. With one key for all of them they are read once, but its users then share one turn. An owner's choice to let some keys share would solve that. It is not built.
- **Moving conversations to flash.** What users wrote would then be on the storage. It could pay for long conversations, and was not measured.
- **Drafting tokens ahead (speculative decoding).** It pays where a further token in a step is nearly free, as on a GPU. Here it is computed: a guess costs about what another person's token does. Replayed on 1,343 chat replies and 52 summaries of Llama 3.2 1B, with guesses taken from the text itself (no second model) and the step times of the S24 Ultra and the A16, it gave one person 10 to 22% more with two tokens guessed at a time. From four people up it gained nothing at best and cost up to 36%, more with longer guesses. An estimate from measured step times, not a run on a phone; text that repeats itself more, such as code being edited, may do better.

None of the three schedulers has a fair share for each user, as far as we and Codex found: they rank requests. That is the main thing added here, because a phone has no gateway in front of it to do it.

Running llama.cpp itself on the phone in place of this would need every model as GGUF beside the ExecuTorch files. On the CPU it was not faster with many users (below). Its GPU server is not judged yet: the runs so far had a setting that slows it down.

## What was removed or replaced

| Was | Now |
|---|---|
| One conversation per model, lost when another key's turn came | Every conversation that fits in memory |
| A whole reply, then the next request | All of them in the same step |
| 16 waiting requests in all, 4 for each key | 256 and 128; for a model that holds one conversation, a request is also refused when its estimated wait is longer than the timeout |
| 120 s in the queue | 300 s |
| A limited key's reply cut off after 60 s while others wait | It gives up its place for a while and then goes on. Once the key's time is used up, one of its replies goes on and the others end where they are |
| The whole duration of a run charged to its key | Its share of the steps |
| One file for each window (2k, 4k, ... 32k) | One file |
| New requests refused at `SEVERE`, the running one ended at `CRITICAL` | Serves on through `SEVERE`; pauses at `CRITICAL`, ends at `SHUTDOWN` |

What stays: API keys, each key's limit, the battery floor, a bounded queue, and the old path for exports that hold one conversation, GPU and NPU builds included.

## What was measured

### On five devices

From the study "Phone as a Server", 2026-12-31, which is still running: one session for each row, some from a warm start, so read the numbers as interim. Pixel 9 and 10, Galaxy S24 Ultra, S25 Ultra and Tab S10+; Llama and Qwen on all five, Gemma on the three Galaxys. Chat questions from ShareGPT, every program an app on screen, conversations in 8 bits, each engine with the thread count that suited it best on that phone. The weights are 4-bit in both engines and not the same.

**Shared steps against one reply at a time, and against llama.cpp's server on the CPU** (tokens a second, times as many, lowest and highest of 13 sessions):

| Clients | Against one at a time | Against llama.cpp, CPU |
|---|---|---|
| 1 | 0.88 to 1.07 | 0.86 to 1.86 |
| 2 | 1.22 to 1.84 | 0.98 to 1.55 |
| 4 | 1.54 to 3.17 | 1.01 to 2.35 |
| 8 | 2.08 to 3.67 | 1.01 to 1.94 |

**Ten minutes with 8 clients**, Llama, no heat rule. The clocks fell to as little as 31% and the phones went on:

| Device | Tokens/s | One at a time | llama.cpp, CPU | Minutes 6 to 10 against minute 1 | Highest status, skin |
|---|---|---|---|---|---|
| Galaxy S25 Ultra | 144 | 52 | 89 | 80% | `CRITICAL`, 45.6 °C |
| Galaxy Tab S10+ | 134 | 43 | 87 | 99% | `SEVERE`, 44.4 °C |
| Pixel 10 | 81 | 22 | 48 | 81% | `LIGHT`, 40.7 °C |
| Galaxy S24 Ultra | 72 | 35 | 54 | 86% | `CRITICAL`, 45.9 °C |

**With the rule that ships, the two Ultra phones would have paused in these runs**: they were at `CRITICAL` for about 8 of the 10 minutes. What the pauses cost was measured on the S25 Ultra only, in seven minutes of more requests than it can finish: 162 tokens a second with the rule against 163 without it (Llama), and 164 against 196 (LFM2.5, where the run with the rule also began warmer). On the S24 Ultra, and for ten minutes of 8 clients, it has not been measured.

Over all sessions of the study so far the devices were at `CRITICAL` for 104 minutes and never reached `EMERGENCY`. The hottest skin was 50.1 °C, on the S24 Ultra with one reply at a time. (Highest values and times are from the phones' own readings every few seconds, not from an outside thermometer.)

**What to do when more comes than the phone can do.** Seven minutes of the same arrivals, about 1.3 times what the phone finishes, one run for each rule. "In time" is a first word within 2 s and then 100 ms a token:

| Rule | Tab S10+: tokens/s | In time, of 280 | Refused | S24 Ultra: tokens/s | In time, of 229 | Refused |
|---|---|---|---|---|---|---|
| None | 116 | 11 | 0 | 76 | 4 | 0 |
| Refuse at `SEVERE` (as 0.1.6) | 83 | 32 | 168 | 76 | 7 | 117 |
| Pause at `CRITICAL` | 114 | 11 | 0 | 76 | 4 | 0 |
| At most 8 replies at once | 106 | 13 | 21 | 72 | 12 | 28 |

Refusing at `SEVERE` turned away more than half and still kept few in time. Neither came to `CRITICAL` in these runs, so the third rule did nothing. Arrivals of the last 30 seconds are left out. With no rule the wait grew while the heat stayed at `SEVERE`, so a heat rule does not cure it. Whether a shorter queue helps is being measured; until then the queue stays as it is. On an emulator told to be at `CRITICAL`, eight clients went from 201 tokens a second to none, a new request was refused with a retry time of 60 s, and all eight replies went on to their full length once it was told `SEVERE` again; told to be at `SHUTDOWN`, it ended them.

### Limits looked for and removed

Codex was asked for limits still in the path of many users until it named no new one in the engine, and a simulated crowd showed two more. What has a time below was measured with the real engine on a Mac (Apple M5, 4 threads, 2026-12-31), which is several times faster than a phone. The app ran on the emulator too, where 20 people beside 8 documents waited 0.9 s at the median and 15 s at worst, and on two phones ([below](#later-on-two-phones)).

| Limit | Before | Now |
|---|---|---|
| A document whose turn had come was read to its end before anyone else's question, and with a document each from several keys, one after the other. Those that waited to be read took the places of people who could be written to | 20 people chatting beside 8 others with a document of 6,000 tokens each: first word after 19.6 and 1.4 s at the median, 182 and 142 s at worst (two runs) | 0.5 to 1.5 s at the median, 2.5 to 21 s at worst (seven runs), and 40 to 58 replies to people in place of 41 and 35 |
| One model at a time, though two fit | Four clients on each of two shared models for a minute: 208 and 201 replies, the slowest after 14 s | 226 and 241 replies in turns with those, the slowest after 6 s. The first request for the second model waited 16 s, once: until a model was opened, only its name says that it can share, and these were not named so. The median rose from 1.1 to 1.4 s to 1.3 to 1.9 s |
| All waiting requests were taken in before the next step | 60 documents of 6,000 tokens at once: the longest pause in any of four replies was 1.44 to 1.55 s (three runs) | 0.38 to 0.48 s, and 0.52 s in a run apart |
| A prompt too large for the memory that is free held back all behind it | In a test, a short question waited until the long reply before it and the document were done | It passes. The document itself is done later, 35 s against 26 s with the old rule in that test |
| Unloading a model, or making room for a third one, waited for the replies of all the others | Until all were done | It waits for those of the models that are in the way |
| One model was kept in memory when nobody used it, also with a thread count of one's own | Users of two models who take turns waited for a load each time. In the study on five phones a request that needs one waited 2.5 s at the median and 7.2 s at worst, against 0.2 s | Up to three, as far as the phone has memory. On two phones, six turns between two models: 0.5 to 1.0 s each, none loaded again |
| For each key 16 replies were remembered, and 32 keys in all. Without them Qwen3's history is not recognised | 45 users in their third turn: first word after 12.7 and 13.5 s at the median. One key with 24 conversations: 6.7 s | 6.6 and 6.5 s; 2.4 s. A million characters for each key, eight million in all |
| A step had to fit in the set time, however slow the phone | Where one reply alone takes that long, one was written to at a time | At least twice what one alone takes, so there are always several |
| Steps beside a very long document took longer and longer: the further it is read the more each of its tokens costs, and that was taken for a cost every step has | Real step times of Llama 1B on the Mac, a document of 40,000 tokens: with 11,000 of them read, a step beside a reply was allowed 1.3 s. On the emulator another client's reply came at 0.4 tokens a second once 17,000 were read | 0.3 s, when the new rule is given the same step times. The crowds in the simulation are served as before |
| Memory for conversations was a share of all the phone has | Android killed the app on a phone with 3.5 GB after 12 and 13 minutes | It follows what the phone has left, looked at once a second. On that phone the app was still serving after 16 minutes, when the test ended |
| What a key had of the phone counted against its next question without a bound, for as long as other requests waited | Twenty minutes on an emulator with 3 GB, 20 clients who never pause on ten keys, ten people and 32 documents of 3,000 tokens: first word after 22 and 27 s for the slowest twentieth, 160 and 150 s at worst (two runs) | At most 10 s of the phone's time count: 5.3 and 2.8 s, 23 and 14 s at worst (two runs, in turn with those). As many documents were read as before |
| A request ended ten minutes after it was sent, however little of the phone it had by then. The more people, the shorter a document or a reply could be. vLLM, SGLang and llama.cpp have no such limit unless one is set | In the simulation, an hour with 96 documents of 3,000 tokens beside 30 and beside 20 people: 14 and 27 were answered. When the agent sent the others again, all were, after 221 and 105 repeats | Ten minutes of the phone's own time, its part of every step: all 96, none sent again. People's first word came after 36 and 4.1 s for the slowest twentieth, as with the repeats (35 and 4.2 s); it was 14 and 2.6 s when the other documents were given up |
| One reply for each request: `n` above 1 and several prompts in one completion were refused, which vLLM, SGLang and llama.cpp accept | Eight replies to a prompt of 1,096 tokens, asked for one after the other: 19 to 23 s | Each reply is a request of its key like any other, up to what a key may have at once (32). Eight in one request took 12 to 13 s, and the prompt was read once |
| The wait was estimated as if requests were served one after the other, for every model | After one prompt that took five minutes, an idle server refused six of ten short questions sent together, and any request for three replies | No estimate for a model that serves many. vLLM and SGLang refuse by number too, of requests or, in vLLM, of tokens still to be read, and only when told to; llama.cpp queues them all. The number waiting and the time without a place still have their limits |
| A reply was remembered as it was written only if the model had ended it itself. One conversation in memory could not be gone on from otherwise | Qwen3 without reasoning, a reply cut off by `max_tokens`: the next turn found 16 of its 107 tokens in memory and read the rest again | Any reply with text in it, for a model that serves many: 80 of 111 |
| 32 requests at once for a key. An app with many users often has one key for all of them | On the Mac, OpenAI's client with its own two retries: of 128 questions sent at once 75 were answered, and of three keys with 128 each 136 of 384 | 128 for a key, and no more waiting than there is room left in the queue. All 128 and all 384 are answered, and another user's first word took 0.4 s all the while, as before |
| Prompts were read by age, with a small debt for a key that had much | Simulated: 20 people, and one key that sends 128 questions at once. The slowest twentieth of the people's first words came after 186 s, the last after 396 s | Every key's first prompt before any key's second, by how long the key has waited for its turn: 8.5 and 14.5 s. The busy key's own answers take a third longer |
| A request was put in line by the length of its whole text, though most of a conversation is in memory | Llama 1B on the Mac, a short new line in a chat of 1,250 tokens while ten others each had a new text of 940 tokens read: first word after 34, 48 and 49 s, as if the chat had to be read again. In the simulation, some had waited so long that their pages were given away meanwhile, and then it did have to be | By what is left to read: 1.5, 1.7 and 2.0 s. The last of the ten had its first word after 50 to 53 s, against 37 to 51 s before. Simulated, 60 people who go on chatting: the slowest twentieth of the first words after 31 s in place of 45 s; 100 people: half of them after 19 s in place of 41 s |
| As many were written to at once as could each have a token in 200 ms; the others waited for a place | 60 people who chat, one thread of the Mac: first word after 6.9 and 5.8 s at the median (two runs) | 400 ms: 2.6 and 3.5 s. It costs people beside documents something, see below |
| 64 stored responses for `previous_response_id`, for all keys together | One busy key pushed out those of all others, who then got an error | 64 for each key; past 16 MiB in all, the key that holds most loses first |
| The ninth browser that signed in ended the session of the first | | 64 browsers |
| The browser chat gave up five minutes after sending, though the queue alone may take that long | | It gives up when the phone has sent nothing for five minutes; a phone that works sends a sign every five seconds |

Faults found on the way, each with a test now: a model was closed and loaded again whenever the last client left before its reply was done; a second model could be loaded into memory that conversations held; a request for another model could be forgotten until the next one came; stopping while paused gave the wrong reason.

The rule for reading was chosen in a simulation of eight loads, 300 seconds and six random seeds each, with what steps cost on that Mac:

| Load | | First word, median | 95 of 100 | Worst | Replies to people | Documents done, after (mean) |
|---|---|---|---|---|---|---|
| 20 people, 8 keys with a document each | before | 2.3 s | 104 s | 167 s | 301 | 19 of 48, 233 s |
| | now | 1.5 s | 7.0 s | 13 s | 565 | 22 of 48, 211 s |
| 20 people, one key with 32 documents | before | 0.8 s | 9.8 s | 19 s | 757 | 5, 198 s |
| | now | 0.8 s | 4.2 s | 8 s | 791 | 18, 188 s |
| 40 people, a new key with a document every 20 s | before | 19.1 s | 53 s | 84 s | 678 | 0 |
| | now | 6.4 s | 26 s | 56 s | 847 | 17, 213 s |
| 30 people who never pause, one document | before | 1.0 s | 10.1 s | 16 s | 1,386 | 6 of 6, 131 s |
| | now | 0.8 s | 11.0 s | 19 s | 1,374 | 6 of 6, 140 s |

The last load is where it costs something. Without documents, and with documents alone, nothing changed. The bound on what a key had came later and leaves these loads as they are, within about 3 s at the worst. With short memory, 20 who never pause, ten people and 32 documents, the slowest twentieth waited 49 s in place of 77 s, for 49 documents done in place of 60.

**How many are written to at once** was then decided by a limit of its own, 400 ms in place of the 200 ms that reading beside writers keeps to. In a crowd each reply is written slower, and fewer wait for a place. What was measured, each build once per pair:

| Load | | First word, median | 95 of 100 | Whole reply, mean |
|---|---|---|---|---|
| 60 people who chat, one thread of the Mac, 200 s, quiet machine, two pairs | 200 ms | 6.9 and 5.8 s | 47 and 45 s | 47 and 49 s |
| | 400 ms | 2.6 and 3.5 s | 34 and 34 s | 47 and 52 s |
| People beside 20 clients who never pause and 32 documents, emulator with 3 GB and two cores, 9 and 7 minutes | 200 ms | 1.2 and 1.2 s | 2.4 and 3.0 s | 37 and 41 s |
| | 400 ms | 1.2 and 1.4 s | 4.5 and 5.2 s | 38 and 43 s |
| 50 people at the same moment, four threads of the Mac, two pairs | both | the same | the same | the same |

Two more pairs of the first load were taken while the Mac was busy with other work. In one the first word came after 12.1 s with 200 ms and 2.2 s with 400, in the other after 6.9 and 6.4 s, with 95 of 100 within 48 and 56 s. In the second load the first word came later with 400 ms, after 1.9 s in place of 1.4 on average; with the requests of both builds shuffled, a difference as large came up in 0.7% of 20,000 tries. The cause is in how a step is filled: once those who are written to take up the 400 ms, a question is read 16 tokens a step, and each step takes longer. The value stays at 400 because the gain in the crowd is larger than that loss. It was not measured on a phone.

More at once also hold more memory, which is what once ended the app on an A16. In the four runs on the emulator never less than 413 MB stayed free with 200 ms and 425 MB with 400, no request failed, and Android ended neither.

**The simulation is no guide for this limit.** With what a step costs on one thread of the Mac it has the first load get worse with 400 ms, 34 s at the median in place of 23, where the real server got better; and it has the second load get better, where the emulator got worse. What it said of an A16 was therefore left out here. The same simulation chose the rule for reading in the table before this; what that rule does for people beside documents was also measured with the real engine, in the first row of the changes above.

What is left, and why:

- **A model's name decides until it was opened once** whether it can be loaded beside a busy one. Published files will carry `-shared-`.
- **More than the phone can read.** 32 documents of 3,000 tokens sent at once are half an hour of reading on a slow phone, and the last one waits that long. Refusing some at the start would need a guess of the time that is left, which would also turn away some that make it.
- **Small cores where they are half or fewer.** They are left out by the rule above. That costs little: in the study's sessions of four minutes, one for each phone and model, the S24 Ultra, the Pixel 9 and the Pixel 10 kept 95 to 104% of their speed without their slowest cores. (In the first seconds on a cool phone the engine by itself was even faster without them: 172 tokens a second for 8 replies on a Pixel 10 against 144 and 140, 222 against 210 and 199 on an S24 Ultra. In the app, hot, 8 threads wrote a tenth less than 6 there.)
- **A place to be written to.** In a crowd on a slow phone most of what people still wait for is one. There each already gets about three tokens a second (60 people on one thread of the Mac), and more at once would make that slower for all.
- **One estimate of a step's time for reading and writing.** Over some 1,370 steps the real time was 1.01 times the guess at the median and 0.88 to 1.12 times for four steps in five (Llama and LFM2.5); the worst took 2.1 times the guess.
- **One step at a time on the processor**, and a model that holds one conversation has the processor alone while it answers. Such a file cannot do more. Two models that compute at the same moment, on two threads each, wrote as much on the Mac as two that take turns on four: 1.05, 0.97 and 1.01 times at the median with 1, 4 and 8 clients on each, six alternating pairs of 12 seconds. The pairs were far apart (0.2 to 1.9 times), so this shows no large gain, not that there is none. A phone's cores are not alike, and it was not tried on one. Loading a model holds up everyone for as long as it takes.
- **Documents need a place too, once all are taken by writers.** Reading them regardless was tried only in the simulation, which was wrong about a limit like this one (above): with 40 people the worst first word came after 110 s in place of 56 s, and everyone was written to more slowly.

Found on the way: **a client that leaves is noticed within a second, but not if its request said `Connection: close`** (Python's `urllib`, some proxies). Then the phone goes on for it: 36 s until the last of five streamed requests ended, and of five that were not streamed all were still going after 77 s. The cause is in Ktor, whose newest version has it too, and 0.1.6 has it as well.

### When a file or a reply is wrong

**A damaged model file** is refused with a message, and the others go on. A file says how large its own layers are, and the operators used to believe it. Now the operators check the numbers, sizes, types and layouts they are given before they touch memory, and ExecuTorch checks the program before it follows it (`EXECUTORCH_ENABLE_PROGRAM_VERIFICATION`). `tools/executorch/shared/check_damaged.py` makes the damaged copies. Of 27 with one thing wrong in SmolLM2, 32 in LFM2.5, and 300 with random bytes changed in the program, none crashed and AddressSanitizer saw none reach outside memory (only our own code is built with it, not ExecuTorch); without the checks 36 of 100 random copies crashed. In the app on an emulator, such a model ended the process before, with the replies of everyone.

What is left: a file that is sound in form can still end the process, by damage we did not try or on purpose, by calling one of ExecuTorch's own operators wrongly or by asking for a result to be written into the read-only part of the file. The app then does not load that model again until it is asked to.

**An error in one reply** ends that reply alone. Three things used to end all of them: a token without text or a tool call that cannot be read, a result that is not a number, and a prompt with a token the model does not have (in Gemma 3 the text `<image_soft_token>` is enough). After a result that is not a number nobody new goes on from that reply's pages (a request that already shares some of them goes on, and ends the same way if they are at fault), and the model is opened again for the next request that finds nobody served. An error of the whole step still ends everyone that model serves, because nobody can vouch for the pages it wrote.

### The first look, on one phone

Galaxy S24 Ultra (Snapdragon 8 Gen 3, Android 16) at Google's device lab, 28 minutes on 2026-12-31, Llama 3.2 1B with the same GPTQ weights in both builds. One phone, one model and short runs, some of them hot: read it as a first look.

**The engine alone**, cool, with 512 tokens of history. Four replies at once give 3.3 times the tokens of one and hold each other up little; at sixteen a token takes nearly three times as long.

| Replies at once | Tokens/s | Against one | Slowest tenth of steps, from |
|---|---|---|---|
| 1 | 55 | | 22 ms |
| 4 | 179 | 3.3 times | 26 ms |
| 8 | 217 | 4.0 times | 43 ms |
| 16 | 265 | 4.8 times | 62 ms |

**The app on screen**, clients as in the emulator table below, 25 seconds a level (the first run with 4 clients: 15).

| Build | Clients | Tokens/s | First word (median) | Tokens/s each | Refused because of heat |
|---|---|---|---|---|---|
| New | 1 | 41 | 0.6 s | 60 | 0 of 8 |
| New | 4 | 127, 115 | 0.6 s | 40, 38 | 0 of 15, 3 of 23 |
| 0.1.6 | 4 | 35 | 8.2 s | 52 | 0 of 14 |
| New | 10 | 98 | 0.7 s | 15 | 10 of 39 |
| New | 24 | 95 | 0.9 s | 9 | 48 of 93 |

With four clients that is 3.2 to 3.6 times the tokens. At 1 and 10 clients there is no comparison: 0.1.6 had its turn straight after the new build had heated the phone, and refused everything.

**Off screen the app has 4 of the 8 cores** (0, 1, 5 and 6), behind the launcher as with the screen off. There the first build gave 18 tokens a second to one client and 18 to four (0.1.6: 21 to one), and 43 to four with the screen off. It ran more threads than it had cores. In the engine alone, held to those four cores and one run after the other, 4 threads wrote 104 tokens a second, the default 70 and 6 threads 62. The engine now follows the cores it may use. On an emulator with 2 of 4 cores that gives 11 to 18% more, and nothing changes with all of them. What the phone does with it is [below](#later-on-two-phones).

**Heat.** Eight replies without a pause, from a phone already warm: 184 tokens a second at first, 140 after a minute, 120 after two and a half, when Android called the heat critical (skin sensor 45 °C). Severe, at which this first build still refused new work, came within 30 seconds. On two middle cores alone the same work ran at 42 tokens a second while the phone cooled to 40 °C. The refusals in the table above come from that rule, which is gone since.

### Later, on two phones

Google's device lab, 2026-12-31, Llama 3.2 1B, one phone each. The last run on the A16 has everything but the rule on a request's own time, which came after it. The ones before it lack what came last in the table above: the memory rule in its final form, the bound on what a key had, the remembered replies, and the limits on browsers and stored responses.

**Galaxy S24 Ultra, the app behind the launcher**, both builds on the same phone, 30 seconds a level:

| Clients | 0.1.6: tokens/s | First word (median) | New: tokens/s | First word (median) |
|---|---|---|---|---|
| 1 | 22 | 1.0 s | 28 | 0.7 s |
| 4 | 10 | 32.8 s | 71 | 0.8 s |
| 10 | 30 | 30.3 s, one failed | 39 | 1.2 s |

**The engine as it is now, on an S24 Ultra, the app on the screen** (2027-01-01, twelve minutes, no crash):

| | Result |
|---|---|
| One reply; eight at once, phone cool | 64; 237 tokens a second |
| One person beside a key that sends 32 questions at once | first word after 1.0 s at the median and at worst; all 32 answered in 16 s |
| A short new line in a chat of 1,250 tokens, while six others each have 940 tokens read | first word after 1.1 and 1.2 s; 13.8 and 14.5 s in the build before requests were put in line by what is left to read |
| Eight replies of 600 tokens at `SEVERE`, on 6 threads as set by itself | 135 and 135 tokens a second |
| The same on 8 threads | 122 and 122 |
| The same on 6 threads tied to the large cores | 143, 137 and 136, the first right after `SEVERE` began |

**What Samsung does to an app that is not on the screen.** Eight replies without a pause, the same app and phone:

| Where | Heat status | Tokens/s |
|---|---|---|
| On the screen | none | 205 to 229 |
| | `LIGHT`, `MODERATE` | 167 to 179 |
| | `SEVERE`, skin 42 °C, for two minutes | 142 to 154, steady; one reading of 204 |
| Behind the launcher | none | 102 to 105 |
| | `LIGHT`, skin 38 °C, after half a minute | 27 to 35 |

Behind the launcher it has 4 of 8 cores. Once the phone is a little warm and the app has computed for a while, Android's group for it changes from `/moderate` to `/abnormal`, and the phone freezes it again and again: a compute thread was stopped in 33 of 100 looks, at unchanged clocks. When the phone has cooled, that ends. Nothing in the app got around the four cores: threads tied to a core each, a higher priority and Android's performance hint gave 88 to 103 tokens a second against 102 to 104 without. **So a phone that serves many should have ExecuServe on its screen.** The app does not keep the screen on by itself.

**Threads on a Galaxy A16 5G, the app on the screen** (2027-01-01, 18 minutes, Llama 3.2 1B; 2 of its 8 cores are large). Ten rounds of each, in changing order, tokens a second:

| | 2 threads, as ExecuTorch chooses | 2 threads, kept to the large cores | 8 threads |
|---|---|---|---|
| Eight replies at once | 48 (44 to 50) | 49 (46 to 51) | 59 (46 to 65) |
| A prompt being read | 64 | 64 | 80 |
| One reply | 19.3 | 19.3 | 16.8 |

So it has 8 threads now, and 2 for a step of one token. That this changes no result was checked on an emulator, with a library that takes one of its four cores for large. The rule as it is now has not run on an A16 itself.

**Galaxy A16 5G, 3.5 GB**, behind the launcher: 17 tokens a second for one, 53 for four and for eight at once. Eight questions got the replies they get alone, in 7.7 s together against 26 s one after the other. With two times ten clients who never pause and people beside documents, conversations kept in memory grew until Android killed the app after 12 minutes. Bounding them by what is free above Android's own threshold (131 MB) was not enough: at 150 MB left a third of the app was swapped out, and it was killed after 13 minutes. Now twice the threshold stays free. On an emulator with 3 GB, 45 different texts of 3,000 tokens left 427 to 437 MB free from the thirteenth on, where the version before went down to 339. The load that ended the app on the A16 ran there for twenty minutes, four times: never less than 411 MB free, and the app went on.

The build of that afternoon then had that load on an A16 for 16 minutes, until the phone had to be given back:

| On the A16 | Version before | Build of that afternoon |
|---|---|---|
| Android killed the app | after 13 minutes | no |
| Memory left at the least | 121 MB, still falling | 237 MB; between 240 and 389 MB from the eighth minute on |
| The app's memory swapped out at the most | 502 MB | 205 MB, 98 MB at the end |
| Short questions answered | 144, then none | all 195 |

It is one run on one phone, and says nothing about hours. That load, 30 people and 16 documents of 2,000 tokens, is also more than this phone can serve well: the first word came after 6 to 13 s at the median and 175 s at worst, and 12 of the documents ended ten minutes after they were sent, a rule that is gone since.

### On an emulator

Android on four virtual cores of an Apple M5, which it shared with the load generator. ExecuServe 0.1.6 with the published `q8kv` 4k file against this engine with a shared export of the same GPTQ weights, 2026-12-30. Each client has its own key and holds one conversation after another without pausing, up to 256 tokens a reply, 40 seconds a level, the two builds in turn, one sweep. The rule for keys that read a lot (above) came after this table and before the tests below it.

| Model | Clients | Tokens/s before | now | First word (median) before | now | Refused before | now | Tokens/s each, now |
|---|---|---|---|---|---|---|---|---|
| Llama 3.2 1B | 1 | 76 | 72 | 0.10 s | 0.09 s | 0 of 32 | 0 of 28 | 82 |
| Llama 3.2 1B | 4 | 47 | 152 | 14.0 s | 0.15 s | 0 of 14 | 0 of 42 | 44 |
| Llama 3.2 1B | 10 | 52 | 168 | 24.0 s | 0.21 s | 0 of 24 | 0 of 56 | 18 |
| Llama 3.2 1B | 24 | 56 | 228 | 35.2 s | 0.32 s | 56 of 89 | 0 of 82 | 10 |
| Gemma 3 1B | 1 | 69 | 78 | 0.09 s | 0.07 s | 0 of 35 | 0 of 37 | 95 |
| Gemma 3 1B | 4 | 60 | 186 | 5.9 s | 0.11 s | 0 of 25 | 0 of 64 | 55 |
| Gemma 3 1B | 10 | 62 | 181 | 16.3 s | 0.16 s | 0 of 34 | 0 of 80 | 20 |
| Gemma 3 1B | 24 | 63 | 224 | 24.4 s | 0.29 s | 56 of 97 | 0 of 108 | 10 |
| Qwen3 1.7B | 1 | 37 | 38 | 0.18 s | 0.16 s | 0 of 27 | 0 of 27 | 46 |
| Qwen3 1.7B | 4 | 28 | 82 | 6.4 s | 0.24 s | 0 of 21 | 0 of 50 | 25 |
| Qwen3 1.7B | 10 | 33 | 96 | 21.4 s | 0.36 s | 0 of 28 | 0 of 57 | 11 |
| Qwen3 1.7B | 24 | 37 | 110 | 34.1 s | 0.79 s | 56 of 93 | 0 of 76 | 5 |
| LFM2.5 1.2B | 1 | 55 | 55 | 0.14 s | 0.15 s | 0 of 44 | 0 of 49 | 74 |
| LFM2.5 1.2B | 4 | 41 | 122 | 3.7 s | 0.18 s | 0 of 38 | 0 of 98 | 37 |
| LFM2.5 1.2B | 10 | 43 | 130 | 12.1 s | 0.22 s | 0 of 38 | 0 of 112 | 14 |
| LFM2.5 1.2B | 24 | 49 | 140 | 20.4 s | 0.49 s | 56 of 107 | 0 of 128 | 7 |

- One client gets about what it got: 5% less to 14% more in total, a spread that single sweeps have anyway.
- Two more passes with the finished code, which reads documents one after another (above), and with the new engine first at each level, ran while the computer was slower, at about 40% and 60% of that speed. The gain stayed near that of the table (2.9 to 4.1 times the tokens a second from four clients up): 2.3 to 4.8 times in the first and 2.4 to 3.4 in the second. At 10 clients the second gave Llama 41 to 103, Gemma 32 to 109, Qwen 22 to 54 and LFM 30 to 72. None failed, and 0.1.6 again refused 56 at 24 clients. What did change is the first word with 24 clients, 0.8 to 6.6 s in place of 0.3 to 0.8 s: a slower machine takes fewer into a step.
- Before, no later turn of a conversation found anything in the cache once a second client was there. Now 65 to 87% of its prompt is there.
- People who pause for about 30 seconds between messages (Llama, rounded weights, 100 seconds a level): with 25 of them the first word took 24.4 s before and 0.18 s now. 50 people waited 0.26 s, 100 waited 1.6 s, and 200 waited 40 s, none refused. So this emulator carries somewhere between 50 and 100.

**Everyone at once.** Llama 1B on the Mac, four threads, each person with a key of their own: all send a question in the same moment and go on with a second turn, 40 tokens a reply. With 50, 100 and 200 people every reply arrived. The first word of the first turn took 9, 16 and 34 s at the median and 24, 39 and 78 s at most; all together had 77, 99 and 101 tokens a second, against 24 for one person alone. In the second turn 68% of each prompt was still in memory. A phone is several times slower.

**The same crowd on llama.cpp's server.** Llama 1B on the Mac's processor, four threads and an 8-bit cache for both, llama.cpp 0.9.0 with a Q4_0 file. The crowd was run three times in changing order, the last row twice, there and back, with more else going on on the Mac. A first try at the crowd on the busier Mac had put this server behind: 17 and 22 s for the median first word against 10 to 15 s.

| | Here | llama.cpp, 16 slots | llama.cpp, 64 slots |
|---|---|---|---|
| 50 people at once: first word, median | 6, 6, 7 s | 8, 9, 10 s | 8, 9, 9 s |
| The last first word | 17, 18, 22 s | 21, 22, 23 s | 9, 11, 11 s |
| Half of them have their whole reply | 17, 18, 19 s | 14, 14, 16 s | 26, 28, 28 s |
| The last has the whole reply | 29, 30, 33 s | 31, 31, 34 s | 32, 34, 34 s |
| Their second turn, sent as soon as they have the first: first word, median | 4, 6, 10 s | 25, 26, 26 s | 6, 6, 6 s |
| Two turns of all 50 done | 38, 39, 48 s | 63, 66, 66 s | 52, 55, 55 s |
| One person beside an app that sends 128 questions at once: first word, median | 0.4, 0.4 s | 92, 129 s | 105, 149 s |

With 64 slots everyone is read first and then all are written to slowly, so nobody's first word is late. Here only as many were written to as could have a token in 200 ms, which is 400 ms since, and the others waited for a place: most began sooner, the last ones later, and the last whole reply came at about the same time as with either. With 400 ms the 50 at once were measured again here, without llama.cpp beside them: no difference, since all of them fit in a step with either. The last row is what turns between keys are for: llama.cpp serves whoever came first.

**People beside an agent.** Llama, 20 people who pause about 10 seconds, and one key that sends 32 documents of 6,000 tokens at once. The people's first word took 0.4 s (0.8 s for the slowest twentieth) and their replies came at 5 tokens a second. The agent waited 105 s for its first word. In the two slower passes it was 0.7 and 0.5 s (1.1 s for the slowest twentieth) and 4 tokens a second, and the agent had no answer yet when the test ended. Before the rule for keys that read a lot, the people's replies came at 3.3 tokens a second in the same test.

**Mixed models and limits.** Two shared models with four clients each, and a shared and a one-conversation model with six and three, for a minute each with one model in memory at a time: 240 replies, none failed, all the same as alone. The slowest took 18 s, because the phone reloaded a model whenever the turn passed (two shared models no longer do that, see above). A key with one minute an hour, sending eight requests at a time beside four others, was refused after 99 s, having written 65% of all tokens; the others went on.

**Long histories cost more.** With 16 replies at once a step takes 72 ms at 512 tokens of history and 128 ms at 6,144. Larger memory pages and other prefetch distances changed nothing here.

**The same answers, in what was compared.** Requests mixed at random give bit for bit the numbers they give alone (Llama, Gemma, Qwen and LFM, 12 requests each), and eight questions asked together through the app get the replies they get one at a time. Against the original weights at full precision, the shared files are about as close as the published ones: mean KL 0.227 and 0.230 for Llama, 0.321 and 0.308 for LFM, 0.236 and 0.205 for Qwen, over 500 to 700 tokens. Gemma was compared only with the original: 0.200, and 0.004 without quantisation.

**Documents of many people at once.** Six texts of about 1,900 tokens from six keys, on the Mac itself, three rounds against the same build reading in turns: the mean first word came after 23, 33 and 39 s in place of 34, 63 and 62 s, and all six were done after 43, 60 and 71 s in place of 38, 68 and 68 s. (The Mac slowed down between the rounds, for both.)

**Short memory.** On an emulator with 2.5 GB, 14 texts of about 3,200 tokens at once, some 45,000 tokens where about 24,000 fit: none failed, and the five compared gave the same reply as alone. Two models that need each other's memory are covered by unit tests only.
