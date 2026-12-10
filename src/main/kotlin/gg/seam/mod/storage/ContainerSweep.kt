package gg.seam.mod.storage

import net.minecraft.block.ChestBlock
import net.minecraft.component.DataComponentTypes
import net.minecraft.inventory.Inventory
import net.minecraft.item.ItemStack
import net.minecraft.registry.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.world.ServerWorld
import net.minecraft.util.Identifier
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.ChunkPos

/**
 * Reads tagged containers (MCO-260).
 *
 * **Nothing in this file may reference `MinecraftClient`** — it runs from the `main` entrypoint,
 * which loads on dedicated servers where that class does not exist.
 *
 * Every API used here is verified against 1.21.11 in `docs/fabric-1.21.11-reference.md` §9, not
 * against the docs site (hazard H10).
 */
object ContainerSweep {

    /**
     * What one container looked like when the sweep reached it. [carrier] is set only for
     * [STATE_IN_TRANSIT] — see [CarriedShulkers] — and [inEnderChest] says the box is in that
     * player's ender chest rather than on them. It is part of the reading, so moving a box between
     * the two is a change the push sends. [movedTo] is set only for [STATE_OK], on a
     * tagged shulker box read where it was set down rather than at its tagged position (MCO-630).
     * [stamped] says the container read carries this tag's stamp (MCO-873).
     */
    data class Reading(
        val tagId: Long,
        val state: String,
        val counts: Map<String, Long>,
        val carrier: Carrier? = null,
        val movedTo: Placement? = null,
        val inEnderChest: Boolean = false,
        val stamped: Boolean = false,
    )

    const val STATE_OK = "ok"
    const val STATE_UNREADABLE = "unreadable"
    const val STATE_MISSING = "missing"
    const val STATE_IN_TRANSIT = "in_transit"

    /** The tagged container is not there any more. The webapp deletes the tag (MCO-873). */
    const val STATE_GONE = "gone"

    /**
     * Reads one **group** — the set of tags naming a single physical inventory — **on the server
     * thread**, because world access is not thread-safe.
     *
     * Returns a reading per member it can speak for, and simply omits the rest. An omitted
     * container keeps whatever the webapp already holds for it, which is the design's load-bearing
     * idea: a container in an unloaded chunk **cannot have changed**, because nobody was there to
     * change it, so its last reading is still correct and overwriting it would be the bug.
     *
     * Why a group and not a position: a joined double chest is two tag rows sharing a `group_key`,
     * and `ChestBlock.getInventory(..., true)` returns the **combined** inventory from *either*
     * half — so reading both would double every count. One member holds the counts; the others are
     * reported as seen and empty.
     *
     * Which member holds them is decided **per pass, from what is actually there**, not once from
     * the coordinates. If it were fixed, breaking the lower half would report the pair as missing
     * while a perfectly readable chest stood next to it; and when the holder's chunk unloaded while
     * its sibling's stayed loaded — a double chest straddling a chunk border, roughly one pair in
     * eight — the counts would move to the sibling while the holder kept its own copy, and the
     * webapp would count the pair twice. Hence: the first member that is genuinely readable holds
     * the counts, and every other member of a group with a holder is zeroed in the same push.
     *
     * A group means "one inventory", which is what the webapp's `group_key` promises and what the
     * tagging gesture writes. Grouping two unrelated barrels by hand would report one and zero the
     * other; the webapp's adjacency check on `group_key` is what bounds that.
     *
     * [interest] bounds what is reported. Without it the push would carry an inventory of somebody's
     * junk drawer and the webapp would quietly become a whole-world item census.
     *
     * [liveTags] is every tag id the reporter knows, which tells another tag's stamp from a dead one
     * left on an untagged container ([matchStamp]).
     */
    fun readGroup(
        server: MinecraftServer,
        members: List<TaggedContainer>,
        interest: Set<String>,
        liveTags: Set<Long>,
    ): Map<Long, Reading> {
        if (members.isEmpty()) return emptyMap()

        // A dimension this server does not have (a datapack or mod removed) is not looked at, so
        // nothing is said: `gone` would delete every tag in it off a configuration problem.
        val world = server.getWorld(members.first().dimensionKey()) ?: return emptyMap()

        // Look at every member once. `getBlockState` on an unloaded chunk would load it
        // synchronously, so the chunk check is not an optimisation — it is the thing that keeps a
        // sweep from dragging terrain in off a tag nobody has visited.
        var holder: TaggedContainer? = null
        var holderInventory: Inventory? = null
        val gone = mutableListOf<TaggedContainer>()
        val unloaded = mutableListOf<TaggedContainer>()

        for (member in members) {
            val pos = BlockPos(member.x, member.y, member.z)
            if (!world.isChunkLoaded(ChunkPos.toLong(pos))) {
                unloaded += member
                continue
            }
            val inventory = identify(world, pos, member, liveTags)
            when {
                inventory == null -> gone += member
                holder == null -> {
                    holder = member
                    holderInventory = inventory
                }
            }
        }

        // Nothing readable: say only what was actually looked at. With every member in an unloaded
        // chunk that is nothing at all, which is the correct amount to say.
        if (holder == null) {
            return gone.associate { it.id to goneReading(it) }
        }

        val readings = mutableMapOf<Long, Reading>()
        readings[holder.id] = Reading(holder.id, STATE_OK, count(holderInventory!!, interest), stamped = true)
        for (member in members) {
            if (member.id == holder.id) continue
            readings[member.id] = when (member) {
                // A member whose container is gone is gone; every other member of a group that has a
                // holder contributes nothing *by construction*, unloaded chunk or not — the holder
                // is carrying the whole inventory. Saying so explicitly is what stops the pair being
                // counted twice when the holder changes between passes.
                in gone -> goneReading(member)
                in unloaded -> Reading(member.id, STATE_OK, emptyMap())
                else -> Reading(member.id, STATE_OK, emptyMap(), stamped = true)
            }
        }
        return readings
    }

