# History Keeper

Server-side NeoForge mod for Minecraft 1.21.1 (built for All The Mods 10) that records
everything players do and stores it in **SQL** instead of flat files. Inspired by
CoreProtect and Essential Core.

- **Purely server side.** Clients need nothing; all UI is vanilla chat and vanilla chest screens.
- **One dependency.** Only the SQLite JDBC driver is bundled. MySQL/MariaDB is supported if you
  drop a connector jar on the server classpath.
- **Never blocks the tick.** Game threads only enqueue rows; dedicated writer threads batch-insert them.

## Install

1. Download the jar from CurseForge or the GitHub releases, or build it with `./gradlew build`
   (`build/libs/historykeeper-<version>.jar`).
2. Drop the jar into the server's `mods/` folder. Do not install on clients.
3. Start the server once; `config/historykeeper.toml` is created with defaults.

By default it uses SQLite at `<server>/historykeeper/history.db`, which needs zero setup.

## Storage

```toml
storage_type = "sqlite"   # or "mysql"
host = "localhost"
port = 3306
database = "historykeeper"
user = "root"
password = ""
table_prefix = "hk_"
```

For MySQL/MariaDB, place the connector jar in the server's classpath (for example
`mods/` if it is a jar-in-jar friendly build, or the launch classpath) and set
`storage_type = "mysql"`.

### Tables

| Table | Purpose |
|---|---|
| `players` | uuid to name mapping, first/last seen |
| `actions` | generic log: interactions, chat, commands, sessions, items, deaths |
| `blocks` | block break/place/explode/flow/burn/mob/machine with old and new state plus block-entity NBT |
| `container_tx` | items taken from / put into containers, diffed on close, and items moved by hoppers |
| `inv_backups` | gzipped inventory and ender chest snapshots |
| `chunk_backups` | gzipped chunk snapshots |
| `rollbacks` | rollback operations with undo data |

## What is logged

`block_break`, `block_place`, `explosions`, `fluids`, `fire`, `mob_changes`, `machines`, `command_changes`, `interactions`, `containers`, `hoppers`, `chat`, `commands`,
`console_commands`, `sessions`, `item_pickups`, `item_drops`, `dimensions`, `entity_death`,
`entity_kills`, `server_events`, plus admin actions such as opening someone's inventory.
Each category can be toggled in the config, and commands can be filtered with `command_blacklist`
so logins and passwords are never stored.

### Lava, water, fire and mobs

These are filed under the player who set them off: whoever emptied the bucket, lit the fire or the TNT,
shot the projectile or built the wither. Fluids and fire keep that owner while they spread, so a
rollback of one player takes back the damage their lava did as well. Without a player the actor is
`#lava`, `#water`, `#fire`, `EXPLOSION` or the mob's name, and then only blocks that were destroyed
are recorded, not plants, leaves or natural flow.

- A flow that repeats at the same place, such as in a cobblestone generator, is recorded three
  times per ten minutes.
- Who owns a fluid or fire is kept in memory. What still spreads after a restart has no owner.
- What machines place without telling other mods is not recorded, except for lava and fire. What they
  break is, see below.

### Filtering out fake players

Automation mods act through fake players, and on a busy modded server those can produce orders of
magnitude more block activity than every real player combined — none of it grief. `actor_blacklist`
drops their rows before they are ever queued:

```toml
actor_blacklist = ["[JustDiresFakePlayer]", "rftools_builder"]
```

Matching is on the **whole name** and case-insensitive, unlike `command_blacklist`, which is a
substring test. That is deliberate: a substring rule would mean blacklisting `Fox` also silently
stopped logging `Foxy`, and the gap would only show up when someone needed the history. Empty by
default, so nothing is dropped unless asked for. `/hk status` reports a `filtered` count and lists
the active entries, so the rule is never invisible.

### Filtering out dimensions

Disposable mining/resource dimensions are the other firehose: one quarry session can write tens
of millions of rows that answer no investigative question, because those dimensions reset anyway.
`dimension_blacklist` drops every row from a listed dimension before it is queued:

