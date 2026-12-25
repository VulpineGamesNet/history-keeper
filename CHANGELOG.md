# Changelog

## 1.5.0

- Blocks broken by machines that do not announce it are recorded, such as by Create's drills, fixed
  or on a moving contraption. They are filed under whoever placed the machine, also when that was
  before the last restart; when nobody is known, under the machine, such as `#mechanical_drill`.
  New `log_machines`.
- Machines that break blocks under a made-up player of their own are filed under whoever placed
  them too.
- Draconic Evolution's reactor explosion and Industrial Foregoing's Infinity Nuke are recorded block
  by block. They bypass normal explosions and left no trace before.
- TNT keeps its owner when pistons move it, when a dispenser drops it, and when it was placed before
  a restart. So do lava and fire out of a dispenser.
- Spells from Ars Nouveau's turrets and runes are filed under their owner instead of a blank name.
- `explosion_block_limit` is 5000 instead of 256. A config that sets it keeps its own value.
- New `explosion_budget` and `explosion_budget_per_minute`: at most 100000 blocks destroyed by blasts
  are recorded in one go, and 5000 more every minute. What goes over gets a single line.
- Chests and other blocks that hold data are recorded in blasts of any size, while the budget lasts.

## 1.4.0

- Lava and water are recorded: where they flow once someone placed them, what they wash away, and
  the stone they make. New `log_fluids`.
- Fire is recorded: where it spreads once someone lit it, and every block it burns. New `log_fire`.
- Blocks destroyed by mobs are recorded, such as by withers and endermen. New `log_mob_changes`.
- Blocks changed by commands such as `/setblock` and `/fill` are recorded. New `log_command_changes`.
- All of it is filed under the player who set it off: whoever emptied the bucket, lit the fire or the
  TNT, shot the projectile or built the wither. So `/hk rollback area <radius> <seconds> <player>`
  also takes back what their lava burned. Without a player the name is `#lava`, `#water`, `#fire`
  or the mob's.
- Torches, signs and doors that fall off when their support goes, both halves of doors and beds,
  and fluids placed or picked up with a bucket are recorded too.
- Breaks and placements that another mod cancels, such as in claims, are no longer recorded.
- Rolling back one player leaves blocks alone that another player has changed since.
- Rollbacks drain fluids and put out fire first, restore what hangs on walls last, and look again for
  what burned or flowed in the meantime.
- `/hk undo` works in the dimension the rollback was in, covers chunk restores, and the same
  rollback can be run again afterwards.
- `/hk rollback area ... at <x> <z> [dimension]` for the console.
- Large rollbacks really are spread over ticks now. They used to run in one go.
- SQLite is written by one thread, which ends the "database is locked" warnings.

## 1.3.0

- New `dimension_break_blacklist`: in the listed dimensions only blocks broken by quarries, other
  machines and explosions are dropped. Placements, blocks broken by hand, containers, hoppers and
  broken chests or machines stay on record. Usually a better fit for a quarry dimension than
  `dimension_blacklist`, which records nothing at all.
- New `log_hoppers`: items hoppers take from players, pick up after them, or push into containers,
  summed per hopper and item. Covers vanilla hoppers and PneumaticCraft's omnidirectional hopper.
- Container records go to the block that was really opened. Backpacks and wireless terminals used
  to be filed under the last block the player had right-clicked.
- Block history shows only what happened to the block. Chat, commands, sessions and drops made
  while standing there are in the player history.
- Both halves of a double chest show the same container history.
- An empty block history says how far back records go and what is not recorded there.
- Failed database writes are retried for about a minute instead of dropped, and connections the
  database has closed are replaced before use.
- Player history includes items taken from and put into containers.

## 1.2.2

First public release, for NeoForge 1.21.1. Server-side only.

- Logs block breaks and placements, explosions, interactions, container transactions, chat,
  commands, sessions, item pickups and drops, dimension changes, deaths and kills to SQL
  (SQLite out of the box, MySQL/MariaDB optional). Logging never blocks the server tick.
- `/hk inspect`: block and player history in chat with clickable pages, plus CSV export.
- Rollbacks: by area and time (optionally for one player), from chunk snapshots, and of player
  inventories, with `/hk undo`.
- Look at and edit online or offline players' inventories and ender chests; read their Curios
  slots without a Curios dependency.
- Inventory and chunk backups on a timer or on demand.
- `actor_blacklist` and `dimension_blacklist` drop fake players and resource dimensions before
  they reach the database; `command_blacklist` keeps passwords out of the log.
- Built for large servers: normalized block log, chunked `/hk purge`, `/hk vacuum`, bounded
  rollbacks and backpressure, tested with 20GB+ databases.
