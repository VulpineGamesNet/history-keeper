# Changelog of the Forge 1.12.2 build

## 1.3.1

- Blocks changed by remote console (RCON) commands such as `/setblock` and `/fill` are recorded, under
  `Rcon`. They were missing.
- A remote command that ran while a mob or player changed blocks could make those changes go unrecorded.

## 1.3.0

First release for Minecraft 1.12.2, made for RLCraft. Server side only: players join without it.

- Records who broke, placed or blew up blocks, what was taken from and put into containers, chat,
  commands, logins, deaths and more, in SQLite or MySQL/MariaDB. Both drivers are inside the jar.
- Lava, water, fire, TNT and withers are filed under the player who placed, lit or built them, also
  after they flow and spread. Blocks destroyed by mobs, such as Ice and Fire's dragons, and changes made
  by commands are recorded too.
- `/hk inspect` shows the history of a block, `/hk rollback area <radius> <seconds> [player]` puts
  an area back, and `/hk undo` reverts the last rollback.
- See and edit inventories and ender chests, also of players who are offline, with automatic backups.
  `/hk baubles <name>` shows Baubles slots.
- Commands, config and database tables are those of the NeoForge build 1.3.0, plus `log_fluids`,
  `log_fire`, `log_mob_changes` and `log_command_changes`.
- Not included: hopper logging (`log_hoppers`), which Forge 1.12.2 has no event for.
