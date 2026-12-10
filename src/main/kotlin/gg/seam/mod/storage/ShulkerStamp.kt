package gg.seam.mod.storage

import net.minecraft.block.Block
import net.minecraft.block.ShulkerBoxBlock
import net.minecraft.block.entity.BlockEntity
import net.minecraft.block.entity.ShulkerBoxBlockEntity
import net.minecraft.component.ComponentMap
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.NbtComponent
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.item.ItemPlacementContext
import net.minecraft.item.ItemStack
import net.minecraft.loot.context.LootContext
import net.minecraft.loot.context.LootContextParameters
import net.minecraft.nbt.NbtCompound
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.MinecraftServer
import net.minecraft.util.ActionResult
import net.minecraft.util.Hand
import net.minecraft.util.Identifier
import net.minecraft.util.hit.BlockHitResult
import net.minecraft.util.math.BlockPos
import net.minecraft.world.World

/**
 * Lets a tagged shulker box's tag follow it when it is picked up (MCO-548). The rule for what that
 * means for the count is [CarriedShulkers]; this file is the part that touches the world.
 *
 * **Nothing in this file may reference `MinecraftClient`** — it loads on dedicated servers.
 *
 * The stamp is `minecraft:custom_data` → `{seam_notebook: {tag_id: <id>}}` on the item. A vanilla
 * component, so the mod still registers nothing and a client without it sees an ordinary shulker
 * box. Left behind on an item after the mod is removed, it does nothing at all.
 *
 * **It is written as the box drops, not ahead of time.** The vanilla shulker box loot table copies
 * only `custom_name`, `container`, `lock` and `container_loot` from the block entity to the dropped
 * item, so a stamp put on the placed box would be lost the moment it was broken in survival. The
 * drop is the one place the stamp can be added that every cause of breaking passes through — a
 * player, an explosion, a piston. (Creative mode is the exception: it builds the drop by hand from
 * the block entity's components and never consults the loot table. Counting stock in creative means
 * nothing, so it is left out rather than hooked.)
 *
 * **Every other tagged container is stamped where it stands** ([stampBlock], MCO-873), by the sweep
 * the first time it reads the tag. Vanilla gives a container no identity of its own, so the stamp
 * is what tells the tagged chest from a new one placed where it stood. The same loot tables that
 * drop a box's stamp drop a chest's, which is the point: a broken chest's stamp dies with it.
 */
object ShulkerStamp {

    private const val ROOT = "seam_notebook"
    private const val TAG_ID = "tag_id"

    /**
     * `LootTableEvents.MODIFY_DROPS` for every loot table; returns at once for anything that is not
     * a shulker box. Runs on the server thread, as block breaking does, so it may ask the reporter.
     *
     * The tag comes from the reporter's list when the box was broken at a tagged position, and
     * otherwise from a stamp the placed box still carries. That second case is a carried box that
     * was set down somewhere untagged and picked up again: a block entity keeps the components it
     * does not itself consume, so the stamp survives placing, and copying it back keeps the box
     * recognisable on the next trip.
     */
    fun onDrops(context: LootContext, drops: List<ItemStack>, taggedShulkerAt: (String, BlockPos) -> Long?) {
        val state = context.get(LootContextParameters.BLOCK_STATE) ?: return
        if (state.block !is ShulkerBoxBlock) return
        val origin = context.get(LootContextParameters.ORIGIN) ?: return

        val dimension = context.world.registryKey.value.toString()
        val tagId = taggedShulkerAt(dimension, BlockPos.ofFloored(origin))
            ?: stampOf(context.get(LootContextParameters.BLOCK_ENTITY))
            ?: return

        drops.filter { Block.getBlockFromItem(it.item) is ShulkerBoxBlock }.forEach { stamp(it, tagId) }
    }