    /**
     * What a tag whose container is not at its position reads as. Gone for everything but a shulker
     * box, which can be carried or turn up again: its position reads `missing`, and
     * [CarriedShulkers] decides from there.
     */
    private fun goneReading(member: TaggedContainer) =
        Reading(member.id, if (member.kind == ContainerKind.SHULKER_BOX) STATE_MISSING else STATE_GONE, emptyMap())

    /**
     * The inventory of the container this tag means, standing at [pos], or null when it is not there
     * (MCO-873). The container is identified by the tag id stamped on its block entity
     * ([ShulkerStamp.stampBlock]), not by the position:
     *
     * - No taggable container, or another kind than the tag's: not there.
     * - Anything else is [matchStamp]'s to decide.
     */
    private fun identify(world: ServerWorld, pos: BlockPos, member: TaggedContainer, liveTags: Set<Long>): Inventory? {
        val state = world.getBlockState(pos)
        val kind = ContainerKind.of(state.block) ?: return null
        if (member.kind.isNotEmpty() && kind != member.kind) return null
        val blockEntity = world.getBlockEntity(pos) ?: return null
        when (matchStamp(ShulkerStamp.stampOf(blockEntity), member, liveTags)) {
            StampMatch.THIS_ONE -> Unit
            StampMatch.STAMP_IT -> ShulkerStamp.stampBlock(blockEntity, member.id)
            StampMatch.ANOTHER -> return null
        }
        return inventoryAt(world, pos)
    }

    enum class StampMatch {
        /** The container this tag means. */
        THIS_ONE,

        /** Not stamped for any live tag yet, so this tag's stamp goes on it now, and it is the one. */
        STAMP_IT,

        /** Some other container: the tagged one is not here. */
        ANOTHER,
    }

    /**
     * Whether the container carrying [stamp] is the one [member] means (MCO-873).
     *
     * - This tag's id: it is.
     * - Another **live** tag's id ([liveTags] is every tag in this reporter's list): that tag's
     *   container, so not this one.
     * - No stamp, or the id of a tag that no longer exists, on a tag the webapp says is stamped: the
     *   stamped container was broken, and this is a new one. Chests, barrels, hoppers, droppers and
     *   dispensers lose their stamp when broken, because their loot tables do not copy `custom_data`
     *   onto the drop.
     * - No stamp, or a dead tag's id, on a tag that was never stamped: stamped now. A dead id is left
     *   behind on every container that was untagged, since nothing can clear a stamp when the tag is
     *   deleted. Without this, untagging a chest and tagging it again would delete the new tag at the
     *   next pass. A tag made before stamping existed, or tagged since the last pass, can only be
     *   matched by its position until it is stamped.
     *
     * The tag list comes from one pull, so an untagged container's old id and its new tag never sit
     * in [liveTags] together.
     */
    fun matchStamp(stamp: Long?, member: TaggedContainer, liveTags: Set<Long>): StampMatch = when {
        stamp == member.id -> StampMatch.THIS_ONE
        stamp != null && stamp in liveTags -> StampMatch.ANOTHER
        member.stamped -> StampMatch.ANOTHER
        else -> StampMatch.STAMP_IT
    }

    /**
     * The inventory at a position, or null when the block is gone or is not a **taggable** container.
     *
     * The whitelist matters, and `as? Inventory` is not it: a furnace is an `Inventory`, and a tag
     * whose chest has since been replaced by one would otherwise start reporting its fuel and its
     * input as project stock. The webapp refuses to *create* a tag on a furnace, but nothing stops
     * the block at a tagged position changing later, so the sweep holds the same line — see
     * [ContainerKind], which the tagging gesture shares.
     *
     * For a chest this asks for the **combined** inventory, which is what
     * `ChestBlock.getInventory(..., true)` returns from *either* half of a joined pair.
     */
    private fun inventoryAt(world: ServerWorld, pos: BlockPos): Inventory? {
        val state = world.getBlockState(pos)
        val block = state.block
        if (!ContainerKind.isTaggable(block)) return null
        // `false` would ignore a blocked chest (an ocelot or a solid block above it). The stock is
        // in there either way, so read it regardless of whether a player could open it.
        if (block is ChestBlock) return ChestBlock.getInventory(block, state, world, pos, true)
        return world.getBlockEntity(pos) as? Inventory
    }

