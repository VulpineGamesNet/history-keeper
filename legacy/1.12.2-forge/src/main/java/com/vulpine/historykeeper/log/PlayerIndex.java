package com.vulpine.historykeeper.log;

import com.mojang.authlib.GameProfile;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps the uuid to name table current and resolves offline players. */
public final class PlayerIndex {
    private static final Map<String, UUID> BY_NAME = new ConcurrentHashMap<>();
    /** Display-cased names. */
    private static final Map<UUID, String> NAMES = new ConcurrentHashMap<>();

    /** Names seen before, for tab completion. Never touches the database. */
    public static Collection<String> knownNames() { return NAMES.values(); }

    /** Never touches the database. */
    static String cachedName(UUID id) { return NAMES.get(id); }

    /** Loads known player names into memory once at startup, off the server thread. */
    public static void warmCache() {
        Database db = HistoryKeeper.db();
        if (db == null) return;
        CompletableRunner.run(() -> db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT uuid,name FROM " + db.t("players") + " ORDER BY last_seen DESC LIMIT 2000");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    try {
                        UUID id = UUID.fromString(rs.getString(1));
                        BY_NAME.putIfAbsent(rs.getString(2).toLowerCase(Locale.ROOT), id);
                        NAMES.putIfAbsent(id, rs.getString(2));
                    } catch (IllegalArgumentException ignored) { }
                }
            }
            return null;
        }, null));
    }

    static void touch(EntityPlayerMP sp) {
        UUID id = sp.getUniqueID();
        String name = sp.getGameProfile().getName();
        BY_NAME.put(name.toLowerCase(Locale.ROOT), id);
        NAMES.put(id, name);
        Database db = HistoryKeeper.db();
        if (db == null) return;
        long now = System.currentTimeMillis();
        CompletableRunner.run(() -> db.withQuiet(c -> {
            String sql = "INSERT INTO " + db.t("players") + " (uuid,name,first_seen,last_seen) VALUES (?,?,?,?)"
                    + (db.isMysql() ? " ON DUPLICATE KEY UPDATE name=VALUES(name), last_seen=VALUES(last_seen)"
                                    : " ON CONFLICT(uuid) DO UPDATE SET name=excluded.name, last_seen=excluded.last_seen");
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, id.toString());
                ps.setString(2, name);
                ps.setLong(3, now);
                ps.setLong(4, now);
                ps.executeUpdate();
            }
            return null;
        }, null));
    }

    /**
     * Resolves a player name to a UUID, or null: seen before, then the database, then the server's
     * user cache. Not for the server thread, because the last two can block.
     */
    public static UUID resolve(String name) {
        if (name == null || name.isEmpty()) return null;
        UUID cached = BY_NAME.get(name.toLowerCase(Locale.ROOT));
        if (cached != null) return cached;
        Database db = HistoryKeeper.db();
        UUID found = db == null ? null : db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT uuid FROM " + db.t("players") + " WHERE name=? ORDER BY last_seen DESC LIMIT 1")) {
                ps.setString(1, name);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? UUID.fromString(rs.getString(1)) : null; }
            }
        }, null);
        if (found == null) {
            MinecraftServer server = HistoryKeeper.server();
            GameProfile p = server == null ? null : server.getPlayerProfileCache().getGameProfileForUsername(name);
            if (p != null) found = p.getId();
        }
        if (found != null) BY_NAME.put(name.toLowerCase(Locale.ROOT), found);
        return found;
    }

    private PlayerIndex() { }
}
