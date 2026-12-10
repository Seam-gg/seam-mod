package gg.seam.mod.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How tags are split into physical inventories (MCO-260).
 *
 * Only the pure part is testable here — anything touching a world needs a running server, which is
 * `runClient` / a real server's job. But this is the part that would silently double every count,
 * so it is worth pinning on its own.
 */
class ContainerSweepTest {

    private fun tag(id: Long, x: Int, z: Int, groupKey: String, projectId: Int = 1) =
        TaggedContainer(
            id = id,
            projectId = projectId,
            dimension = "minecraft:overworld",
            x = x, y = 64, z = z,
            groupKey = groupKey,
        )

    @Test
    fun `a joined double chest is one group, so it is read once and not twice`() {
        val lower = tag(1, x = 4, z = 4, groupKey = "4,64,4")
        val upper = tag(2, x = 5, z = 4, groupKey = "4,64,4")

        val groups = ContainerSweep.groupsOf(listOf(lower, upper))

        // ChestBlock.getInventory(..., true) returns the COMBINED inventory from either half, so
        // reading both as separate inventories would count everything in the pair twice.
        assertEquals(1, groups.size)
        assertEquals(listOf(1L, 2L), groups.single().map { it.id })
    }

    @Test
    fun `member order does not depend on input order, so a pass is repeatable`() {
        val lower = tag(1, x = 4, z = 4, groupKey = "4,64,4")
        val upper = tag(2, x = 5, z = 4, groupKey = "4,64,4")

        // Whichever member is readable first carries the pair's counts, so an unstable order would
        // hop the counts between the two tag rows from sweep to sweep.
        assertEquals(
            ContainerSweep.groupsOf(listOf(lower, upper)),
            ContainerSweep.groupsOf(listOf(upper, lower)),
        )
    }

    @Test
    fun `group order is stable, so the sweep cursor visits the same containers in the same order`() {
        val tags = listOf(
            tag(1, x = 0, z = 0, groupKey = "0,64,0"),
            tag(2, x = 10, z = 10, groupKey = "10,64,10"),
            tag(3, x = 20, z = 20, groupKey = "20,64,20"),
        )

        // A pass reads a few groups per tick and resumes next tick where it stopped. If the order
        // moved between ticks, a pass would re-read some containers and skip others entirely.
        assertEquals(ContainerSweep.groupsOf(tags), ContainerSweep.groupsOf(tags.reversed()))
    }

    @Test
    fun `unrelated containers each stay their own group`() {
        val a = tag(1, x = 0, z = 0, groupKey = "0,64,0")
        val b = tag(2, x = 10, z = 10, groupKey = "10,64,10")
        val c = tag(3, x = 20, z = 20, groupKey = "20,64,20")

        val groups = ContainerSweep.groupsOf(listOf(a, b, c))

        assertEquals(3, groups.size)
        assertTrue(groups.all { it.size == 1 })
        assertEquals(setOf(1L, 2L, 3L), groups.flatten().map { it.id }.toSet())
    }

    @Test
    fun `a blank group key falls back to the position, so it cannot swallow other containers`() {
        val a = tag(1, x = 0, z = 0, groupKey = "")
        val b = tag(2, x = 10, z = 10, groupKey = "")

        val groups = ContainerSweep.groupsOf(listOf(a, b))

        // Grouping them together would report one and silently zero the other, because every
        // non-holder member of a group is reported as contributing nothing.
        assertEquals(2, groups.size)
    }

    @Test
    fun `a box at a chest's position is a group of its own, and so is every other box there`() {
        // Two boxes inside a tagged chest share its position and its key (MCO-873). Grouped with the
        // chest, two of the three would be read as "the other half" and zeroed.
        val chest = tag(1, x = 5, z = 5, groupKey = "5,64,5")
        val first = tag(2, x = 5, z = 5, groupKey = "5,64,5").copy(kind = ContainerKind.SHULKER_BOX)
        val second = tag(3, x = 5, z = 5, groupKey = "5,64,5").copy(kind = ContainerKind.SHULKER_BOX)

        val groups = ContainerSweep.groupsOf(listOf(chest, first, second))

        assertEquals(setOf(listOf(1L), listOf(2L), listOf(3L)), groups.map { g -> g.map { it.id } }.toSet())
    }

    // ── Which container a tag means (MCO-873) ──────────────────────────────────

    private val chest = tag(5, x = 0, z = 0, groupKey = "0,64,0").copy(kind = ContainerKind.CHEST)
    private val box = tag(6, x = 0, z = 0, groupKey = "0,64,0").copy(kind = ContainerKind.SHULKER_BOX)
    private val live = setOf(5L, 6L, 9L)

    @Test
    fun `its own stamp is this tag's container`() {
        assertEquals(ContainerSweep.StampMatch.THIS_ONE, ContainerSweep.matchStamp(5, chest.copy(stamped = true), live))
        assertEquals(ContainerSweep.StampMatch.THIS_ONE, ContainerSweep.matchStamp(6, box, live))
    }

    @Test
    fun `another live tag's stamp is another container, stamped or not`() {
        for (member in listOf(chest, chest.copy(stamped = true), box, box.copy(stamped = true))) {
            assertEquals(ContainerSweep.StampMatch.ANOTHER, ContainerSweep.matchStamp(9, member, live), "$member")
        }
    }

    @Test
    fun `a dead tag's stamp is left over from an untag, so a tag that was never stamped takes the container`() {
        // Untag a chest, tag it again: the block still carries the old id, 4, which no tag has now.
        assertEquals(ContainerSweep.StampMatch.STAMP_IT, ContainerSweep.matchStamp(4, chest, live))
        assertEquals(ContainerSweep.StampMatch.STAMP_IT, ContainerSweep.matchStamp(4, box, live))
    }

    @Test
    fun `on a stamped tag, no stamp or a dead one is a new container standing where the tagged one was`() {
        assertEquals(ContainerSweep.StampMatch.ANOTHER, ContainerSweep.matchStamp(null, chest.copy(stamped = true), live))
        assertEquals(ContainerSweep.StampMatch.ANOTHER, ContainerSweep.matchStamp(4, chest.copy(stamped = true), live))
    }

    @Test
    fun `an unstamped container on a tag that was never stamped is stamped now`() {
        assertEquals(ContainerSweep.StampMatch.STAMP_IT, ContainerSweep.matchStamp(null, chest, live))
    }
}
