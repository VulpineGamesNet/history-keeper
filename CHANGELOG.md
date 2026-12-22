# Changelog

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
