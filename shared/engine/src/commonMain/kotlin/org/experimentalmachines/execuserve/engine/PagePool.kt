package org.experimentalmachines.execuserve.engine

/**
 * The memory conversations live in: pages of a [SharedSession], how many use each, and which
 * finished ones can be read again instead of computed.
 *
 * vLLM's prefix cache (vllm/v1/core/block_pool.py) with two differences. A full page is found
 * by the page before it and its exact tokens rather than by a hash, so two texts can never be
 * taken for each other. And a page of a model with a state is a place to resume from only when
 * the state was kept there too, as SGLang keeps checkpoints for its hybrid models.
 *
 * Pages are shared only below one [root], and each API key has its own: a key would otherwise
 * learn from the time of a first token what another key had asked.
 *
 * Not thread-safe; used only on the compute lane.
 */
internal class PagePool(private val session: SharedSession, private val budget: PageBudget) {
    init {
        budget.pools += this
    }

    /** One page. [state] is the model's state right after it, or -1. */
    class Block(val page: Int) {
        var users = 1
        var id = 0L
        var state = NONE
        internal var key: Key? = null

        /** When its last user left, in [PageBudget.leavings]. */
        internal var leftAt = 0L
    }

    internal class Key(private val parent: Long, private val tokens: IntArray) {
        private val hash = parent.hashCode() * HASH_STEP + tokens.contentHashCode()

        override fun hashCode() = hash

        override fun equals(other: Any?) = other is Key && parent == other.parent && tokens.contentEquals(other.tokens)
    }

    private val known = HashMap<Key, Block>()

    /** Known pages nobody uses, the first to give up at the front. */
    private val idle = LinkedHashSet<Block>()
    private val roots = HashMap<String, Long>()
    private var ids = 0L

    var usedBytes = 0L
        private set

    /** What is only kept in case it is asked for again, and since when the oldest of it. */
    val idleBytes: Long get() = idle.size * session.pageBytes + idle.count { it.state >= 0 } * session.stateBytes
    val idleSince: Long get() = idle.firstOrNull()?.leftAt ?: Long.MAX_VALUE

    val knownPages: Int get() = known.size

    /** The start of everything [owner] may share with itself. */
    fun root(owner: String): Long = roots.getOrPut(owner) { ++ids }

    /**
     * The known pages that continue [parent] with [tokens] from [from], taken into use. At least
     * one token is always left to compute, since the reply starts from its result.
     */
    fun take(parent: Long, tokens: Tokens, from: Int): List<Block> = find(parent, tokens, from).onEach { if (it.users++ == 0) idle.remove(it) }

    /** How many of [tokens] would not have to be computed. */
    fun known(root: Long, tokens: Tokens): Int = find(root, tokens, 0).size * session.pageTokens

    private fun find(parent: Long, tokens: Tokens, from: Int): List<Block> {
        val found = ArrayList<Block>()
        var before = parent
        var at = from
        while (at + session.pageTokens < tokens.size) {
            val block = known[Key(before, tokens.slice(at, at + session.pageTokens))] ?: break
            found += block
            before = block.id
            at += session.pageTokens
        }
        if (session.stateBytes > 0) while (found.isNotEmpty() && found.last().state < 0) found.removeAt(found.lastIndex)
        return found
    }

    /** An empty page, dropping the longest unused known ones for it, or null when every page is in use. */
    fun page(): Block? = taken(session.pageBytes) { session.newPage() }?.let(::Block)

    /** A state that has seen nothing, or -1 without room. */
    fun state(): Int = taken(session.stateBytes) { session.newState() } ?: NONE

    /** Memory the phone does not have after all is no room, like a full budget, and not the end of everyone's reply. */
    private inline fun taken(bytes: Long, make: () -> Int): Int? = try {
        if (budget.room(bytes)) make().also { usedBytes += bytes } else null
    } catch (_: RuntimeFailure) {
        null
    }

    fun freeState(state: Int) {
        if (state < 0) return
        session.freeState(state)
        usedBytes -= session.stateBytes
    }

    /**
     * Makes [block], now holding [tokens] after [parent], findable, and returns the page to go
     * on with: [block], or the same content already known, whose copy is then dropped.
     */
    fun learn(block: Block, parent: Long, tokens: IntArray): Block {
        val key = Key(parent, tokens)
        val same = known[key]
        if (same != null) {
            if (same.state < 0) {
                same.state = block.state
                block.state = NONE
            }
            if (same.users++ == 0) idle.remove(same)
            free(block)
            return same
        }
        block.key = key
        block.id = ++ids
        known[key] = block
        return block
    }

    /** Ends one use of [blocks], a conversation's pages in order. The last are given up first: a page is found only through those before it. */
    fun release(blocks: List<Block>) {
        for (block in blocks.asReversed()) {
            if (--block.users > 0) continue
            block.leftAt = ++budget.leavings
            if (block.key == null) free(block) else idle += block
        }
    }

    /** Lets nobody find [blocks] any more, for what they hold is wrong. Whoever uses them has them until [release]. */
    fun forget(blocks: List<Block>) {
        for (block in blocks) {
            block.key?.let { known.remove(it) }
            block.key = null
        }
    }

    /** Forgets every page nobody uses. */
    fun clear() {
        while (idle.isNotEmpty()) drop()
    }

    /** Forgets the page unused the longest. */
    fun drop() {
        val oldest = idle.first()
        idle.remove(oldest)
        known.remove(oldest.key)
        free(oldest)
    }

    private fun free(block: Block) {
        session.freePage(block.page)
        usedBytes -= session.pageBytes
        freeState(block.state)
        block.state = NONE
    }

    companion object {
        const val NONE = -1
        private const val HASH_STEP = 31
    }
}

/** The memory all models' conversations share, whichever model needs it most: a model nobody asks gives up its kept pages to one that is busy. */
internal class PageBudget(var bytes: Long) {
    val pools = ArrayList<PagePool>()

    /** Counts pages left by their last user, which orders them across models. */
    internal var leavings = 0L

    val usedBytes: Long get() = pools.sumOf { it.usedBytes }

    /** What could be taken now: never used, or only kept in case it is asked for again. */
    val availableBytes: Long get() = bytes - usedBytes + pools.sumOf { it.idleBytes }

    /** Whether [more] fits, once the longest unused pages are forgotten for it. */
    fun room(more: Long): Boolean {
        while (usedBytes + more > bytes) {
            val oldest = pools.minByOrNull { it.idleSince }?.takeIf { it.idleSince != Long.MAX_VALUE } ?: return false
            oldest.drop()
        }
        return true
    }
}

/** A conversation's tokens: a list that grows, without a box for each. */
internal class Tokens(initial: IntArray) {
    private var all = initial.copyOf(initial.size + ROOM)
    var size = initial.size
        private set

    operator fun get(index: Int): Int = all[index]

    fun add(token: Int) {
        if (size == all.size) all = all.copyOf(size * 2)
        all[size++] = token
    }

    fun slice(from: Int, to: Int): IntArray = all.copyOfRange(from, to)

    private companion object {
        const val ROOM = 256
    }
}