```toml
dimension_blacklist = ["allthemodium:mining"]
```

Matching is whole-id and case-insensitive, like `actor_blacklist`, and filtered rows count into
the same `filtered` counter in `/hk status`.

That also hides who built or emptied something there. Where players have bases or shops in such a
dimension, use `dimension_break_blacklist` instead: it drops only blocks broken by quarries, other
machines, explosions, mobs and natural lava or fire, and keeps placements, blocks broken by hand, containers, hoppers and any
broken block that held data.

```toml
dimension_break_blacklist = ["allthemodium:mining"]
```

### Machines and nukes

Blocks broken by drills, contraptions and other machines are filed under whoever placed the machine,
which is looked up in the block log. A contraption counts for whoever placed the block that started
it, such as the mechanical piston. When nobody is known, for instance because the placement was
purged, the name is the machine's, such as `#mechanical_drill`. Where a machine keeps breaking blocks
at the same position, only the first three are recorded until it has stopped there for ten minutes,
so farms and generators do not fill the database.

TNT stays with whoever placed it when pistons move it, and belongs to the dispenser's owner when it
comes out of one. The explosions of Draconic Evolution's reactor and Industrial Foregoing's Infinity
Nuke, which other mods are not told about, are recorded as well.

### Hoppers

`log_hoppers` records what hoppers take from players, pick up after them, or push into containers,
for vanilla hoppers and PneumaticCraft's omnidirectional hopper. Moves are summed, so a hopper
writes at most one row per item every 10 minutes unless a player is involved. Moves without a
player have the actor `#hopper`; list it in `actor_blacklist` to keep only the ones with a player.
Pipes and other mods' item transport are not recorded.

## Storage format

Since 1.2.0 the block log is normalized: actor names, dimension ids and serialized block states
live once in dictionary tables (`hk_actors`, `hk_dims`, `hk_states`) and `hk_blocks` references
them by INT id, cutting the per-row cost to roughly a quarter. On MariaDB the high-volume tables
are additionally created with `PAGE_COMPRESSED=1` (skipped on MySQL and SQLite, where the
mechanism differs or does not exist).

A pre-1.2.0 database is migrated automatically: at boot the old `hk_blocks` is renamed aside
(a metadata-only operation), logging continues into the new schema immediately, and a background
thread copies the old rows over newest-first in small slices, then drops the old table. `/hk
status` shows the remaining row count while it runs. Rows older than `purge_days` or matching
the blacklists are dropped instead of copied. Until a row is migrated it is invisible to
`/hk inspect` and rollback - recent history comes back within minutes because newest rows go
first. An interrupted migration resumes at the next boot.

## Commands

Alias: `/historykeeper`, `/hk`, `/hkeeper`. All require permission level 2.

| Command | Description |
|---|---|
| `/hk help [topic]` | command reference; topics are inspect, rollback, backup, inventory, admin |
| `/hk status` | queue size, rows written, writer threads, last backups, memory |
| `/hk inspect` | toggle inspector; break or right-click a block to see its history |
| `/hk inspect block <x> <y> <z> [page]` | block history with clickable pagination |
| `/hk inspect player <name> [page]` | a player's action history |
| `/hk inspect block <x> <y> <z> export` / `/hk inspect player <name> export` | write that history to `historykeeper/exports/*.csv`; also the `[Export]` button under every page |
| `/hk player <name>` | list that player's inventory backups |
| `/hk chunk` | backups and recent builders for the chunk you stand in |
| `/hk inventory <name>` | open an online or offline player's inventory, editable |
| `/hk enderchest <name>` | same for the ender chest |
| `/hk curios <name>` | look at an online or offline player's Curios slots, read-only; chat lists which slot holds what |
| `/hk backup all\|players\|chunks` | force a backup now |
| `/hk rollback area <radius> <seconds> [player] [at <x> <z> [dimension]]` | revert logged block changes; with a player, blocks others changed since are left alone |
| `/hk rollback chunk <radius> <backup>` | restore chunk snapshots around you |
| `/hk rollback player <name> <backup> [enderchest]` | restore an inventory snapshot |
| `/hk undo` | revert the last rollback, in whichever dimension it was |
| `/hk pause` / `/hk resume` | stop and restart logging |
| `/hk reload` | reload the config |
| `/hk purge [days]` | delete records older than N days (defaults to `purge_days`) |
| `/hk vacuum` | return space freed by a purge to the disk |

