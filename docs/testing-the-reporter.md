# Testing the reporter in a real instance

The Phase B reporter (MCO-534, MCO-260, MCO-535) reads tagged containers and pushes what it finds
to mc-org. This is how to watch that happen end to end.

Tags can be made in-game (empty hand + sneak + right-click a container, or the tag keybind —
MCO-261). This walkthrough uses [`scripts/seam-tag.sh`](../scripts/seam-tag.sh) instead, because it
is repeatable and can tag a hundred containers at once; it calls the same `/api/v1` endpoints the
gesture does. *(Said the gesture was "not built yet" until Phase C merged.)*

## 0. A webapp to talk to

Local is the right place to start: it is the same code as production, and a mistake costs nothing.

```bash
cd mc-org/webapp
./scripts/start-db.sh          # postgres in docker
./scripts/migrate-locally.sh   # schema to v2.69.0 or later — the reporter needs it
./scripts/run.sh --env local   # http://localhost:8080
```

## 1. A world, a project, and something to measure

The reporter only reports items a project actually asks for — its gathering targets plus its plan
items. **A project with no targets measures nothing**, correctly and silently, so pick one in
`RESOURCE_GATHERING` with resources on it. `scripts/seam-tag.sh projects <world_id>` lists them
with their stage.

## 2. Tag some containers

```bash
cd seam-mod
export SEAM_API_BASE_URL=http://localhost:8080   # omit for app.seam.gg
./scripts/seam-tag.sh login                      # device-code, same flow as the mod
./scripts/seam-tag.sh worlds
./scripts/seam-tag.sh projects 1
./scripts/seam-tag.sh tag 1 2 100 64 200 barrel  # world, project, x, y, z, kind
```

Tag positions that exist in the world you are about to load — the sweep reports a tag pointing at
thin air as `missing`, which is correct and unexciting.

**A joined double chest is two tags sharing one `group_key`**, and the group key must be one of the
two positions:

```bash
./scripts/seam-tag.sh tag 1 2 10 64 20 chest minecraft:overworld 10,64,20
./scripts/seam-tag.sh tag 1 2 11 64 20 chest minecraft:overworld 10,64,20
```

The sweep reads such a pair once and reports the other half as empty. Tagging only one half also
works; tagging both without a shared key would count the pair twice, and the webapp's adjacency
check on `group_key` is what stops a typo doing something worse.

## 3. Mint a reporter token

In the webapp: **world settings → Connected server → Generate token**. It is shown once.

It is world-scoped and cannot do anything else — in particular it **cannot tag**, because tagging
records who did it. That is why step 2 signs in as you and this step does not.

## 4. Connect the server

**Use `runServer` and join it with your ordinary Minecraft client.** Not `runClient` — for the
reporter it is worse in every way that matters:

- It is the **real dedicated-server path**, not singleplayer's integrated one.
- `/seam connect` belongs in a console. Minecraft logs commands players type, so a token typed in
  chat lands in the server log; `/seam` says so when you do it, and the fix is to revoke and
  re-mint.
- **Your client needs no mod.** The mod registers no blocks, items or packets and the two halves
  never speak to each other, so a vanilla 1.21.11 client connects to a server running it.
- It sidesteps the dev client entirely — including WSL2's raw-mouse problem (README § WSL2
  dev-client performance).

```bash
./gradlew runServer          # localhost:25565, console on stdin
```

Then, in that console:

```
/seam connect 1 <token>
```

`runServer` and `runClient` both set `-Dseam.apiBaseUrl=http://localhost:8080`, so the URL argument
is only needed to point somewhere else (`-PseamApiBaseUrl=…` changes the default). A **shipped**
jar with no override defaults to `https://app.seam.gg`.

`run/server.properties` is `online-mode=true`, so join with your real account. To run `/seam`
in-game rather than in the console, `op <your-name>` first — but prefer the console, for the reason
above.

