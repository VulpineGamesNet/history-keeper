package com.vulpine.historykeeper;

import com.vulpine.historykeeper.backup.BackupService;
import com.vulpine.historykeeper.cmd.HistoryKeeperCommand;
import com.vulpine.historykeeper.db.Database;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.log.EventListeners;
import com.vulpine.historykeeper.log.PlayerIndex;
import com.vulpine.historykeeper.log.Worldgen;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartedEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppingEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Server side only: acceptableRemoteVersions lets clients without the mod join. */
@Mod(modid = HistoryKeeper.MODID, name = "History Keeper", version = Tags.VERSION,
        acceptedMinecraftVersions = "[1.12.2]", acceptableRemoteVersions = "*")
public class HistoryKeeper {
    public static final String MODID = "historykeeper";
    public static final Logger LOGGER = LogManager.getLogger(MODID);

    private static volatile Database database;
    private static volatile LogWriter writer;
    private static volatile BackupService backups;
    private static volatile MinecraftServer server;
    private static volatile boolean paused = false;
    /** Set when the database could not start. Unlike `paused`, an admin cannot clear it. */
    private static volatile boolean failed = false;

    @Mod.EventHandler
    public void onInit(FMLInitializationEvent event) {
        MinecraftForge.EVENT_BUS.register(new EventListeners());
        Worldgen.register();
    }

    @Mod.EventHandler
    public void onServerStarting(FMLServerStartingEvent event) {
        server = event.getServer();
        event.registerServerCommand(new HistoryKeeperCommand());
        Config.load(server);
        try {
            Database db = new Database(Config.get(), server);
            db.init();
            database = db;
            writer = new LogWriter(db);
            writer.start();
            backups = new BackupService(db);
            failed = false;
            LOGGER.info("[HistoryKeeper] SQL backend ready ({})", Config.get().storageType);
        } catch (Exception | LinkageError e) {
            LOGGER.error("[HistoryKeeper] Failed to initialise database, mod disabled", e);
            failed = true;
            database = null;
            writer = null;
            backups = null;
        }
    }

    @Mod.EventHandler
    public void onServerStarted(FMLServerStartedEvent event) {
        if (backups == null) return;
        backups.onServerStarted(server);
        PlayerIndex.warmCache();
        LogWriter.log("server_events", "SERVER", "start", null);
    }

    @Mod.EventHandler
    public void onServerStopping(FMLServerStoppingEvent event) {
        LogWriter.log("server_events", "SERVER", "stop", null);
        if (backups != null) backups.shutdown();
        if (writer != null) writer.shutdown();
        if (database != null) database.close();
        database = null; writer = null; backups = null; server = null;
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

    private static long lastSwallowed;

    /** A bug here, or in a mod asked about its block, costs a log row and never the server. */
    public static void swallow(String doing, Throwable e) {
        long now = System.currentTimeMillis();
        if (now - lastSwallowed < 60_000) return;
        lastSwallowed = now;
        LOGGER.error("[HistoryKeeper] error while {} (reported at most once a minute)", doing, e);
    }

    /** Runs on the server thread: right away when called from it, at the start of the next tick otherwise. */
    public static void onServerThread(Runnable r) {
        MinecraftServer s = server;
        if (s != null) s.addScheduledTask(r);
    }
}
