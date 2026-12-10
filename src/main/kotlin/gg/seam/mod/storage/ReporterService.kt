package gg.seam.mod.storage

import gg.seam.mod.api.ApiResult
import gg.seam.mod.api.CarrierDto
import gg.seam.mod.api.LOCATION_CARRIED
import gg.seam.mod.api.LOCATION_ENDER_CHEST
import gg.seam.mod.api.LOCATION_PLACED
import gg.seam.mod.api.LocationDto
import gg.seam.mod.api.describe
import gg.seam.mod.api.ReportedContainerDto
import gg.seam.mod.api.ReportedItemDto
import gg.seam.mod.api.ReporterContentsRequest
import gg.seam.mod.api.SeamApiClient
import net.minecraft.server.MinecraftServer
import net.minecraft.util.math.BlockPos
import org.slf4j.Logger
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The reporter loop (MCO-260 / MCO-535).
 *
 * **No `MinecraftClient` anywhere in this package** — it runs from the `main` entrypoint, which also
 * loads on dedicated servers.
 *
 * The shape, and why:
 *
 * - **One pass per `sweep_seconds`.** A pass reads every tagged group exactly once, a few per tick,
 *   and the push happens when the pass ends. Reading continuously between pushes would burn ticks
 *   producing readings nobody sends; tying the push to the end of a pass also means a push carries
 *   one coherent look at the base rather than a mix of readings minutes apart.
 * - **Reading happens on the server thread**, because world access is not thread-safe and a sweep
 *   must never become a tick spike. The work is proportional to the number of tagged containers
 *   (tens, maybe hundreds) and reading an inventory is a few array reads.
 * - **The HTTP happens off it, and its results come back through [inbox].** Every field below is
 *   owned by the server thread and touched from nowhere else. An HTTP callback fires on the
 *   client's own executor, so it may not write them directly — it queues a change that the next
 *   tick applies. Before this, two threads shared plain `HashMap`s, which is not a subtle race:
 *   a concurrent resize corrupts the map or spins.
 * - **The push carries only what changed** against the last *confirmed* push, so a failure re-sends
 *   rather than silently dropping a change. It is otherwise stateless — a restart re-pushes
 *   everything once, which is why there is no resync protocol and nothing persisted here. The one
 *   thing a restart would otherwise forget, who is carrying a tagged shulker box, comes back from
 *   the webapp with the tag list ([rememberedCarriers]).
 */
