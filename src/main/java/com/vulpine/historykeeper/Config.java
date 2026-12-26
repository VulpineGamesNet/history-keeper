package com.vulpine.historykeeper;

import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * Flat TOML-ish configuration stored at <serverdir>/config/historykeeper.toml.
 * Kept dependency free on purpose (sections are parsed but keys are flat).
 */
public final class Config {
    public String storageType = "sqlite";        // sqlite | mysql
    public String host = "localhost";
    public int port = 3306;
    public String databaseName = "historykeeper";
    public String user = "root";
    public String password = "";
    public String tablePrefix = "hk_";
    public int poolSize = 6;

    public int writerThreads = 2;
    public int batchSize = 512;
    public int flushIntervalMs = 1000;
    public int queueWarnSize = 200_000;
    /** Explosions destroying more than this many blocks are logged as one summary row. -1 = no cap. */
    public int explosionBlockLimit = 5000;
    /** Blocks destroyed by explosions that can be logged at once, and how fast that fills up again. -1 = no cap. */
    public int explosionBudget = 100_000;
    public int explosionBudgetPerMinute = 5_000;

    public int purgeDays = 30;                    // 0 = never purge
    public int inventoryBackupMinutes = 10;       // 0 = disabled
    public int chunkBackupMinutes = 0;            // 0 = disabled (heavy)
    public int chunkBackupRadius = 2;
    public int maxInventoryBackups = 50;

    public boolean logBlockBreak = true;
    public boolean logBlockPlace = true;
    public boolean logInteractions = true;
    public boolean logContainers = true;
    /** Items hoppers take from players, pick up after them, or push into containers. */
    public boolean logHoppers = true;
    public boolean logChat = true;
    public boolean logCommands = true;
    public boolean logConsoleCommands = true;
    public boolean logSessions = true;
    public boolean logItemPickups = true;
    public boolean logItemDrops = true;
    public boolean logDimensions = true;
    public boolean logGameMode = true;
    public boolean logEntityDeath = true;
    public boolean logEntityKills = true;
    public boolean logExplosions = true;
    /** Blocks that placed fluids flow over or turn to stone, and blocks natural ones destroy. */
    public boolean logFluids = true;
    /** Fire that spreads from what a player lit, and blocks any fire burns. */
    public boolean logFire = true;
    public boolean logMobChanges = true;
    /** Blocks broken by machines that do not say so, such as Create's drills. */
    public boolean logMachines = true;
    /** Blocks changed by commands such as /setblock and /fill. */
    public boolean logCommandChanges = true;

    /** Commands containing any of these (case-insensitive) are never stored. */
    public List<String> commandBlacklist = new ArrayList<>(List.of("login", "register", "password", "changepassword"));

    /**
     * Actors whose actions are never stored, matched on the whole name and case-insensitively.
     * Meant for the fake players automation mods act through, which can outnumber real player
     * activity by several orders of magnitude. Empty by default: dropping rows silently is a
     * footgun, so it is opt-in rather than a hidden behaviour.
     */
    public List<String> actorBlacklist = new ArrayList<>();

    /**
     * Dimensions in which nothing is ever logged, matched on the whole id and
     * case-insensitively (e.g. "allthemodium:mining"). Meant for disposable mining/resource
     * dimensions where one quarry session can write tens of millions of rows that answer
     * no investigative question. Empty by default, same reasoning as actor_blacklist.
     */
    public List<String> dimensionBlacklist = new ArrayList<>();

    /**
     * Dimensions in which only blocks broken by machines, explosions, mobs and natural fluids and fire are dropped. This is what
     * a quarry dimension wants: the millions of stone rows go, while placements, blocks broken by
     * hand, containers, hoppers and any broken block that held data (chests, machines) stay.
     */
    public List<String> dimensionBreakBlacklist = new ArrayList<>();

    // volatile: writer/backup threads read this while /hk reload swaps it out.
    private static volatile Config INSTANCE = new Config();
    private static Path path;

    public static Config get() { return INSTANCE; }

    public static void load(MinecraftServer server) {
        path = server.getServerDirectory().resolve("config").resolve("historykeeper.toml");
        reload();
    }

