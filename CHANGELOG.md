# Changelog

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
