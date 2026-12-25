package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.HistoryKeeper;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.IEntityOwnable;
import net.minecraft.entity.item.EntityTNTPrimed;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityArrow;
import net.minecraft.entity.projectile.EntityFireball;
import net.minecraft.entity.projectile.EntityThrowable;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ResourceLocation;

import java.util.UUID;

/** Who a change is recorded under. uuid is null for anything that is not a player. */
public final class Actor {
    private static final String TAG = "historykeeperOwner";

    public final String name;
    public final String uuid;

    public Actor(String name, String uuid) { this.name = name; this.uuid = uuid; }

    public static Actor of(EntityPlayer p) {
        return new Actor(p.getGameProfile().getName(), p.getUniqueID().toString());
    }

    /** The player behind an entity, or else the entity itself. */
    public static Actor of(Entity e) {
        Actor owner = owner(e, 0);
        return owner != null ? owner : new Actor(entityName(e), null);
    }

    /** The player who summoned, lit, shot or tamed this entity, or null. */
    public static Actor owner(Entity e, int depth) {
        if (e == null || depth > 4) return null;
        if (e instanceof EntityPlayer) return of((EntityPlayer) e);
        NBTTagCompound data = e.getEntityData();
        if (data.hasKey(TAG, 10)) {
            NBTTagCompound t = data.getCompoundTag(TAG);
            return new Actor(t.getString("name"), t.getString("uuid"));
        }
        if (e instanceof EntityTNTPrimed) return owner(((EntityTNTPrimed) e).getTntPlacedBy(), depth + 1);
        if (e instanceof EntityFireball) return owner(((EntityFireball) e).shootingEntity, depth + 1);
        if (e instanceof EntityThrowable) return owner(((EntityThrowable) e).getThrower(), depth + 1);
        if (e instanceof EntityArrow) return owner(((EntityArrow) e).shootingEntity, depth + 1);
        if (e instanceof IEntityOwnable) {
            UUID id = ((IEntityOwnable) e).getOwnerId();
            if (id == null) return null;
            String name = PlayerIndex.cachedName(id);
            return name == null ? null : new Actor(name, id.toString());
        }
        return null;
    }

    /** Saved with the entity, so a wither still belongs to its maker after a restart. */
    void own(Entity e) {
        if (uuid == null) return;
        NBTTagCompound t = new NBTTagCompound();
        t.setString("name", name);
        t.setString("uuid", uuid);
        e.getEntityData().setTag(TAG, t);
    }

    public static String entityName(Entity e) {
        if (e instanceof EntityPlayer) return ((EntityPlayer) e).getGameProfile().getName();
        ResourceLocation id = EntityList.getKey(e);
        if (id == null) return e.getClass().getSimpleName();
        return id.getNamespace().equals("minecraft") ? id.getPath() : id.toString();
    }
}
