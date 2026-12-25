package fr.dreadaxe.beeperveille

import org.junit.Assert.*
import org.junit.Test

class HistoryScanTest {
    private fun msg(i: Int, s: String = "x") = BeeperMessage("room", "$i", "sender", i.toLong(), false, false, "text", s, "", "Test")

    @Test fun boundariesAndVariants() {
        val scan = HistoryScan(listOf("repurgateur", "witch hunter"), 2, 0)
        for (i in 0..4000) {
            scan.accept(msg(i, when(i) {
                249 -> "RÉPURGATEURS"
                251 -> "witch-hunters"
                3999 -> "Witch Hunter"
                else -> "x"
            }))
        }
        assertEquals(3, scan.hits)
        assertEquals((247..253).toList() + (3997..4000).toList(), scan.batch.map { it.timestamp.toInt() })
        assertEquals(3, scan.batch.count { it.searchMatch })
    }

    @Test fun pagesAndDeletes() {
        val scan = HistoryScan(listOf("hit"), 0, 100)
        scan.accept(msg(0, "hit").copy(deleted = true))
        for (i in 1..220) scan.accept(msg(i, "hit"))
        assertEquals(220, scan.selected)
        assertEquals(100, scan.batch.size)
        assertEquals("101", scan.batch.first().originalId)
        assertEquals("200", scan.batch.last().originalId)
    }

    @Test fun noMatches() {
        val scan = HistoryScan(listOf("purg"), 5, 0)
        scan.accept(msg(1))
        assertTrue(scan.batch.isEmpty())
    }

    @Test(expected = IllegalArgumentException::class) fun rejectEmpty() {
        HistoryScan(listOf("---"), 0, 0)
    }
}