class ReporterService(
    private val config: ReporterConfig,
    private val api: SeamApiClient,
    private val log: Logger,
    private val now: () -> Instant = Instant::now,
) {
    /** What `/seam status` shows. Read on the server thread, where commands also run. */
    data class Status(
        val taggedContainers: Int,
        val groups: Int,
        val lastPassEndedAt: Instant?,
        val lastPushAt: Instant?,
        val lastPushContainers: Int,
        val lastError: String?,
        val projectsWithoutItemsOfInterest: List<Int>,
    )

    // ── Server-thread state. Nothing here may be written from an HTTP callback. ─────────

    private var tags: List<TaggedContainer> = emptyList()
    private var interest: Map<Int, Set<String>> = emptyMap()

    /**
     * Who the webapp says is carrying each `in_transit` shulker box. Consulted only for a box this
     * reporter has not read since it started — once it has, [pending] knows better.
     */
    private var rememberedCarriers: Map<Long, Carrier> = emptyMap()

    /**
     * Tagged shulker boxes set down somewhere new, whose move the webapp has not confirmed yet
     * (MCO-630). While a box is here the sweep reads it at the new position, and its reading carries
     * that location until the push that sends it is accepted.
     */
    private val placements = mutableMapOf<Long, Placement>()

    /** Placements seen by [ShulkerStamp.onUseBlock], checked against the world on the next tick. */
    private val placementsToCheck = ArrayDeque<Pair<Long, Placement>>()

    /** Tags split into physical inventories — see [ContainerSweep.groupsOf]. A pass walks these. */
    private var groups: List<List<TaggedContainer>> = emptyList()

    /** Every tag id in [tags], kept with [groups]: a stamp with any other id is a dead tag's. */
    private var liveTagIds: Set<Long> = emptySet()

    /** How far into [groups] the current pass has got. */
    private var groupCursor = 0
    private var passActive = false
    private var passStartedAt: Instant? = null
    private var pushDue = false

    /** The latest reading per container, and the latest **confirmed** one. Their difference is the push. */
    private val pending = mutableMapOf<Long, ContainerSweep.Reading>()
    private val lastPushed = mutableMapOf<Long, ContainerSweep.Reading>()

    private var lastTagPull: Instant? = null
    private var lastPassEndedAt: Instant? = null
    private var lastPushAt: Instant? = null
    private var lastPushContainers = 0
    private var lastError: String? = null
    private var pullInFlight = false
    private var pushInFlight = false
    private var projectsWithoutInterest: List<Int> = emptyList()

    /** Work handed back from HTTP callback threads, applied on the server thread at the tick's top. */
    private val inbox = ConcurrentLinkedQueue<Runnable>()

    /** How one group of tags is read. The seam that lets the loop be tested without a world. */
    fun interface GroupReader {
        fun read(group: List<TaggedContainer>, itemsOfInterest: Set<String>): Map<Long, ContainerSweep.Reading>
    }

    /** Which stamped shulker boxes online players carry. The seam that keeps players out of tests. */
    fun interface CarriedReader {
        fun scan(): Sighting
    }

    /** Called every server tick, on the server thread. */
    fun tick(server: MinecraftServer) {
        // The callback fires before vanilla places the block, so the check waits until now.
        while (true) {
            val (tagId, at) = placementsToCheck.removeFirstOrNull() ?: break
            if (ShulkerStamp.stampAt(server, at) == tagId) boxPlaced(tagId, at)
        }
        tick(
            read = { group, wanted -> ContainerSweep.readGroup(server, group, wanted, liveTagIds) },
            carried = { ShulkerStamp.scan(server) },
        )
    }

    /** A stamped box may have been set down at [at]; checked against the world on the next tick. */
    fun checkPlacement(tagId: Long, at: Placement) {
        placementsToCheck += tagId to at
    }

    /**
     * A stamped shulker box is standing at [at], checked against the world. Back at its own
     * position it needs nothing; anywhere else its tag should follow it, so the sweep reads it there
     * from now on — and at once, so it is `ok` within one pass rather than one interval.
     */
    internal fun boxPlaced(tagId: Long, at: Placement) {
        val tag = tags.firstOrNull { it.id == tagId && it.kind == ContainerKind.SHULKER_BOX } ?: return
        if (tag.dimension == at.dimension && tag.x == at.x && tag.y == at.y && tag.z == at.z) {
            if (placements.remove(tagId) == null) return
        } else {
            if (placements[tagId] == at) return
            placements[tagId] = at
            log.info(
                "Tagged shulker box {} was set down at {} {},{},{}; its tag follows it",
                tagId, at.dimension, at.x, at.y, at.z,
            )
        }
        regroup()
        if (!passActive) passStartedAt = null
    }

    /**
     * The tagged shulker box at a position, for stamping it as it drops ([ShulkerStamp.onDrops]).
     * Called from block breaking, which is on the server thread like everything else here.
     */
    fun taggedShulkerAt(dimension: String, pos: BlockPos): Long? =
        effectiveTags().firstOrNull {
            it.kind == ContainerKind.SHULKER_BOX && it.dimension == dimension &&
                it.x == pos.x && it.y == pos.y && it.z == pos.z
        }?.id

    /**
     * The loop itself, with world access injected.
     *
     * A `MinecraftServer` cannot be constructed in a unit test, and the scheduling — one pass per
     * interval, the diff against the last *confirmed* push, the retry after a failure — is where
     * the bugs live, not in the block reads. So the reads come in through [GroupReader] and
     * `ReporterServiceTest` drives this against a loopback webapp.
     */
    internal fun tick(read: GroupReader, carried: CarriedReader = CarriedReader { Sighting.NONE }) {
        while (true) (inbox.poll() ?: break).run()

        val instant = now()
        if (shouldPullTags(instant)) pullTags(instant)
        if (!passActive && shouldStartPass(instant)) startPass(instant)
        if (passActive) advancePass(read, carried)
        if (pushDue && !pushInFlight) push(now())
    }

    fun status(): Status = Status(
        taggedContainers = tags.size,
        groups = groups.size,
        lastPassEndedAt = lastPassEndedAt,
        lastPushAt = lastPushAt,
        lastPushContainers = lastPushContainers,
        lastError = lastError,
        projectsWithoutItemsOfInterest = projectsWithoutInterest,
    )

    // ── Tags ───────────────────────────────────────────────────────────────────

    private fun shouldPullTags(instant: Instant): Boolean {
        if (pullInFlight) return false
        val last = lastTagPull ?: return true
        return last.plusSeconds(TAG_PULL_SECONDS).isBefore(instant)
    }

    private fun pullTags(instant: Instant) {
        pullInFlight = true
        lastTagPull = instant
        api.getReporterTags(config.seamWorldId).whenComplete { result, thrown ->
            inbox += Runnable {
                pullInFlight = false
                when {
                    thrown != null -> fail("Could not pull container tags", thrown.javaClass.simpleName)
                    // ⚠ ApiResult has three variants. Falling through to a catch-all `else` here
                    // logged "unknown" for every Failure — i.e. for every unreachable webapp,
                    // which is the one case where the reason is the whole message.
                    result is ApiResult.Failure -> fail("Could not pull container tags", result.describe())
                    result is ApiResult.Ok -> applyTags(
                        result.value.containers.map {
                            TaggedContainer(
                                id = it.id,
                                projectId = it.projectId,
                                dimension = it.dimension,
                                x = it.x, y = it.y, z = it.z,
                                groupKey = it.groupKey,
                                kind = it.kind,
                                stamped = it.stamped,
                            )
                        },
                        result.value.itemsOfInterest.associate { it.projectId to it.itemIds.toSet() },
                        result.value.containers.mapNotNull { tag ->
                            val by = tag.location?.player
                            val onPlayer = tag.location?.kind == LOCATION_CARRIED ||
                                tag.location?.kind == LOCATION_ENDER_CHEST
                            if (tag.state != ContainerSweep.STATE_IN_TRANSIT || !onPlayer || by == null) null
                            else tag.id to Carrier(by.uuid, by.name)
                        }.toMap(),
                    )
                    result is ApiResult.Error ->
                        fail("Could not pull container tags", "${result.status} ${result.code}")
                    else -> fail("Could not pull container tags", "unknown")
                }
            }
        }
    }

    /** Applied on the server thread, from [inbox]. */
    private fun applyTags(
        pulled: List<TaggedContainer>,
        pulledInterest: Map<Int, Set<String>>,
        pulledCarriers: Map<Long, Carrier>,
    ) {
        // A changed tag list starts a pass on the next tick rather than waiting out the interval.
        // Without this the very first sweep is a whole `sweep_seconds` after boot — the tag list
        // arrives *after* the boot pass has already run against an empty one — so someone who has
        // just tagged a chest watches an empty world settings page and concludes it does not work.
        val changed = pulled != tags
        if (changed) {
            passStartedAt = null
            // The one log line that answers "did it see the chest I just tagged?". It fires only
            // when the list actually changes, so a steady base is silent — but a reporter that
            // says nothing at all is indistinguishable from a broken one, and that is exactly how
            // it feels from the far side of a webapp you are also still testing.
            log.info("Now sweeping {} tagged container(s) for world {}", pulled.size, config.seamWorldId)
        }

        tags = pulled
        interest = pulledInterest
        rememberedCarriers = pulledCarriers
        placements.keys.retainAll(pulled.map { it.id }.toSet())
        regroup()

        // A tag that has gone away must stop occupying the diff, or a later tag reusing its id
        // would be skipped as "unchanged".
        val live = pulled.map { it.id }.toSet()
        lastPushed.keys.retainAll(live)
        pending.keys.retainAll(live)
        // A re-tag clears the webapp's stamp (MCO-873). A container this reporter already stamped
        // reads the same as before, so the diff would never send `stamped` again; forgetting the
        // confirmed reading makes the next pass send it.
        for (tag in pulled) {
            if (!tag.stamped && lastPushed[tag.id]?.stamped == true) lastPushed.remove(tag.id)
        }

        // A tagged project with nothing to measure reports nothing, by design — but from the
        // outside that is indistinguishable from a broken sweep, so it is worth one line. Only
        // when the set changes: this runs every minute.
        val silent = pulled.map { it.projectId }.distinct().filter { interest[it].isNullOrEmpty() }.sorted()
        if (silent != projectsWithoutInterest) {
            projectsWithoutInterest = silent
            if (silent.isNotEmpty()) {
                log.info(
                    "Tagged containers belong to project(s) {} which have no target or plan items — " +
                        "nothing to measure there until something is added to the project.",
                    silent.joinToString(", "),
                )
            }
        }
    }

    /** The tags as the sweep should read them: the webapp's, with unconfirmed moves applied. */
    private fun effectiveTags(): List<TaggedContainer> =
        if (placements.isEmpty()) tags
        else tags.map { tag -> placements[tag.id]?.let { tag.movedTo(it) } ?: tag }

    private fun regroup() {
        groups = ContainerSweep.groupsOf(effectiveTags())
        liveTagIds = tags.mapTo(HashSet()) { it.id }
        if (groupCursor > groups.size) groupCursor = groups.size
    }

    // ── The sweep ──────────────────────────────────────────────────────────────

    private fun shouldStartPass(instant: Instant): Boolean {
        val last = passStartedAt ?: return true
        return last.plusSeconds(config.sweepSeconds.toLong()).isBefore(instant)
    }

    private fun startPass(instant: Instant) {
        passStartedAt = instant
        groupCursor = 0
        passActive = true
    }

    /**
     * Reads up to `reads_per_tick` containers of the current pass, continuing where the last tick
     * stopped, and ends the pass once every group has been visited.
     *
     * With 100 tagged containers and the default 8 reads per tick a pass takes about 13 ticks —
     * under a second, and invisible in tick time. Then nothing until the next interval.
     */
    private fun advancePass(read: GroupReader, carried: CarriedReader) {
        var budget = config.readsPerTick
        // Players are looked at once per tick, and only in a tick that reaches a shulker box — so
        // the position and the inventories are read in the same tick, and a box picked up between
        // the two looks is not briefly in neither place.
        var sighting: Sighting? = null
        var placementsChanged = false
        while (budget > 0 && groupCursor < groups.size) {
            val group = groups[groupCursor++]
            // The union of the members' interests: a group is one inventory, and whichever member
            // ends up holding the counts, every member's project should get what it asked for.
            val wanted = group.flatMapTo(mutableSetOf()) { interest[it.projectId].orEmpty() }
            val readings = read.read(group, wanted)
            for (member in group) {
                val reading = if (member.kind == ContainerKind.SHULKER_BOX) {
                    CarriedShulkers.resolve(
                        tagId = member.id,
                        position = readings[member.id],
                        sighting = sighting ?: carried.scan().also { sighting = it },
                        lastCarrier = lastCarrierOf(member.id),
                        interest = interest[member.projectId].orEmpty(),
                    )
                } else {
                    readings[member.id]
                }
                // A box read where it was set down asks for its tag to follow. One that is no
                // longer there — picked up again, or gone — is back to the ordinary rule above.
                val placed = placements[member.id]
                val withMove = when {
                    placed == null || reading == null -> reading
                    reading.state == ContainerSweep.STATE_OK -> reading.copy(movedTo = placed)
                    reading.state == ContainerSweep.STATE_UNREADABLE -> reading
                    else -> {
                        placements.remove(member.id)
                        placementsChanged = true
                        reading
                    }
                }
                if (withMove != null) pending[member.id] = withMove
            }
            budget -= group.size
        }
        if (groupCursor >= groups.size) {
            // Regrouping mid-pass would shift the cursor under the walk, so it waits for the end.
            if (placementsChanged) regroup()
            passActive = false
            lastPassEndedAt = now()
            pushDue = true
        }
    }

    /** Who had this box at its last `in_transit` reading — this reporter's, else the webapp's. */
    private fun lastCarrierOf(tagId: Long): Carrier? {
        val last = pending[tagId] ?: return rememberedCarriers[tagId]
        return last.carrier
    }

    // ── The push ───────────────────────────────────────────────────────────────

    /**
     * Pushes what changed since the last confirmed push. An empty payload still goes — that is the
     * heartbeat, and the only thing that tells world settings a server is alive but has nothing to
     * say. The first one leaves at boot, so a bad token is a log line within a tick rather than a
     * sweep interval later.
     */
    private fun push(instant: Instant) {
        pushInFlight = true
        pushDue = false

        val changed = pending.filterTo(mutableMapOf()) { (id, reading) -> lastPushed[id] != reading }
        val boxes = tags.filter { it.kind == ContainerKind.SHULKER_BOX }.associateBy { it.id }
        val body = ReporterContentsRequest(
            worldId = config.seamWorldId,
            sweptAt = instant.toString(),
            reporterVersion = REPORTER_VERSION,
            containers = changed.map { (id, reading) ->
                ReportedContainerDto(
                    id = id,
                    state = reading.state,
                    seenAt = instant.toString(),
                    items = reading.counts.map { ReportedItemDto(it.key, it.value) },
                    location = locationOf(reading, boxes[id]),
                    stamped = reading.stamped,
                )
            },
        )

        api.pushReporterContents(body).whenComplete { result, thrown ->
            inbox += Runnable {
                pushInFlight = false
                when {
                    thrown != null -> fail("Could not push container contents", thrown.javaClass.simpleName)
                    result is ApiResult.Failure -> fail("Could not push container contents", result.describe())
                    result is ApiResult.Ok -> {
                        // Only a confirmed write advances the baseline. A failed push leaves it
                        // alone, so the next one re-sends rather than dropping a change.
                        // "The webapp is accepting what we send" is worth saying exactly once —
                        // at the first accepted push, and again after recovering from a failure.
                        if (lastPushAt == null) {
                            log.info("Seam reporter: the webapp accepted its first push. Connection is working.")
                        } else if (lastError != null) {
                            log.info("Seam reporter: pushing again after an error.")
                        }
                        lastPushed.putAll(changed)
                        lastPushAt = instant
                        lastPushContainers = changed.size
                        lastError = null
                        settle(changed)
                        if (result.value.rejected > 0) {
                            fail(
                                "The webapp rejected ${result.value.rejected} container(s)",
                                "not this world's — check seam_world_id",
                            )
                        }
                    }
                    result is ApiResult.Error ->
                        fail("Could not push container contents", "${result.status} ${result.code}")
                    else -> fail("Could not push container contents", "unknown")
                }
            }
        }
    }

    /**
     * Where a reading says a tagged shulker box is, for the push (MCO-873). Every box reading that
     * knows sends it, not only a move, so the webapp's copy is where a restarted reporter starts
     * looking. On a player for `in_transit`; set down for `ok`, at its new place or its tag's
     * position. `missing` and `unreadable` say nothing, and the webapp keeps where it was last seen.
     * Anything but a box is always at its own position, and sends nothing.
     */
    private fun locationOf(reading: ContainerSweep.Reading, box: TaggedContainer?): LocationDto? {
        if (box == null) return null
        val carrier = reading.carrier
        if (carrier != null) {
            val kind = if (reading.inEnderChest) LOCATION_ENDER_CHEST else LOCATION_CARRIED
            return LocationDto(kind = kind, player = CarrierDto(carrier.uuid, carrier.name))
        }
        if (reading.state != ContainerSweep.STATE_OK) return null
        val at = reading.movedTo ?: Placement(box.dimension, box.x, box.y, box.z)
        return LocationDto(LOCATION_PLACED, at.dimension, at.x, at.y, at.z)
    }

    /**
     * What an accepted push means for the tags it named. The webapp does not refuse a move, so a
     * move is now the tag's position, and this reporter adopts it rather than waiting a minute for
     * the next pull. Otherwise the next pass would read the old position and undo it. A container
     * reported `gone` has no tag any more, so it is not read again. A container now stamped is
     * known to be, so one without the stamp is another.
     */
    private fun settle(pushed: Map<Long, ContainerSweep.Reading>) {
        var regroup = false
        val removed = mutableSetOf<Long>()
        for ((id, reading) in pushed) {
            if (reading.state == ContainerSweep.STATE_GONE) {
                removed += id
                continue
            }
            if (reading.stamped) tags = tags.map { if (it.id == id && !it.stamped) it.copy(stamped = true) else it }
            val to = reading.movedTo ?: continue
            if (placements[id] == to) placements.remove(id)
            tags = tags.map { if (it.id == id) it.movedTo(to) else it }
            // The confirmed reading, minus the move it no longer needs to ask for.
            val settled = reading.copy(movedTo = null)
            lastPushed[id] = settled
            if (pending[id] == reading) pending[id] = settled
            regroup = true
        }
        if (removed.isNotEmpty()) {
            log.info("Seam reporter: {} tagged container(s) are gone, and the webapp removed their tags", removed.size)
            tags = tags.filterNot { it.id in removed }
            placements.keys.removeAll(removed)
            pending.keys.removeAll(removed)
            lastPushed.keys.removeAll(removed)
            regroup = true
        }
        if (regroup) regroup()
    }

    /** One place for "it did not work", so `/seam status` can show the same thing the log said. */
    private fun fail(what: String, detail: String) {
        lastError = "$what: $detail"
        log.warn("{}: {}", what, detail)
    }

    companion object {
        /** How often the tag list and items_of_interest are re-pulled. */
        const val TAG_PULL_SECONDS = 60L

        /**
         * Reported to the webapp so world settings can say which build is talking. Pinned to
         * `gradle.properties`' `modVersion` by `ReporterServiceTest`, so it cannot drift.
         */
        const val REPORTER_VERSION = "0.3.0+1.21.11"
    }
}