An export holds up to 5000 rows per source table (the chat view stops at 200-300), newest first,
with UTC timestamps. Small exports also get a `[Copy]` button that puts the CSV on the clipboard
of whoever ran it, for staff without access to the server's files. Works from the console too.

`/hk` buttons are chat commands, and vanilla kicks a non-op for spamming after about ten quick
ones. History Keeper refunds that spam count for its own commands, so staff without op can page
freely; everything else they type is still counted.

`/hk curios` reads the data Curios saves with the player rather than calling its API, so there is
no dependency: without Curios, or for a player with no slots, it just says so. Cosmetic slots are
shown too (occupied ones), since they hold real items.

Editing an offline player's inventory writes their `.dat` file directly and keeps a
`.dat_hkold` copy as a safety net.

## Performance notes

- Writes are batched (`batch_size`, `flush_interval_ms`) inside a single transaction.
- Snapshots are gzipped NBT blobs.
- `chunk_backup_minutes` is 0 by default because full chunk snapshots are expensive;
  area rollback from the `blocks` log covers most griefing cases without it.
- `purge_days` keeps the database from growing forever.

## Releasing

1. Bump `mod_version` in `gradle.properties` and add a `## <version>` section at the top of
   `CHANGELOG.md`; that section becomes the release notes.
2. Merge to `main`, then push a tag named after the version, e.g. `v1.2.2`.
3. The release workflow checks that the tag and changelog match, builds, and uploads the jar to
   CurseForge (marked server-only, NeoForge, Java 21).

The Forge 1.12.2 build has its own version and changelog in `legacy/1.12.2-forge`; push a tag such as
`forge-1.12.2/v1.3.0` to release it.

Publishing is configured through repository variables `PUB_CURSEFORGE_PROJECT_ID`,
`PUB_MODS_ENABLE=true` and `PUB_DRY_RUN=false`, and the secret `PUB_CURSEFORGE_TOKEN`. Without
them `publishMods` is a dry run.

## License

MIT

## Scaling to 20GB+

The mod is designed for databases that grow into tens of gigabytes.

- **Sargable lookups.** Text columns use `COLLATE NOCASE` (SQLite) or MySQL's default
  case-insensitive collation, so `actor = ?` uses an index instead of a full scan.
  `EXPLAIN QUERY PLAN` confirms `SEARCH ... USING INDEX idx_blk_actor` where a
  `LOWER(actor)` predicate would degrade to `SCAN`.
- **Chunked purge.** Retention deletes in 10k-row slices with a `ts` index on every
  purged table, so it never holds a multi-minute write lock. Inventory snapshots are
  included, since those blobs dominate disk use. SQLite does not return freed pages to
  the OS by itself, so run `/hk vacuum` afterwards to actually shrink the file.
- **Bounded rollbacks.** A rollback is capped at 200k changes and applied 2k blocks
  per tick, so the server keeps ticking instead of hitting the watchdog.
- **Palette chunk snapshots.** Chunks store a block-state palette plus an index array
  rather than one NBT tag per block, which is dramatically smaller and faster.
- **Explosion summaries.** Blasts above `explosion_block_limit` (default 5000) are
  logged as one summary row instead of thousands of individual rows. All blasts and nukes together
  can log `explosion_budget` blocks (100000) at once and `explosion_budget_per_minute` (5000) more
  every minute, so a machine that sets off TNT all day does not fill the database.
- **Backpressure.** Rows queue up to `queue_limit`, after which new ones are dropped
  and counted, visible as `dropped` in `/hk status`.
- **SQLite tuning.** WAL with a 16MB autocheckpoint, a 64MB page cache, and a 256MB
  memory map. Past roughly 20GB, or with many concurrent admins running lookups,
  MySQL/MariaDB is the better choice because SQLite allows only one writer.
