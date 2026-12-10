package gg.seam.mod.storage

/**
 * Which tagged shulker boxes are being carried, and what that means for their count (MCO-548,
 * MCO-628).
 *
 * A shulker box is the one container that keeps its inventory when it is picked up: the contents
 * travel with the item. So for a shulker box, "nothing at the tagged position" usually means
 * "somebody is walking the stock to the build", not "the stock is gone", and zeroing it would be
 * wrong at exactly the moment a player is most likely to be looking at the count.
 *
 * The tag cannot follow the item by itself — it is keyed on a position. [ShulkerStamp] makes it
 * follow: the dropped box is stamped with its tag id, and each pass looks for stamped boxes in
 * online players' inventories. This file is the rule that turns those sightings into a state, kept
 * free of Minecraft types so it can be tested without a world.
 *
 * **Only tagged shulker boxes count, on a player or in that player's ender chest.** Nothing else in
 * a player's inventory or ender chest does: that is per-player storage, which the shared count
 * deliberately leaves out.
 *
 * **A tagged box in an ender chest counts** (decided for MCO-628). Only that player can reach it,
 * the same objection that keeps the rest of an ender chest out of the count. But it is real stock
 * on its way to the build: an ender chest is how shulker boxes travel long distances, and dropping
 * the box to `missing` there would zero the count for the whole trip. So it is `in_transit` like a
 * carried box, and the reading says it is in the ender chest, because someone looking for the
 * stock needs to know the player has to go and fetch it rather than hand it over. The offline rule
 * is the same for both: an offline player's ender chest cannot change either.
 */
object CarriedShulkers {

    /**
     * The state of one tagged shulker box, or null for "say nothing, keep what the webapp has".
     *
     * - **At its position** ([position] is `ok`) — the position is the truth, even if a copy of the
     *   stamp is also on somebody (a creative-mode pick-block copies components).
     * - **On an online player, or in their ender chest** — `in_transit`, counted from the box's
     *   **current** contents, so items taken out on the way stop counting, and marked
     *   [ContainerSweep.Reading.inEnderChest] when it is in the ender chest. This holds whether or
     *   not the tagged position's chunk is loaded, which is the common case: the carrier has walked
     *   away from it.
     * - **Last seen on a player who is now offline** — nothing. An offline player's inventory and
     *   ender chest cannot change, for the same reason a container in an unloaded chunk cannot:
     *   nobody is there to change them. Its last reading is still correct.
     * - **Last seen on a player who is online and no longer has it** — `missing`. It was placed
     *   somewhere untagged, put in a chest, dropped or destroyed; whichever it was, the sweep can no
     *   longer see the stock, and claiming it would be the lie this rule exists to avoid. If it was
     *   put back at its own position while that chunk was unloaded, the next read there corrects it.
     * - **Never carried** — whatever the position said, which is `missing`, or nothing for an
     *   unloaded chunk.
     *
     * [lastCarrier] is who had it at the last `in_transit` reading — from this reporter's own memory,
     * or from the webapp's copy after a restart, since "carrier offline" and "carrier online without
     * it" lead to opposite answers and a restart must not confuse them.
     */
    fun resolve(
        tagId: Long,
        position: ContainerSweep.Reading?,
        sighting: Sighting,
        lastCarrier: Carrier?,
        interest: Set<String>,
    ): ContainerSweep.Reading? {
        if (position?.state == ContainerSweep.STATE_OK) return position

        sighting.boxes[tagId]?.let { box ->
            return ContainerSweep.Reading(
                tagId = tagId,
                state = ContainerSweep.STATE_IN_TRANSIT,
                counts = box.counts.filterKeys { it in interest },
                carrier = box.carrier,
                inEnderChest = box.inEnderChest,
            )
        }

        if (lastCarrier != null) {
            if (lastCarrier.uuid !in sighting.online) return null
            return ContainerSweep.Reading(tagId, ContainerSweep.STATE_MISSING, emptyMap())
        }

        return position
    }
}

/**
 * Where a stamped shulker box was set down, when that is not its tag's position (MCO-630). The
 * reporter reads the box here and asks the webapp to move the tag, until the move is confirmed.
 */
data class Placement(val dimension: String, val x: Int, val y: Int, val z: Int)

/** A player carrying a tagged shulker box. [name] is for people looking for it; [uuid] is identity. */
data class Carrier(val uuid: String, val name: String)

/**
 * A stamped shulker box found on a player, or in their ender chest when [inEnderChest], with
 * everything in it — interest is applied later.
 */
data class CarriedBox(
    val tagId: Long,
    val carrier: Carrier,
    val counts: Map<String, Long>,
    val inEnderChest: Boolean = false,
)

/** One look at who is online and which stamped boxes they carry. */
data class Sighting(val online: Set<String>, val boxes: Map<Long, CarriedBox>) {
    companion object {
        val NONE = Sighting(emptySet(), emptyMap())
    }
}
