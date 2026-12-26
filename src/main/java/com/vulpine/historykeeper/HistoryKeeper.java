package com.vulpine.historykeeper;

import com.mojang.logging.LogUtils;
import com.vulpine.historykeeper.backup.BackupService;
import com.vulpine.historykeeper.cmd.HistoryKeeperCommand;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.log.EventListeners;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

@Mod(HistoryKeeper.MODID)
public class HistoryKeeper {
    public static final String MODID = "historykeeper";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static Database database;
    private static LogWriter writer;
    private static BackupService backups;
    private static MinecraftServer server;
    private static volatile boolean paused = false;
    /** Set when the database could not start. Unlike `paused`, an admin cannot clear it. */
    private static volatile boolean failed = false;

    public HistoryKeeper(IEventBus modBus) {
        NeoForge.EVENT_BUS.register(this);
        NeoForge.EVENT_BUS.register(new EventListeners());
    }

    @net.neoforged.bus.api.SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        server = event.getServer();
        Config.load(server);
        try {
            database = new Database(Config.get(), server);
            database.init();
            writer = new LogWriter(database);
            writer.start();
            backups = new BackupService(database);
            LOGGER.info("[HistoryKeeper] SQL backend ready ({})", Config.get().storageType);
        } catch (Exception e) {
            LOGGER.error("[HistoryKeeper] Failed to initialise database, mod disabled", e);
            failed = true;
            database = null;
            writer = null;
            backups = null;
        }
    }

    @net.neoforged.bus.api.SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        if (backups == null) return;
        backups.onServerStarted(event.getServer());
        com.vulpine.historykeeper.log.PlayerIndex.warmCache();
        LogWriter.log("server_events", "SERVER", "start", null);
    }

    @net.neoforged.bus.api.SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        LogWriter.log("server_events", "SERVER", "stop", null);
        com.vulpine.historykeeper.log.HopperLog.flush(true);
        if (backups != null) backups.shutdown();
        if (writer != null) writer.shutdown();
        if (database != null) database.close();
        com.vulpine.historykeeper.log.Causes.reset();
        com.vulpine.historykeeper.db.Placers.clear();
        com.vulpine.historykeeper.util.Ticker.clear();
        com.vulpine.historykeeper.backup.RollbackService.reset();
        database = null; writer = null; backups = null; server = null;
    }

    @net.neoforged.bus.api.SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        HistoryKeeperCommand.register(event.getDispatcher());
    }

    public static Database db() { return database; }
    public static LogWriter writer() { return writer; }
    public static BackupService backups() { return backups; }
    public static MinecraftServer server() { return server; }
    public static boolean isPaused() { return paused; }
    public static void setPaused(boolean v) { paused = v; }
    public static boolean isFailed() { return failed; }
    /** True when logging should happen right now. */
    public static boolean active() { return database != null && writer != null && !paused && !failed; }
    /** True when the database is usable for reads such as the inspector. */
    public static boolean available() { return database != null; }

    private static long lastSwallowed;

    /** Logging must never break the game. Block changes can fail thousands of times a second, so this reports rarely. */
    public static void swallow(String doing, Throwable e) {
        long now = System.currentTimeMillis();
        if (now - lastSwallowed < 60_000) return;
        lastSwallowed = now;
        LOGGER.error("[HistoryKeeper] error while {} (reported at most once a minute)", doing, e);
    }

    /** Runs on the server thread: right away when called from it, soon otherwise. */
    public static void onServerThread(Runnable r) {
        MinecraftServer s = server;
        if (s != null) s.execute(r);
    }
}