    /**
     * Sums an inventory by item id, keeping only [interest].
     *
     * **An empty [interest] reports nothing, not everything.** The failure modes are not
     * symmetrical: a project with no items of interest reporting zero looks broken and is harmless,
     * while the same case reporting everything would quietly ship the webapp a whole-world item
     * census off one mis-shaped response. The reporter says the first out loud instead — see
     * `ReporterService.applyTags`.
     *
     * **Looks one level inside shulker boxes.** A stack carrying `DataComponentTypes.CONTAINER`
     * contributes its own contents too — without this, a base that stores in shulkers reports
     * near-zero and the whole feature reads as broken. One level is enough: vanilla shulkers cannot
     * nest.
     *
     * Component-bearing items collapse to their item id, so five differently-enchanted books read
     * as five books. That is correct for the question being asked ("do we have enough iron") and
     * wrong for anything about specific items; accepted deliberately.
     */
    private fun count(inventory: Inventory, interest: Set<String>): Map<String, Long> {
        val counts = mutableMapOf<String, Long>()

        fun add(id: String, n: Int) {
            if (n <= 0) return
            if (id !in interest) return
            counts[id] = (counts[id] ?: 0L) + n.toLong()
        }

        for (slot in 0 until inventory.size()) {
            val stack = inventory.getStack(slot)
            if (stack.isEmpty) continue
            add(idOf(stack.item), stack.count)
            forEachNested(stack) { nested -> add(idOf(nested.item), nested.count) }
        }
        return counts
    }

    /**
     * Everything inside one shulker box item, by item id, unfiltered — a carried box is read from
     * its item rather than from a block ([ShulkerStamp.scan]), and interest is applied once the
     * reporter knows which project the box belongs to.
     */
    fun contentsOf(stack: ItemStack): Map<String, Long> {
        val counts = mutableMapOf<String, Long>()
        forEachNested(stack) { nested ->
            val id = idOf(nested.item)
            counts[id] = (counts[id] ?: 0L) + nested.count.toLong()
        }
        return counts
    }

    private fun forEachNested(stack: ItemStack, action: (ItemStack) -> Unit) =
        stack.get(DataComponentTypes.CONTAINER)?.streamNonEmpty()?.forEach { nested ->
            if (!nested.isEmpty) action(nested)
        }

    private fun idOf(item: net.minecraft.item.Item): String = Registries.ITEM.getId(item).toString()

    /**
     * Splits tags into groups, one group per physical inventory.
     *
     * Members are ordered by `(x, z, id)` and the groups themselves by their key, so a pass visits
     * the same containers in the same order every time — the sweep's cursor depends on that, and so
     * does which member ends up holding the counts when several are readable.
     *
     * A blank `group_key` falls back to the position, so an untagged-by-the-mod row cannot swallow
     * unrelated containers into one group. A shulker box is always a group of its own.
     */
    fun groupsOf(tags: List<TaggedContainer>): List<List<TaggedContainer>> =
        tags.groupBy {
            // A box is its own inventory wherever it is, and its position can be a chest's: a box
            // inside a tagged chest shares the chest's position (MCO-873). Grouped with the chest,
            // one of the two would be zeroed as the "other half".
            if (it.kind == ContainerKind.SHULKER_BOX) "box:${it.id}"
            else it.groupKey.ifBlank { "${it.x},${it.y},${it.z}" }
        }
            .toSortedMap()
            .map { (_, group) -> group.sortedWith(compareBy({ it.x }, { it.z }, { it.id })) }
}

/**
 * A tagged container as the reporter needs it — the fields of the webapp's `ContainerTagDto` that
 * the sweep actually uses, kept as a plain type so this package depends on no wire model.
 */
data class TaggedContainer(
    val id: Long,
    val projectId: Int,
    val dimension: String,
    val x: Int,
    val y: Int,
    val z: Int,
    val groupKey: String,
    /** The webapp's [ContainerKind] for the tag; a `shulker_box` can be carried ([CarriedShulkers]). */
    val kind: String = "",
    /** The container carries this tag's stamp, so an unstamped one at the position is another. */
    val stamped: Boolean = false,
) {
    /** This tag at [to]. A shulker box is never half of a pair, so its group is its own position. */
    fun movedTo(to: Placement) =
        copy(dimension = to.dimension, x = to.x, y = to.y, z = to.z, groupKey = "${to.x},${to.y},${to.z}")

    fun dimensionKey(): net.minecraft.registry.RegistryKey<net.minecraft.world.World> =
        net.minecraft.registry.RegistryKey.of(
            net.minecraft.registry.RegistryKeys.WORLD,
            Identifier.tryParse(dimension) ?: Identifier.of("minecraft", "overworld"),
        )
}
