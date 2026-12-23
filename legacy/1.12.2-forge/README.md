# History Keeper: Minecraft 1.12.2 Forge port

A standalone Gradle build for Forge `1.12.2-14.23.5.2860` (Java 8 bytecode), made for RLCraft.
The NeoForge 1.21.1 build at the repository root shares nothing with it and builds as before.
Commands, config file and database tables are those of version 1.3.0, except where noted below.

Server side only: clients join without it.

## Build

```bash
cd legacy/1.12.2-forge
./gradlew build
```

The first run decompiles Minecraft (a minute or two). The server mod is
`build/libs/historykeeper-<version>-forge+1.12.2.jar`; the `-dev` jars do not run on a server.
SQLite and the MariaDB connector (relocated, also used for MySQL) are inside, so
`storage_type = "mysql"` needs no extra jar.

## How changes are caught

Forge 1.12.2 has events for breaking and placing blocks, but none for flowing lava, burning
blocks or mobs that break blocks. This port listens where the server itself tells clients about
block changes, so it sees every one with the old and the new block, without a coremod. Who is
behind a change is worked out from what the server is doing at that moment (`Causes`):

- a player's click, a command, or a mob's turn;
- lava, water, fire and TNT keep the name of the player who placed them as they flow, spread and
  explode, and so does a wither with the player who built it;
- a torch, sign or door that falls off goes to whoever took its support away.

Growth, decay, redstone and natural lava are left out. `#lava`, `#water`, `#fire` and
`#explosion` appear where a block was destroyed and no player is known.

Ownership of lava, water and fire is kept in memory. After a restart, lava that keeps flowing is
logged as `#lava`, and only where it destroys something.

## Differences from the NeoForge build

- New block actions: `flow`, `burn` and `mob`.
- New config keys: `log_fluids`, `log_fire`, `log_mob_changes`, `log_command_changes`.
  `explosion_block_limit` is 5000 by default, so a wither blast is logged block by block.
- Changes made by commands such as `/fill` and `/setblock` are logged.
- `/hk rollback area <radius> <seconds> [player] [at <x> <z> [dimension]]`: `at` works on another
  place. The console needs it.
- A rollback for one player leaves blocks alone that another player has changed since.
- `/hk undo` works in the dimension the rollback was in, and the same rollback can be run again
  afterwards.
- `/hk baubles <name>` instead of `/hk curios`.
- Dimensions are named `minecraft:overworld`, `minecraft:the_nether`, `minecraft:the_end`, and
  `<name>:<id>` for others, for example `lostcities:111`.

## Not ported

- `log_hoppers`: Forge 1.12.2 has no event for hoppers, so that would need a coremod.
- The `[Copy]` button of exports: 1.12.2 clients have no copy-to-clipboard click action.
- Migration from tables made before 1.2.0: this build never had any.

## Limits

- A rollback puts back blocks and what containers held when they were destroyed. Items a player
  took out by hand are in the history but are not returned.
- Sand and gravel that fell after their support went are not put back.
- A chest broken by a mob comes back with its contents if the mob breaks blocks the vanilla way or asks
  Forge first (withers, Ice and Fire dragons). A mod that simply sets the block to air gives no warning,
  so there the chest comes back empty.
