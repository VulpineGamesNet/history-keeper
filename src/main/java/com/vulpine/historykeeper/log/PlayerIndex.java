package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.db.Database;
import net.minecraft.server.level.ServerPlayer;

import java.sql.PreparedStatement;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps the uuid <-> name table current and resolves offline players. */
public final class PlayerIndex {
    private static final ConcurrentHashMap<String, UUID> NAME_CACHE = new ConcurrentHashMap<>();
    /** Display-cased names, for command suggestions. */
    private static final java.util.Set<String> KNOWN_NAMES = ConcurrentHashMap.newKeySet();

    /** Names seen before, for tab completion. Never touches the database. */
    public static java.util.Collection<String> knownNames() {
        return KNOWN_NAMES;
    }

    /** Loads known player names into memory once at startup, off the server thread. */
    public static void warmCache() {
        Database db = HistoryKeeper.db();
        if (db == null) return;
        CompletableRunner.run(() -> db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT uuid,name FROM " + db.t("players") + " ORDER BY last_seen DESC LIMIT 2000")) {
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        try {
                            String n = rs.getString(2);
                            NAME_CACHE.put(n.toLowerCase(java.util.Locale.ROOT), UUID.fromString(rs.getString(1)));
                            KNOWN_NAMES.add(n);
                        } catch (IllegalArgumentException ignored) { }
                    }
                }
            }
            return null;
        }, null));
    }

    public static void touch(ServerPlayer sp) {
        Database db = HistoryKeeper.db();
        if (db == null) return;
        String uuid = sp.getUUID().toString();
        String name = sp.getGameProfile().getName();
        NAME_CACHE.put(name.toLowerCase(java.util.Locale.ROOT), sp.getUUID());
        KNOWN_NAMES.add(name);
        long now = System.currentTimeMillis();
        CompletableRunner.run(() -> db.withQuiet(c -> {
            String sql = db.isMysql()
                    ? "INSERT INTO " + db.t("players") + " (uuid,name,first_seen,last_seen) VALUES (?,?,?,?)"
                      + " ON DUPLICATE KEY UPDATE name=VALUES(name), last_seen=VALUES(last_seen)"
                    : "INSERT INTO " + db.t("players") + " (uuid,name,first_seen,last_seen) VALUES (?,?,?,?)"
                      + " ON CONFLICT(uuid) DO UPDATE SET name=excluded.name, last_seen=excluded.last_seen";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, uuid);
                ps.setString(2, name);
                ps.setLong(3, now);
                ps.setLong(4, now);
                ps.executeUpdate();
            }
            return null;
        }, null));
    }

    /** Resolve a player name to a UUID: online first, then the DB, then the vanilla user cache. */
    public static Optional<UUID> resolve(String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        var server = HistoryKeeper.server();
        if (server != null) {
            ServerPlayer online = server.getPlayerList().getPlayerByName(name);
            if (online != null) return Optional.of(online.getUUID());
        }
        UUID cached = NAME_CACHE.get(name.toLowerCase(java.util.Locale.ROOT));
        if (cached != null) return Optional.of(cached);

        Database db = HistoryKeeper.db();
        if (db != null) {
            UUID found = db.withQuiet(c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT uuid FROM " + db.t("players") + " WHERE name=? ORDER BY last_seen DESC LIMIT 1")) {
                    ps.setString(1, name);
                    try (var rs = ps.executeQuery()) {
                        if (rs.next()) return UUID.fromString(rs.getString(1));
                    }
                }
                return null;
            }, null);
            if (found != null) {
                NAME_CACHE.put(name.toLowerCase(java.util.Locale.ROOT), found);
                return Optional.of(found);
            }
        }
        if (server != null) {
            var profile = server.getProfileCache() == null ? Optional.<com.mojang.authlib.GameProfile>empty()
                    : server.getProfileCache().get(name);
            if (profile.isPresent()) return Optional.of(profile.get().getId());
        }
        return Optional.empty();
    }

    /** Like {@link #nameOf}, but never touches the database; null when unknown. */
    static String cachedName(UUID uuid) {
        var server = HistoryKeeper.server();
        if (server == null) return null;
        ServerPlayer sp = server.getPlayerList().getPlayer(uuid);
        if (sp != null) return sp.getGameProfile().getName();
        return server.getProfileCache() == null ? null
                : server.getProfileCache().get(uuid).map(com.mojang.authlib.GameProfile::getName).orElse(null);
    }

    /** Whether someone with this uuid has been on the server. */
    static boolean known(UUID uuid) { return net.neoforged.neoforge.common.UsernameCache.containsUUID(uuid); }

    /** A name for someone who acts under a blank one, or the uuid. Never touches the database. */
    static String anyName(UUID uuid) {
        String name = net.neoforged.neoforge.common.UsernameCache.getLastKnownUsername(uuid);
        if (name == null) name = cachedName(uuid);
        return name == null || name.isBlank() ? uuid.toString() : name;
    }

    public static String nameOf(UUID uuid) {
        var server = HistoryKeeper.server();
        if (server != null) {
            ServerPlayer sp = server.getPlayerList().getPlayer(uuid);
            if (sp != null) return sp.getGameProfile().getName();
            if (server.getProfileCache() != null) {
                var p = server.getProfileCache().get(uuid);
                if (p.isPresent()) return p.get().getName();
            }
        }
        Database db = HistoryKeeper.db();
        if (db == null) return uuid.toString();
        String n = db.withQuiet(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT name FROM " + db.t("players") + " WHERE uuid=?")) {
                ps.setString(1, uuid.toString());
                try (var rs = ps.executeQuery()) { if (rs.next()) return rs.getString(1); }
            }
            return null;
        }, null);
        return n != null ? n : uuid.toString();
    }

    private PlayerIndex() { }
}