    public static void reload() {
        Config c = new Config();
        try {
            if (path == null) { INSTANCE = c; return; }
            if (!Files.exists(path)) {
                Files.createDirectories(path.getParent());
                Files.writeString(path, defaultFile());
                INSTANCE = c;
                return;
            }
            Map<String, String> kv = new HashMap<>();
            for (String raw : Files.readAllLines(path)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("[")) continue;
                int eq = line.indexOf('=');
                if (eq < 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                int hash = v.indexOf(" #");
                if (hash > 0) v = v.substring(0, hash).trim();
                kv.put(k, unquote(v));
            }
            c.storageType = kv.getOrDefault("storage_type", c.storageType).toLowerCase(Locale.ROOT);
            c.host = kv.getOrDefault("host", c.host);
            c.port = intOf(kv, "port", c.port);
            c.databaseName = kv.getOrDefault("database", c.databaseName);
            c.user = kv.getOrDefault("user", c.user);
            c.password = kv.getOrDefault("password", c.password);
            c.tablePrefix = kv.getOrDefault("table_prefix", c.tablePrefix);
            c.poolSize = intOf(kv, "pool_size", c.poolSize);
            c.writerThreads = Math.max(1, intOf(kv, "writer_threads", c.writerThreads));
            c.batchSize = clamp(intOf(kv, "batch_size", c.batchSize), 16, 10_000);
            c.flushIntervalMs = clamp(intOf(kv, "flush_interval_ms", c.flushIntervalMs), 50, 60_000);
            c.queueWarnSize = clamp(intOf(kv, "queue_limit", c.queueWarnSize), 1_000, 5_000_000);
            c.explosionBlockLimit = intOf(kv, "explosion_block_limit", c.explosionBlockLimit);
            c.explosionBudget = intOf(kv, "explosion_budget", c.explosionBudget);
            c.explosionBudgetPerMinute = Math.max(0, intOf(kv, "explosion_budget_per_minute", c.explosionBudgetPerMinute));
            c.purgeDays = intOf(kv, "purge_days", c.purgeDays);
            c.inventoryBackupMinutes = intOf(kv, "inventory_backup_minutes", c.inventoryBackupMinutes);
            c.chunkBackupMinutes = intOf(kv, "chunk_backup_minutes", c.chunkBackupMinutes);
            c.chunkBackupRadius = intOf(kv, "chunk_backup_radius", c.chunkBackupRadius);
            c.maxInventoryBackups = intOf(kv, "max_inventory_backups", c.maxInventoryBackups);

            c.logBlockBreak = boolOf(kv, "log_block_break", c.logBlockBreak);
            c.logBlockPlace = boolOf(kv, "log_block_place", c.logBlockPlace);
            c.logInteractions = boolOf(kv, "log_interactions", c.logInteractions);
            c.logContainers = boolOf(kv, "log_containers", c.logContainers);
            c.logHoppers = boolOf(kv, "log_hoppers", c.logHoppers);
            c.logChat = boolOf(kv, "log_chat", c.logChat);
            c.logCommands = boolOf(kv, "log_commands", c.logCommands);
            c.logConsoleCommands = boolOf(kv, "log_console_commands", c.logConsoleCommands);
            c.logSessions = boolOf(kv, "log_sessions", c.logSessions);
            c.logItemPickups = boolOf(kv, "log_item_pickups", c.logItemPickups);
            c.logItemDrops = boolOf(kv, "log_item_drops", c.logItemDrops);
            c.logDimensions = boolOf(kv, "log_dimensions", c.logDimensions);
            c.logGameMode = boolOf(kv, "log_game_mode", c.logGameMode);
            c.logEntityDeath = boolOf(kv, "log_entity_death", c.logEntityDeath);
            c.logEntityKills = boolOf(kv, "log_entity_kills", c.logEntityKills);
            c.logExplosions = boolOf(kv, "log_explosions", c.logExplosions);
            c.logFluids = boolOf(kv, "log_fluids", c.logFluids);
            c.logFire = boolOf(kv, "log_fire", c.logFire);
            c.logMobChanges = boolOf(kv, "log_mob_changes", c.logMobChanges);
            c.logMachines = boolOf(kv, "log_machines", c.logMachines);
            c.logCommandChanges = boolOf(kv, "log_command_changes", c.logCommandChanges);

            // command_blacklist is lowercased here because commandAllowed() substring-matches
            // against an already-lowercased command; actor_blacklist keeps its original case
            // because actorAllowed() uses equalsIgnoreCase.
            List<String> cmdBl = listOf(kv, "command_blacklist");
            if (cmdBl != null) {
                cmdBl.replaceAll(s -> s.toLowerCase(Locale.ROOT));
                c.commandBlacklist = cmdBl;
            }
            List<String> actorBl = listOf(kv, "actor_blacklist");
            if (actorBl != null) c.actorBlacklist = actorBl;
            List<String> dimBl = listOf(kv, "dimension_blacklist");
            if (dimBl != null) c.dimensionBlacklist = dimBl;
            List<String> breakBl = listOf(kv, "dimension_break_blacklist");
            if (breakBl != null) c.dimensionBreakBlacklist = breakBl;
        } catch (IOException e) {
            HistoryKeeper.LOGGER.error("[HistoryKeeper] Could not read config, using defaults", e);
        }
        INSTANCE = c;
    }

    public boolean commandAllowed(String command) {
        String lc = command.toLowerCase(Locale.ROOT);
        for (String b : commandBlacklist) if (lc.contains(b)) return false;
        return true;
    }

    /**
     * Whole-name match, unlike {@link #commandAllowed} which is a substring test. A substring
     * rule here would be actively dangerous: blacklisting "Fox" would silently stop logging
     * "Foxy" too, and the loss would be invisible until someone needed the history.
     */
    public boolean actorAllowed(String actor) {
        if (actor == null || actorBlacklist.isEmpty()) return true;
        for (String b : actorBlacklist) if (b.equalsIgnoreCase(actor)) return false;
        return true;
    }

