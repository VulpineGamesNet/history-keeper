# History Keeper

**Find out who did what, and undo it.** History Keeper records what players do on your server in
an SQL database and lets staff look it up, roll it back and inspect inventories, all from chat.
Server-side only: players join with an unmodded client.

## Features

- **Logs everything that matters**: block breaks and placements, explosions, container
  transactions, interactions, chat, commands, logins, item pickups and drops, dimension changes,
  deaths and kills. Each category can be turned off.
- **Inspector**: `/hk inspect`, then break or right-click a block to see its history. Look up a
  block or a player with clickable pages, and export any history to CSV.
- **Rollbacks**: revert an area to how it was N seconds ago (for everyone, or for one player),
  restore chunk snapshots or player inventories, and undo a rollback.
- **Inventories**: open and edit any player's inventory or ender chest, even offline, and see
  their Curios slots. Inventory backups are taken on a timer.
- **SQL storage**: SQLite with zero setup, or MySQL/MariaDB for big servers.
- **Built for big modded servers**: logging never blocks the server tick, and the database stays
  fast past 20GB. Fake players from automation mods and resource dimensions can be filtered out
  so they do not flood the log.

## Commands

All commands need permission level 2. Aliases: `/hk`, `/historykeeper`, `/hkeeper`.

| Command | What it does |
|---|---|
| `/hk help` | Command reference |
| `/hk inspect` | Toggle the inspector |
| `/hk inspect block <x> <y> <z>` / `/hk inspect player <name>` | Block or player history |
| `/hk rollback area <radius> <seconds> [player]` | Revert logged block changes |
| `/hk undo` | Revert the last rollback |
| `/hk inventory <name>` / `/hk enderchest <name>` | Open a player's inventory or ender chest |
| `/hk backup all` | Take backups now |
| `/hk status` | Queue, writer and backup status |
| `/hk purge [days]` / `/hk vacuum` | Delete old records and shrink the database |

The full list is in the README.

## Setup

Drop the jar in the server's `mods/` folder and start the server. `config/historykeeper.toml`
is created with defaults, and history is stored in `historykeeper/history.db`. To use MySQL or
MariaDB, put the connector jar on the server's classpath and set `storage_type = "mysql"`.

## Links

- Source, full documentation and issues: https://github.com/VulpineGamesNet/history-keeper
- License: MIT
