package org.experimentalmachines.execuserve.engine

/** Every limit the engine enforces. Defaults are chosen for one phone serving as many clients as it can. */
data class EngineConfig(
    /** Requests waiting for a place, across all clients. A bound on memory: [queueTimeoutMs] is what tells a client that the phone is busy. */
    val maxQueued: Int = 256,
    /**
     * Requests one client may have waiting or running at once. An app with many users may have
     * one key for all of them. The others keep their turns, and a part of the queue: a client
     * that has more waiting than there is room left is refused, whatever this says.
     */
    val maxPerClient: Int = 128,
    /**
     * The text of all requests that wait or are served, in characters: a bound on memory, where
     * [maxQueued] only counts them. Eight of the largest requests the server takes in. Here too
     * a client may have only as much as it leaves free.
     */
    val maxPromptChars: Int = 33_554_432,
    /** How long a request may wait for a place before it fails. One that would clearly wait longer is refused at once. */
    val queueTimeoutMs: Long = 300_000,
    /**
     * How much of the phone's time a request may take. Not the time it waits for others: the
     * more people there are, the shorter a reply or a document could be. With a model to
     * itself that is the time since it began, in a shared one its part of every step.
     */
    val requestTimeoutMs: Long = 600_000,
    /** How long a request may be passed over by later ones: for a model that is already in memory, or for texts that fit where its own does not yet. */
    val maxAffinityWaitMs: Long = 10_000,
    /**
     * How long a reply may keep its place once others wait for one. A model that serves many
     * then lets it rest and goes on with it later. One that holds a single conversation cannot,
     * so there the reply of a client with a phone time limit ends, as `max_tokens` would end it.
     */
    val giveWayAfterMs: Long = 60_000,
    /**
     * How long one step of a shared model may take while replies are being written and a prompt
     * is read beside them, which is how long each of them waits for its next token: 200 ms is
     * five tokens a second, about as fast as people read. Where the replies alone take longer
     * ([crowdStepMs]), the prompt still gets a few tokens in every step.
     */
    val writeStepMs: Long = 200,
    /**
     * The same while a prompt is also being read: longer, so that a new request gets its first
     * word soon. Not for a key that had more of the phone than everyone who is being written
     * to: an agent with many documents reads them in the time the others leave.
     */
    val readStepMs: Long = 300,
    /**
     * How long a step may take by the number of replies written in it, which decides how many
     * are written at once; the others wait for a place. Longer than [writeStepMs]: a crowd has
     * its first words sooner, and its whole replies about as soon, though each is written slower.
     * People beside busy clients and documents have theirs somewhat later (docs/many-users.md).
     */
    val crowdStepMs: Long = 400,
    /**
     * Models kept loaded while nobody uses them, as far as they fit in memory: with one, users of
     * two models who take turns pay a load at every switch. Capped by the runtime's safe capacity,
     * which is one while Android is short of memory. Those that serve many are not counted while
     * they do: they take turns, a step each, as many as fit in memory.
     * ExecuTorch custom thread counts currently limit residency to one.
     */
    val maxResidentModels: Int = 3,
    /**
     * Memory the models in memory may take together, or null when the platform cannot say.
     * A load evicts the least recently used model until every resident's need and the new
     * one's fit; a model whose need is unknown is kept alone (ModelMemory.needFor).
     */
    val memoryBudgetBytes: Long? = null,
    /** Unload a model idle this long; zero keeps it until something else needs the room. */
    val idleUnloadMs: Long = 0,
    val defaultTemperature: Float = 0.7f,
    /** Reasoning on or off when a request does not say; null follows the template. */
    val defaultThinking: Boolean? = null,
    /**
     * New requests are refused from this heat on. Not at SEVERE: the phone lowers its own clocks
     * there and goes on. At CRITICAL it could go on too (a Galaxy S24 Ultra and an S25 Ultra wrote
     * 70 and 139 tokens a second for 8 of 10 minutes there), but skin sensors read 46 degrees, and
     * once 50, and some phones may never report more: too hot for a hand or a bed.
     */
    val stopAdmittingAt: ThermalLevel = ThermalLevel.CRITICAL,
    /** From this heat on nothing is computed. Requests served together rest where they are and go on once it is cooler; one that has a model to itself cannot, and ends. */
    val restAt: ThermalLevel = ThermalLevel.CRITICAL,
    /** From this heat on, those that rest end too: the phone is about to switch itself off. */
    val cancelRunningAt: ThermalLevel = ThermalLevel.SHUTDOWN,
    /** Refuse work below this charge while unplugged; zero never refuses. */
    val minBatteryPercent: Int = 0,
    /** How long a model's native load may take before the engine counts as wedged. */
    val loadDeadlineMs: Long = 600_000,
    /** How long a cancelled job's native call may keep the lane before the engine is wedged. */
    val wedgeGraceMs: Long = 30_000,
    /** How long one step for many requests may take, normally a second at most, before the runtime counts as wedged. */
    val stepDeadlineMs: Long = 120_000,
    /** Fragments buffered for a slow client before its request is cancelled. */
    val eventBuffer: Int = 4096,
    /** Jobs kept for the request log, of all clients: each is shown only its own. */
    val recentJobs: Int = 500,
    /**
     * Render an earlier reply with its reasoning when that turns a cache miss into a hit.
     * Off by default: Qwen3's own template drops reasoning from turns before the latest
     * question, so keeping it changes what the model reads. Within a tool loop (after the
     * latest question) the template keeps reasoning itself, and so does the ledger.
     */
    val keepReasoningInHistory: Boolean = false,
)