    /** Whole-id match, case-insensitive, same reasoning as {@link #actorAllowed}. */
    public boolean dimensionAllowed(String dimension) {
        if (dimension == null || dimensionBlacklist.isEmpty()) return true;
        for (String b : dimensionBlacklist) if (b.equalsIgnoreCase(dimension)) return false;
        return true;
    }

    /** False where machine breaks are dropped, see {@link #dimensionBreakBlacklist}. */
    public boolean breaksAllowed(String dimension) {
        for (String b : dimensionBreakBlacklist) if (b.equalsIgnoreCase(dimension)) return false;
        return true;
    }

    /**
     * Parses `key = ["a", "b"]`. Returns null when the key is absent, so the default survives.
     * Strips only the list's own enclosing brackets - a blanket replace("[","") would eat the
     * brackets inside a value, and fake player names like "[JustDiresFakePlayer]" are exactly
     * that shape, so they would silently never match. Values may not contain a comma.
     */
    private static List<String> listOf(Map<String, String> kv, String key) {
        String raw = kv.get(key);
        if (raw == null) return null;
        raw = raw.trim();
        if (raw.startsWith("[")) raw = raw.substring(1);
        if (raw.endsWith("]")) raw = raw.substring(0, raw.length() - 1);
        List<String> out = new ArrayList<>();
        for (String s : raw.split(",")) {
            String t = unquote(s.trim());
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static String unquote(String v) {
        if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))))
            return v.substring(1, v.length() - 1);
        return v;
    }

    private static int intOf(Map<String, String> kv, String k, int def) {
        try { return kv.containsKey(k) ? Integer.parseInt(kv.get(k).trim()) : def; }
        catch (NumberFormatException e) { return def; }
    }

    private static boolean boolOf(Map<String, String> kv, String k, boolean def) {
        return kv.containsKey(k) ? Boolean.parseBoolean(kv.get(k).trim()) : def;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String defaultFile() {
        return """
            # HistoryKeeper configuration
            [storage]
            # sqlite (zero setup, file in world folder) or mysql (also works with MariaDB)
            storage_type = "sqlite"
            host = "localhost"
            port = 3306
            database = "historykeeper"
            user = "root"
            password = ""
            table_prefix = "hk_"
            pool_size = 6

            [performance]
            writer_threads = 2
            batch_size = 512
            flush_interval_ms = 1000
            # rows may queue up before new ones are dropped to protect memory
            queue_limit = 200000
            # explosions bigger than this are logged as a single summary row, -1 to log every block
            explosion_block_limit = 5000
            # blocks destroyed by explosions and nukes that can be logged at once, and how many more
            # every minute after that. What goes over gets a summary row too. -1 for no limit
            explosion_budget = 100000
            explosion_budget_per_minute = 5000

            [retention]
            # delete rows older than this many days, 0 disables purging
            purge_days = 30
            # periodic player inventory snapshots, 0 disables
            inventory_backup_minutes = 10
            max_inventory_backups = 50
            # periodic chunk snapshots around online players, 0 disables (expensive)
            chunk_backup_minutes = 0
            chunk_backup_radius = 2

            [logging]
            log_block_break = true
            log_block_place = true
            log_interactions = true
            log_containers = true
            # items hoppers take from players, pick up after them, or push into containers.
            # Summed per hopper and item, so a busy hopper writes about one row per 10 minutes.
            log_hoppers = true
            log_chat = true
            log_commands = true
            log_console_commands = true
            log_sessions = true
            log_item_pickups = true
            log_item_drops = true
            log_dimensions = true
            log_game_mode = true
            log_entity_death = true
            log_entity_kills = true
            log_explosions = true
            # lava and water: where it flows once someone placed it, and blocks natural fluids destroy
            log_fluids = true
            # fire: where it spreads once someone lit it, and blocks any fire burns
            log_fire = true
            # blocks destroyed by mobs such as withers and endermen (creepers count as explosions)
            log_mob_changes = true
            # blocks broken by machines and contraptions, under whoever placed them
            log_machines = true
            # blocks changed by commands such as /setblock and /fill
            log_command_changes = true
            command_blacklist = ["login", "register", "password", "changepassword"]
            # Actors never logged, matched on the whole name, case-insensitively. Automation
            # mods act through fake players that can produce orders of magnitude more block
            # activity than every real player combined, and none of it is grief. Empty by
            # default so nothing is dropped without being asked for. Common entries:
            #   ["[JustDiresFakePlayer]", "rftools_builder", "[Minecraft]", "fakeplayer"]
            # Check /hk status - filtered counts what this rule discarded.
            actor_blacklist = []
            # Dimensions never logged, matched on the whole id, case-insensitively. Meant
            # for disposable mining/resource dimensions where quarries write millions of
            # rows with no investigative value, e.g.:
            #   ["allthemodium:mining", "mining_dimension:mining"]
            # Filtered rows count into /hk status "filtered" like actor_blacklist.
            dimension_blacklist = []
            # Softer variant, usually the better one for quarry dimensions: drops only blocks
            # broken by quarries, other machines, explosions, mobs and natural lava there. Placements, blocks broken
            # by hand, containers, hoppers and broken chests or machines are still recorded.
            dimension_break_blacklist = []
            """;
    }
}
