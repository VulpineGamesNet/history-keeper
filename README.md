# History Keeper

Server-side NeoForge mod for Minecraft 1.21.1 (built for All The Mods 10) that records
everything players do and stores it in **SQL** instead of flat files. Inspired by
CoreProtect and Essential Core.

- **Purely server side.** Clients need nothing; all UI is vanilla chat and vanilla chest screens.
- **One dependency.** Only the SQLite JDBC driver is bundled. MySQL/MariaDB is supported if you
  drop a connector jar on the server classpath.
- **Never blocks the tick.** Game threads only enqueue rows; dedicated writer threads batch-insert them.

## Install

1. Build with `./gradlew build` (or grab `build/libs/historykeeper-1.0.0.jar`).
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
| `blocks` | block break/place/explode with old and new state plus block-entity NBT |
| `container_tx` | items taken from / put into containers, diffed on close |
| `inv_backups` | gzipped inventory and ender chest snapshots |
| `chunk_backups` | gzipped chunk snapshots |
| `rollbacks` | rollback operations with undo data |

## What is logged

`block_break`, `block_place`, `explosions`, `interactions`, `containers`, `chat`, `commands`,
`console_commands`, `sessions`, `item_pickups`, `item_drops`, `dimensions`, `entity_death`,
`entity_kills`, `server_events`, plus admin actions such as opening someone's inventory.
Each category can be toggled in the config, and commands can be filtered with `command_blacklist`
so logins and passwords are never stored.

## Commands

Alias: `/historykeeper`, `/hk`, `/hkeeper`. All require permission level 2.

| Command | Description |
|---|---|
| `/hk help [topic]` | command reference; topics are inspect, rollback, backup, inventory, admin |
| `/hk status` | queue size, rows written, writer threads, last backups, memory |
| `/hk inspect` | toggle inspector; break or right-click a block to see its history |
| `/hk inspect block <x> <y> <z> [page]` | block history with clickable pagination |
| `/hk inspect player <name> [page]` | a player's action history |
| `/hk player <name>` | list that player's inventory backups |
| `/hk chunk` | backups and recent builders for the chunk you stand in |
| `/hk inventory <name>` | open an online or offline player's inventory, editable |
| `/hk enderchest <name>` | same for the ender chest |
| `/hk backup all\|players\|chunks` | force a backup now |
| `/hk rollback area <radius> <seconds> [player]` | revert logged block changes (works from console too) |
| `/hk rollback chunk <radius> <backup>` | restore chunk snapshots around you |
| `/hk rollback player <name> <backup> [enderchest]` | restore an inventory snapshot |
| `/hk undo` | revert the last rollback |
| `/hk pause` / `/hk resume` | stop and restart logging |
| `/hk reload` | reload the config |
| `/hk purge [days]` | delete records older than N days (defaults to `purge_days`) |
| `/hk vacuum` | return space freed by a purge to the disk |

Editing an offline player's inventory writes their `.dat` file directly and keeps a
`.dat_hkold` copy as a safety net.

## Performance notes

- Writes are batched (`batch_size`, `flush_interval_ms`) inside a single transaction.
- Snapshots are gzipped NBT blobs.
- `chunk_backup_minutes` is 0 by default because full chunk snapshots are expensive;
  area rollback from the `blocks` log covers most griefing cases without it.
- `purge_days` keeps the database from growing forever.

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
- **Explosion summaries.** Blasts above `explosion_block_limit` (default 256) are
  logged as one summary row instead of thousands of individual rows.
- **Backpressure.** Rows queue up to `queue_limit`, after which new ones are dropped
  and counted, visible as `dropped` in `/hk status`.
- **SQLite tuning.** WAL with a 16MB autocheckpoint, a 64MB page cache, and a 256MB
  memory map. Past roughly 20GB, or with many concurrent admins running lookups,
  MySQL/MariaDB is the better choice because SQLite allows only one writer.