    /**
     * Every online player, and every stamped box on one of them — main inventory, armour and off
     * hand, plus whatever is on the cursor, since a box being moved between slots is still carried —
     * and in their ender chest, which [CarriedShulkers] explains (MCO-628).
     *
     * The ender chest is read last, so a box on the player wins over a copy of its stamp in there.
     * Two copies of one stamp (a creative pick-block) count once; the first found wins, and
     * [CarriedShulkers.resolve] prefers the box at its position over either.
     */
    fun scan(server: MinecraftServer): Sighting {
        val online = mutableSetOf<String>()
        val boxes = mutableMapOf<Long, CarriedBox>()

        for (player in server.playerManager.playerList) {
            val carrier = Carrier(player.uuidAsString, player.name.string)
            online += carrier.uuid

            fun consider(stack: ItemStack, inEnderChest: Boolean = false) {
                val tagId = stampOf(stack) ?: return
                if (tagId !in boxes) {
                    boxes[tagId] = CarriedBox(tagId, carrier, ContainerSweep.contentsOf(stack), inEnderChest)
                }
            }

            val inventory = player.inventory
            for (slot in 0 until inventory.size()) consider(inventory.getStack(slot))
            consider(player.currentScreenHandler.cursorStack)
            val enderChest = player.enderChestInventory
            for (slot in 0 until enderChest.size()) consider(enderChest.getStack(slot), inEnderChest = true)
        }
        return Sighting(online, boxes)
    }

    /**
     * `UseBlockCallback`: a player is about to use a stamped shulker box item, which usually means
     * placing it (MCO-630). Works out where vanilla will put it — the clicked block, if that can be
     * replaced, else the face beside it — and hands that to the reporter, which checks on the next
     * tick that a box carrying this stamp is really standing there. The callback runs before vanilla
     * places anything, and the use may as well open the chest that was clicked, so nothing is
     * believed until the block entity is there to read.
     *
     * Always [ActionResult.PASS]: this only watches. It runs on the client too when the client has
     * the mod, which has nothing to do here.
     */
    fun onUseBlock(player: PlayerEntity, world: World, hand: Hand, hit: BlockHitResult): ActionResult {
        if (world.isClient) return ActionResult.PASS
        val stack = player.getStackInHand(hand)
        if (Block.getBlockFromItem(stack.item) !is ShulkerBoxBlock) return ActionResult.PASS
        val tagId = stampOf(stack) ?: return ActionResult.PASS
        val pos = ItemPlacementContext(player, hand, stack, hit).blockPos
        Reporter.checkPlacement(tagId, Placement(world.registryKey.value.toString(), pos.x, pos.y, pos.z))
        return ActionResult.PASS
    }

    /** The stamp on the shulker box standing at [at], or null — including in an unloaded chunk. */
    fun stampAt(server: MinecraftServer, at: Placement): Long? {
        val key = RegistryKey.of(RegistryKeys.WORLD, Identifier.of(at.dimension))
        val world = server.getWorld(key) ?: return null
        val pos = BlockPos(at.x, at.y, at.z)
        if (!world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) return null
        return stampOf(world.getBlockEntity(pos) as? ShulkerBoxBlockEntity)
    }

    private fun stamp(stack: ItemStack, tagId: Long) =
        NbtComponent.set(DataComponentTypes.CUSTOM_DATA, stack) { nbt ->
            nbt.put(ROOT, NbtCompound().apply { putLong(TAG_ID, tagId) })
        }

    private fun stampOf(stack: ItemStack): Long? {
        if (stack.isEmpty) return null
        return stampOf(stack.get(DataComponentTypes.CUSTOM_DATA))
    }

    /** The tag id stamped on a placed container, or null. */
    fun stampOf(blockEntity: BlockEntity?): Long? =
        stampOf(blockEntity?.components?.get(DataComponentTypes.CUSTOM_DATA))

    /**
     * Stamps a placed container with [tagId], keeping whatever else its `custom_data` holds. A block
     * entity keeps the components it does not consume and saves them with the chunk, so the stamp
     * persists; [BlockEntity.markDirty] is what gets the chunk saved.
     */
    fun stampBlock(blockEntity: BlockEntity, tagId: Long) {
        val nbt = blockEntity.components.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt() ?: NbtCompound()
        nbt.put(ROOT, NbtCompound().apply { putLong(TAG_ID, tagId) })
        blockEntity.setComponents(
            ComponentMap.builder()
                .addAll(blockEntity.components)
                .add(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt))
                .build()
        )
        blockEntity.markDirty()
    }

    private fun stampOf(data: NbtComponent?): Long? {
        if (data == null || data.isEmpty) return null
        return data.copyNbt().getCompound(ROOT).flatMap { it.getLong(TAG_ID) }.orElse(null)
    }
}
