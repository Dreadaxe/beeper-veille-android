package fr.dreadaxe.beeperveille

import java.text.Normalizer
import java.util.Locale

/** Keeps only one page of hits and a small context window across provider pages. */
class HistoryScan(terms: List<String>, private val radius: Int, private val skip: Int) {
    companion object {
        private val separators = Regex("[^\\p{L}\\p{N}]+")
        private val accents = Regex("\\p{M}+")
        fun fold(s: String) = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(accents, "").replace(separators, " ").trim()
    }
    private val needles = terms.map { fold(it) }.distinct()
    private val previous = ArrayDeque<BeeperMessage>()
    private var remaining = 0
    val batch = mutableListOf<BeeperMessage>()
    var selected = 0
        private set
    var hits = 0
        private set
    var oldest = Long.MAX_VALUE
        private set
    var newest = 0L
        private set
    var truncated = false
        private set

    init {
        require(radius in 0..5 && skip >= 0 && needles.isNotEmpty() && needles.none { it.isBlank() })
    }

    private fun emit(m: BeeperMessage, hit: Boolean) {
        if (selected++ < skip || batch.size >= 100) return
        if (m.text.length > 8000 || m.reactions.length > 1000) truncated = true
        batch.add(m.copy(text = m.text.take(8000), reactions = m.reactions.take(1000), searchMatch = hit))
    }

    fun accept(m: BeeperMessage) {
        if (m.deleted) return
        oldest = minOf(oldest, m.timestamp)
        newest = maxOf(newest, m.timestamp)
        val text = fold(m.text)
        if (needles.any { text.contains(it) }) {
            hits++
            while (previous.isNotEmpty()) emit(previous.removeFirst(), false)
            emit(m, true)
            remaining = radius
        } else if (remaining > 0) {
            emit(m, false)
            remaining--
        } else if (radius > 0) {
            previous.addLast(m)
            if (previous.size > radius) previous.removeFirst()
        }
    }
}