<details>
<summary>Singleplayer instead</summary>

`main` also runs in singleplayer's integrated server, so the code path is the same. **Create the
world with cheats allowed**: `/seam` is owners-only and a singleplayer host without cheats is
permission level 0, so the command does not appear at all — indistinguishable from the mod failing
to load. On WSL2 also turn Raw Input off (Options → Controls → Mouse Settings), or the camera whips
around no matter where the sensitivity slider is.

</details>

## 5. Watch it work

```
/seam status
```

It reports what the reporter has actually managed to do, not just that it is switched on: how many
containers are tagged, when the last pass finished, when the last push was accepted and how many
containers it carried, and the last problem if there was one.

The first push leaves at boot, before any sweep, precisely so that a bad token is a line in the log
within a tick instead of a sweep interval later.

From the other side:

```bash
./scripts/seam-tag.sh tags 1      # per container: state, and when it was last seen
./scripts/seam-tag.sh storage 1   # the measured totals per project and item
```

## What "working" looks like

- Every tagged container's `state` goes from `unreadable` to `ok` once its chunk has been loaded.
- `storage` shows counts that match what is in the chests, for the items the project asked for and
  no others.
- Putting more into a chest changes the number within one sweep interval (30s by default).
- Changing **nothing** produces no further pushes. The reporter sends only what changed, so a quiet
  base is quiet — a push per interval carrying the whole world would be a bug.
- Breaking a tagged chest reports it `gone` **once**, and its tag is removed, stock and all
  (MCO-873). A chest placed there afterwards is untagged. So is a tag on an empty position, at its
  first read. `data get block <x> <y> <z> components` shows the stamp the sweep writes:
  `{"minecraft:custom_data": {seam_notebook: {tag_id: <id>L}}}`.
- Walking away until the chunk unloads changes nothing: the last reading stands, because nobody was
  there to change it.

## Tuning

`config/seam-notebook-server.json`, written by `/seam connect`, holds `sweep_seconds` (default 30)
and `reads_per_tick` (default 8) as well as the connection. Both are clamped on load, so a
hand-edited absurdity slows the sweep down rather than stalling the tick loop. Editing the file
needs a restart; `/seam connect` does not.

## Re-running the contract check without Minecraft

`ReporterAgainstRealWebappTest` drives the real reporter against a real mc-org with the block reads
faked. It is skipped unless pointed at one, and it is much faster than launching a client:

```bash
SEAM_SMOKE_BASE_URL=http://localhost:8080 \
SEAM_SMOKE_TOKEN=<reporter token> \
SEAM_SMOKE_WORLD_ID=1 \
./gradlew test --tests '*ReporterAgainstRealWebappTest*'
```

## Players without a client: Carpet bots

