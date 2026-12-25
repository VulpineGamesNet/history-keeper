package com.vulpine.historykeeper.log;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.entity.player.Player;

import java.util.UUID;

/** Who a change is recorded under. uuid is null for anything that is not a player. */
public record Actor(String name, String uuid) {
    private static final String TAG = "historykeeperOwner";

    public static Actor of(Player p) {
        return new Actor(p.getGameProfile().getName(), p.getUUID().toString());
    }

    /** The player behind an entity, or else the entity itself. */
    public static Actor of(Entity e) {
        Actor owner = owner(e, 0);
        return owner != null ? owner : new Actor(e.getType().toShortString(), null);
    }

    /** The player who summoned, lit, shot or tamed this entity, or null. */
    public static Actor owner(Entity e, int depth) {
        if (e == null || depth > 4) return null;
        if (e instanceof Player p) return of(p);
        CompoundTag data = e.getPersistentData();
        if (data.contains(TAG, Tag.TAG_COMPOUND)) {
            CompoundTag t = data.getCompound(TAG);
            return new Actor(t.getString("name"), t.getString("uuid"));
        }
        if (e instanceof LightningBolt bolt) return bolt.getCause() == null ? null : of((Player) bolt.getCause());
        if (e instanceof TraceableEntity t) return owner(t.getOwner(), depth + 1); // projectiles, TNT
        if (e instanceof OwnableEntity pet) {
            UUID id = pet.getOwnerUUID();
            String name = id == null ? null : PlayerIndex.cachedName(id);
            return name == null ? null : new Actor(name, id.toString());
        }
        return null;
    }

    /** Null for a mob or a machine without a player: only players stay responsible for what spreads. */
    Actor playerOnly() { return uuid == null ? null : this; }

    /** Saved with the entity, so a wither still belongs to its maker after a restart. */
    void own(Entity e) {
        if (uuid == null) return;
        CompoundTag t = new CompoundTag();
        t.putString("name", name);
        t.putString("uuid", uuid);
        e.getPersistentData().put(TAG, t);
    }
}
