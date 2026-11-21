/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — tokenising and the BM25 relevance score.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/memory/MemoryIndex.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Also informed by HKUDS/PhoneGo (MIT) phoneagent/core/memory.py: the "coverage of the task" idea, which is why a
 * short memory covering a third of the request outranks a long one that contains a common word.
 *
 * Kept nearly verbatim because the parts that look arbitrary are measured:
 *   - Chinese is cut into adjacent **bigrams** (no spaces, so whole runs would never overlap — 打开蓝牙 and an item
 *     tagged 蓝牙 would score zero);
 *   - IDF is smoothed against a minimum corpus of 50, because with three memories every term looks rare and
 *     everything passes the threshold;
 *   - one-character terms only score, they never make an item "relevant" — 辣 as a query term is useful, but a
 *     single character overlap is not evidence of relevance;
 *   - a term matching exactly one item only counts if that term is one of the item's own keywords.
 *
 * Change: the score is exposed as a plain number per item, and there is no "includePending" (this app has no
 * pending memories — see MemoryItem).
 */
package dev.pocketagent.memory

import kotlin.math.ln
import kotlin.math.max

/**
 * Local tokeniser: adjacent Han bigrams, lowercase ASCII words and numbers.
 *
 * [withUnigrams] additionally emits every single Han character, for queries: it lets a one-character search term
 * (辣, 妈) find the item, while documents stay on bigrams so the index does not fill with noise.
 */
object Tokenize {
    private val WORD = Regex("[A-Za-z0-9]+")

    fun terms(text: String, withUnigrams: Boolean = false): List<String> {
        val out = mutableListOf<String>()
        val han = StringBuilder()
        fun flushHan() {
            when {
                han.length == 1 -> out += han.toString()
                han.length > 1 -> {
                    for (i in 0 until han.length - 1) out += han.substring(i, i + 2)
                    if (withUnigrams) han.forEach { out += it.toString() }
                }
            }
            han.clear()
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (isHan(c)) {
                han.append(c)
                i++
                continue
            }
            flushHan()
            val match = WORD.matchAt(text, i)
            if (match != null) {
                out += match.value.lowercase()
                i = match.range.last + 1
            } else {
                i++
            }
        }
        flushHan()
        return out
    }

    fun isHan(c: Char): Boolean = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    /** A single Han character: it may score, it may not by itself make an item relevant. */
    fun isUnigram(term: String): Boolean = term.length == 1 && isHan(term[0])

    /**
     * The terms the app stores with a memory, derived from its content.
     *
     * Bigrams plus ASCII words, de-duplicated and capped: they are stored in the encrypted file, so an unbounded
     * list would grow the file for no retrieval gain.
     */
    fun keywords(text: String, max: Int = MAX_KEYWORDS): List<String> =
        terms(text).distinct().take(max)

    /** Twenty-four, PhoneGo's number: enough for a sentence or two, small enough to keep the file readable. */
    const val MAX_KEYWORDS = 24
}

/**
 * Relevance of each memory to one request, by BM25 over the stored keywords and content.
 *
 * Recomputed per plan from a few dozen items, which is cheaper than keeping an index in sync with the file (and
 * means the file is the only state).
 */
class MemoryIndex(private val items: List<MemoryItem>) {

    private val docs: List<Map<String, Int>> = items.map { item ->
        val counts = HashMap<String, Int>()
        Tokenize.terms(item.content).forEach { counts.merge(it, 1, Int::plus) }
        // A stored keyword counts double: it is the part of the content that was worth remembering.
        item.keywords.flatMap { Tokenize.terms(it) }.forEach { counts.merge(it, KEYWORD_TF, Int::plus) }
        counts
    }
    private val lengths = docs.map { doc -> doc.values.sum() }
    private val keywordTerms: List<Set<String>> = items.map { item ->
        item.keywords.flatMap { Tokenize.terms(it.lowercase()) }.toSet()
    }

    /**
     * The score of every item that *is* relevant to [query], highest first.
     *
     * Deliberately not "every item with a score": a plan injecting a marginally-related memory costs prompt space
     * and can mislead the model, so an item has to earn its place (see [relevant]).
     */
    fun search(query: String, limit: Int): List<Pair<MemoryItem, Double>> {
        if (items.isEmpty() || limit <= 0) return emptyList()
        val corpus = max(items.size, MIN_CORPUS).toDouble()
        val averageLength = lengths.sum().toDouble() / items.size
        val terms = Tokenize.terms(query.lowercase(), withUnigrams = true).distinct().filter { it !in STOP_TERMS }
        if (terms.isEmpty()) return emptyList()
        val termSet = terms.toSet()
        val documentFrequency = terms.associateWith { term -> items.indices.count { term in docs[it] } }
        val idf = documentFrequency.mapValues { (_, n) -> ln(1 + (corpus - n + 0.5) / (n + 0.5)) }

        return items.indices.mapNotNull { index ->
            val doc = docs[index]
            val matched = terms.filter { it in doc }
            if (matched.isEmpty()) return@mapNotNull null
            if (!relevant(index, matched, documentFrequency, termSet, query)) return@mapNotNull null
            val norm = K1 * (1 - B + B * lengths[index] / averageLength.coerceAtLeast(1.0))
            val score = matched.sumOf { term ->
                val frequency = doc.getValue(term)
                idf.getValue(term) * frequency * (K1 + 1) / (frequency + norm)
            }
            items[index] to score
        }.sortedByDescending { it.second }.take(limit)
    }

    /**
     * Whether a match is evidence of relevance, not a coincidence.
     *
     * Three ways to qualify, and each exists because of a real false positive:
     *  1. one of the item's own keywords appears in the query ("外卖" tagged on the delivery preference);
     *  2. at least two different multi-character terms match (one shared word is a coincidence);
     *  3. exactly one multi-character term matches, it is rare (this item only), and it is one of the item's
     *     keywords — which is what makes a distinctive four-character phrase work.
     *
     * Single characters only score; they never qualify an item on their own.
     */
    private fun relevant(
        index: Int,
        matched: List<String>,
        documentFrequency: Map<String, Int>,
        termSet: Set<String>,
        query: String,
    ): Boolean {
        val lowerQuery = query.lowercase()
        val keywordHit = items[index].keywords.any { keyword ->
            val k = keyword.lowercase()
            lowerQuery.contains(k) || Tokenize.terms(k).let { terms -> terms.isNotEmpty() && terms.all { it in termSet } }
        }
        if (keywordHit) return true
        val multi = matched.filterNot(Tokenize::isUnigram)
        if (multi.size >= 2) return true
        return multi.size == 1 &&
            documentFrequency.getValue(multi.single()) == 1 &&
            multi.single() in keywordTerms[index]
    }

    private companion object {
        const val K1 = 1.2
        const val B = 0.75
        const val KEYWORD_TF = 2
        const val MIN_CORPUS = 50

        /**
         * Words that appear in almost every request.
         *
         * Applied to the *query* only: filtering them out of documents would remove content the owner actually
         * wrote. These are the bigram shapes of Chinese filler (帮我, 一下) plus the English ones.
         */
        val STOP_TERMS = setOf(
            "帮我", "给我", "一下", "我的", "不要", "这个", "那个", "可以", "一个", "用户",
            "今天", "这次", "现在", "什么", "怎么", "我们", "一些", "看看",
            "the", "and", "for", "with", "please",
        )
    }
}