Anything that needs a player — a shulker box carried, its carrier logging off, a box set down
somewhere new (MCO-548, MCO-630) — can be driven from the server console with
[Carpet](https://modrinth.com/mod/carpet)'s fake players, with no game client at all. A fake player
is a real `ServerPlayerEntity`: it is in the player list the reporter scans, it picks items up, and
its block use goes through the same server code as a person's, so `UseBlockCallback` and the loot
table fire for it exactly as they would for you. *(First used 2026-12-10, to run MCO-548's and
MCO-630's acceptance criteria end to end.)*

It is a **test-time dependency only**. It goes in `run/mods/`, which is gitignored, never in
`build.gradle.kts`:

```bash
# Carpet for 1.21.11; check the hash against Modrinth's before running it
curl -sSfL -o run/mods/fabric-carpet-1.21.11-1.4.194.jar \
  "https://cdn.modrinth.com/data/TQTTVgYE/versions/HzPcczDK/fabric-carpet-1.21.11-1.4.194%2Bv251223.jar"
echo "$(curl -s https://api.modrinth.com/v2/version/HzPcczDK | jq -r '.files[0].hashes.sha512')  run/mods/fabric-carpet-1.21.11-1.4.194.jar" | sha512sum -c -
```

Leave `online-mode=true`: Carpet spawns offline-profile bots on an online server by default.

**Two `run/server.properties` settings, or the test silently does nothing:**

- `pause-when-empty-seconds=-1`. A 1.21.2+ server stops ticking 60 s after the last player leaves,
  and the reporter ticks with it — so a test that logs its only bot off, or never had one, looks
  exactly like a reporter that stopped working. (Harmless in production: with nobody online, nothing
  can change.)
- A flat world (`level-type=minecraft\:flat`, and a fresh `level-name` so your real test world is
  untouched) keeps coordinates predictable: the surface is y = -61, so you stand at -60.

**A console you can script.** `runServer` reads commands from stdin, so feed it from a file and
append to that file — no RCON needed:

```bash
: > /tmp/console.in
tail -n0 -f /tmp/console.in | ./gradlew runServer --console=plain > /tmp/server.log 2>&1 &
echo "seam connect <world_id> <token>" >> /tmp/console.in
```

### The recipe

```
difficulty peaceful            # a survival bot left alone at night gets killed by a zombie
time set day
forceload add 0 0 32 32        # keep the test area loaded with nobody near it
player Bob spawn at 2.5 -60 2.5 facing 0 0 in minecraft:overworld in survival
```

| To… | Console |
|---|---|
| Fill a tagged container | `setblock 0 -59 0 minecraft:shulker_box` then `item replace block 0 -59 0 container.0 with minecraft:stone 20` |
| Break a block **through the loot table** (the stamp is added here) | `setblock 0 -59 0 air destroy` |
| Let the bot pick the drop up | `execute as @e[type=item] run data get entity @s Pos`, then `tp Bob <that x y z>` — the pickup range is about a block, and the drop is thrown |
| Hand the bot a stamped box directly | `item replace entity Bob hotbar.0 with minecraft:shulker_box[minecraft:container=[{slot:0,item:{id:"minecraft:stone",count:20}}],minecraft:custom_data={seam_notebook:{tag_id:1L}}]` |
| Place what is in its hand | `player Bob look at 3.5 -60 4.5` (the top face of the block under the target) then `player Bob use once`. Reach is about 4.5 blocks; `tp` it closer first |
| Log it off | `player Bob kill` — a disconnect, not a death: the inventory is saved, nothing drops |
| Bring it back | `player Bob spawn … in survival` — the inventory comes back with it |
| Put a stamped box in its ender chest | `item replace entity Bob enderchest.0 with minecraft:shulker_box[minecraft:container=[{slot:0,item:{id:"minecraft:stone",count:20}}],minecraft:custom_data={seam_notebook:{tag_id:1L}}]` |
| Take it back out of the ender chest | `item replace entity Bob enderchest.0 with air` |
| Lose the box while online | `clear Bob minecraft:shulker_box` (the ender chest is not cleared by this) |
| Inspect | `data get entity Bob Inventory`, `data get block 3 -60 4` |

**Respawn the bot with `in survival` every time.** A bare `player Bob spawn` brought it back in
creative, where placing a block does not use up the item. The bot then held a copy of a box that was
also standing in the world, and that looks like a duplication bug in the mod. It isn't one.

A **dispenser** places a shulker box through the same `BlockItem.place` as a player, so it is a
player-free way to check what placing does to a block entity — that is how the stamp was first
seen to survive placement.

Watch it from the webapp side with `scripts/seam-tag.sh tags <world>` and `storage <world>`, or on
the project page: a carried box shows as "Bob is carrying 1 tagged shulker box", and one in the ender
chest as "1 tagged shulker box is in Bob's ender chest".

### Still needs a real client

The HUD is client-side, so a bot cannot show it. Neither can a bot show what a person playing would
notice. Before a release, run the same steps once by hand in a real client.
