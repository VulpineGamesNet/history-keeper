package com.vulpine.historykeeper.log;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.common.util.FakePlayer;

import java.util.UUID;

/**
 * Who a change is recorded under. uuid is null for anything that is not a player. With a machine it
 * is whoever placed that, and the name only stands in when nobody is known to have.
 */
public record Actor(String name, String uuid, Machine machine) {
    private static final String TAG = "historykeeperOwner";

    public Actor(String name, String uuid) { this(name, uuid, null); }

    static Actor of(Machine m) { return new Actor(m.label(), null, m); }

    public static Actor of(Player p) {
        String name = p.getGameProfile().getName();
        if (name == null || name.isBlank()) name = PlayerIndex.anyName(p.getUUID()); // Ars Nouveau turrets and runes
        // a machine with a player of its own rather than its owner's
        Machine m = p instanceof FakePlayer fake && !PlayerIndex.known(p.getUUID()) ? Causes.behind(fake) : null;
        return new Actor(name, p.getUUID().toString(), m);
    }

    /** The same one, called something else while nobody is known. */
    Actor called(String label) { return machine == null ? this : new Actor(label, uuid, machine); }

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
            String uuid = t.getString("uuid");
            return new Actor(t.getString("name"), uuid.isEmpty() ? null : uuid,
                    t.contains("machine", Tag.TAG_COMPOUND) ? Machine.load(t.getCompound("machine")) : null);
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

    /** Null for a mob: only players and what they built stay responsible for what spreads. */
    Actor playerOnly() { return uuid == null && machine == null ? null : this; }

    /** Saved with the entity, so a wither still belongs to its maker after a restart. */
    void own(Entity e) {
        if (uuid == null && machine == null) return;
        CompoundTag t = new CompoundTag();
        t.putString("name", name);
        if (uuid != null) t.putString("uuid", uuid);
        if (machine != null) t.put("machine", machine.save());
        e.getPersistentData().put(TAG, t);
    }
}
