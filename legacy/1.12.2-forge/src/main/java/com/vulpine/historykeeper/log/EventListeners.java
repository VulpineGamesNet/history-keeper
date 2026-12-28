package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.cmd.HistoryKeeperCommand;
import com.vulpine.historykeeper.cmd.Inspector;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.inv.InventoryService;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.Ticker;
import net.minecraft.block.material.Material;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.boss.EntityWither;
import net.minecraft.entity.item.EntityTNTPrimed;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Explosion;
import net.minecraft.world.GameType;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.CommandEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.entity.EntityJoinWorldEvent;
import net.minecraftforge.event.entity.ProjectileImpactEvent;
import net.minecraftforge.event.entity.item.ItemTossEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.living.LivingDestroyBlockEvent;
import net.minecraftforge.event.entity.living.LivingEvent;
import net.minecraftforge.event.entity.player.PlayerContainerEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.event.terraingen.PopulateChunkEvent;
import net.minecraftforge.event.world.BlockEvent;
import net.minecraftforge.event.world.ExplosionEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.ReflectionHelper;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** All gameplay hooks. Everything here must stay cheap: enqueue and return. */
public class EventListeners {
    private static final Field EXPLODER = ReflectionHelper.findField(Explosion.class, "exploder", "field_77283_e");

    private static final Map<UUID, GameType> GAME_MODES = new ConcurrentHashMap<>();

    private static String name(EntityPlayer p) { return p.getGameProfile().getName(); }
    private static String uuid(EntityPlayer p) { return p.getUniqueID().toString(); }

    /** An action row at the player's own position. */
    private static void log(String category, EntityPlayer p, String target, String detail) {
        BlockPos at = new BlockPos(p);
        LogWriter.log(category, name(p), uuid(p), BlockUtil.dimKey(p.world), at.getX(), at.getY(), at.getZ(), target, detail);
    }

    // ---------- who is acting ----------

    @SubscribeEvent
    public void onWorldLoad(WorldEvent.Load event) {
        if (event.getWorld() instanceof WorldServer) event.getWorld().addEventListener(new BlockChanges(event.getWorld()));
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) { Causes.unload(event.getWorld()); }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            Causes.clear();
            Causes.forgetTick();
            Worldgen.reset();
        } else {
            Ticker.run();
        }
    }

    @SubscribeEvent
    public void onWorldTick(TickEvent.WorldTickEvent event) {
        Causes.clear();
        Causes.forgetTick();
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onPopulate(PopulateChunkEvent.Pre event) {
        if (!event.getWorld().isRemote) Worldgen.begin(event.getChunkX(), event.getChunkZ());
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onLivingUpdate(LivingEvent.LivingUpdateEvent event) {
        EntityLivingBase e = event.getEntityLiving();
        if (e.world.isRemote) return;
        if (e instanceof EntityPlayer) Causes.player((EntityPlayer) e);
        else Causes.mob(e);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onImpact(ProjectileImpactEvent event) {
        if (!event.getEntity().world.isRemote) Causes.projectile(event.getEntity());
    }

    /** Remembers who built a wither or lit TNT, for everything it destroys later. */
    @SubscribeEvent
    public void onJoinWorld(EntityJoinWorldEvent event) {
        Entity e = event.getEntity();
        if (e.world.isRemote || e.ticksExisted > 0 || !(e instanceof EntityTNTPrimed || e instanceof EntityWither)
                || !Causes.onServerThread()) return;
        if (e instanceof EntityTNTPrimed) {
            if (Actor.owner(e, 0) != null) return;
            BlockPos pos = new BlockPos(e);
            Actor by = Causes.owner(e.world, pos);
            if (by == null) by = Causes.acting(e.world, pos);
            if (by != null) by.own(e);
        } else if (e instanceof EntityWither && Actor.owner(e, 0) == null) {
            Actor by = Causes.acting(e.world, new BlockPos(e));
            if (by != null) by.own(e);
        }
    }

    // ---------- blocks ----------

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (!(event.getEntityPlayer() instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.getEntityPlayer();
        Causes.player(sp);
        if (!Inspector.isInspecting(sp)) return;
        event.setCanceled(true);
        Inspector.showBlock(sp, event.getWorld(), event.getPos(), 1);
    }

    /** Last, so that a break another mod cancels never gets here. {@link BlockChanges} logs it once it happens. */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onBreak(BlockEvent.BreakEvent event) {
        World world = event.getWorld();
        if (world.isRemote) return;
        EntityPlayer player = event.getPlayer();
        BlockPos pos = event.getPos();
        if (player instanceof EntityPlayerMP && Inspector.isInspecting((EntityPlayerMP) player)) {
            event.setCanceled(true);
            return;
        }
        if (!HistoryKeeper.active()) return;
        // byHand: machines act through fake players or from far away
        boolean byHand = player != null && !(player instanceof FakePlayer) && player.getDistanceSq(pos) <= 32 * 32;
        if (byHand) Causes.player(player);
        if (player == null) return;
        Causes.announce(world, pos, new Causes.Pending(Actor.of(player), "break", !byHand,
                Config.get().logBlockBreak, BlockUtil.tileNbt(world, pos)));
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onPlace(BlockEvent.EntityPlaceEvent event) {
        if (event.getWorld().isRemote) return;
        Entity e = event.getEntity();
        if (e instanceof EntityPlayer) Causes.player((EntityPlayer) e);
        else if (e instanceof EntityLivingBase) Causes.mob((EntityLivingBase) e);
        if (event instanceof BlockEvent.MultiPlaceEvent) {
            Causes.placing(event.getWorld(), ((BlockEvent.MultiPlaceEvent) event).getReplacedBlockSnapshots());
        } else if (event instanceof BlockEvent.EntityMultiPlaceEvent) {
            Causes.placing(event.getWorld(), ((BlockEvent.EntityMultiPlaceEvent) event).getReplacedBlockSnapshots());
        }
    }

    /** For mobs that ask first and then break the block in a way of their own. */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onMobDestroy(LivingDestroyBlockEvent event) {
        World world = event.getEntityLiving().world;
        if (world.isRemote || !HistoryKeeper.active()) return;
        try {
            Causes.saveDoomed(world, event.getPos());
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("reading the block at " + event.getPos(), e);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onNeighborNotify(BlockEvent.NeighborNotifyEvent event) {
        if (event.getWorld().isRemote) return;
        try {
            Causes.saveNeighbours(event.getWorld(), event.getPos());
        } catch (RuntimeException | LinkageError e) {
            HistoryKeeper.swallow("reading the blocks next to " + event.getPos(), e);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onExplosionDetonate(ExplosionEvent.Detonate event) {
        World world = event.getWorld();
        if (world.isRemote || !HistoryKeeper.active()) return;
        Entity exploder = null;
        try { exploder = (Entity) EXPLODER.get(event.getExplosion()); } catch (IllegalAccessException ignored) { }
        BlockPos center = new BlockPos(event.getExplosion().getPosition());
        Actor by = exploder != null ? Actor.of(exploder) : Causes.acting(world, center);
        if (by == null) by = new Actor("#explosion", null);

        List<BlockPos> affected = event.getAffectedBlocks();
        int solid = 0;
        for (BlockPos pos : affected) if (world.getBlockState(pos).getMaterial() != Material.AIR) solid++;
        int limit = Config.get().explosionBlockLimit;
        boolean log = Config.get().logExplosions;
        boolean each = log && (limit < 0 || solid <= limit);
        for (BlockPos pos : affected) {
            boolean air = world.getBlockState(pos).getMaterial() == Material.AIR;
            Causes.announce(world, pos, new Causes.Pending(by, "explode", true, each,
                    each && !air ? BlockUtil.tileNbt(world, pos) : null));
        }
        if (log && solid > 0) {
            LogWriter.log("explosions", by.name, by.uuid, BlockUtil.dimKey(world),
                    center.getX(), center.getY(), center.getZ(),
                    exploder == null ? "explosion" : Actor.entityName(exploder),
                    "blew up up to " + solid + " blocks" + (each ? "" : " (too many to log one by one)"));
        }
    }

    // ---------- interactions ----------

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onRightClickInspecting(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntityPlayer() instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.getEntityPlayer();
        if (!Inspector.isInspecting(sp)) return;
        event.setCanceled(true);
        event.setCancellationResult(EnumActionResult.SUCCESS);
        if (event.getHand() != EnumHand.MAIN_HAND) return;
        // the client may have predicted a placed or used-up item
        sp.sendContainerToPlayer(sp.inventoryContainer);
        Inspector.showBlock(sp, event.getWorld(), event.getPos(), 1);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntityPlayer() instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.getEntityPlayer();
        Causes.player(sp);
        if (!HistoryKeeper.active()) return;
        BlockPos pos = event.getPos();
        String block = BlockUtil.blockKey(event.getWorld().getBlockState(pos).getBlock());
        if (event.getWorld().getTileEntity(pos) != null) ContainerTracker.rememberBlock(sp, pos, block);
        if (!Config.get().logInteractions) return;
        LogWriter.log("interactions", name(sp), uuid(sp), BlockUtil.dimKey(event.getWorld()),
                pos.getX(), pos.getY(), pos.getZ(), block, "right_click with " + BlockUtil.itemKey(event.getItemStack()));
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (!(event.getEntityPlayer() instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.getEntityPlayer();
        Causes.player(sp);
        ContainerTracker.forgetBlock(sp);
        // a click the inspector swallowed is followed by one for the item, which would empty a bucket
        if (Inspector.isInspecting(sp)) {
            event.setCanceled(true);
            event.setCancellationResult(EnumActionResult.SUCCESS);
            sp.sendContainerToPlayer(sp.inventoryContainer);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (!(event.getEntityPlayer() instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.getEntityPlayer();
        Causes.player(sp);
        if (!HistoryKeeper.active() || !Config.get().logInteractions) return;
        Entity target = event.getTarget();
        BlockPos at = new BlockPos(target);
        LogWriter.log("interactions", name(sp), uuid(sp), BlockUtil.dimKey(sp.world),
                at.getX(), at.getY(), at.getZ(), Actor.entityName(target), "entity_interact");
    }

    // ---------- containers ----------

    @SubscribeEvent
    public void onContainerOpen(PlayerContainerEvent.Open event) {
        if (!HistoryKeeper.active() || !Config.get().logContainers) return;
        if (event.getEntityPlayer() instanceof EntityPlayerMP) {
            ContainerTracker.onOpen((EntityPlayerMP) event.getEntityPlayer(), event.getContainer());
        }
    }

    @SubscribeEvent
    public void onContainerClose(PlayerContainerEvent.Close event) {
        if (!HistoryKeeper.active() || !Config.get().logContainers) return;
        if (event.getEntityPlayer() instanceof EntityPlayerMP) {
            ContainerTracker.onClose((EntityPlayerMP) event.getEntityPlayer(), event.getContainer());
        }
    }

    // ---------- chat & commands ----------

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onChat(ServerChatEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logChat) return;
        log("chat", event.getPlayer(), null, event.getMessage());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onCommand(CommandEvent event) {
        ICommandSender src = event.getSender();
        if (src.getEntityWorld() != null && src.getEntityWorld().isRemote) return;
        HistoryKeeperCommand.refundSpam(event.getCommand(), src);
        Entity e = src.getCommandSenderEntity();
        EntityPlayer p = e instanceof EntityPlayer ? (EntityPlayer) e : null;
        // command blocks are all called "@" unless renamed
        String who = "@".equals(src.getName()) ? "COMMAND_BLOCK" : "Server".equals(src.getName()) ? "CONSOLE" : src.getName();
        Causes.command(p != null ? Actor.of(p) : new Actor(who, null));

        if (!HistoryKeeper.active()) return;
        String cmd = "/" + event.getCommand().getName()
                + (event.getParameters().length == 0 ? "" : " " + String.join(" ", event.getParameters()));
        Config cfg = Config.get();
        if (!cfg.commandAllowed(cmd)) return;
        if (p != null) {
            if (cfg.logCommands) log("commands", p, null, cmd);
        } else if (cfg.logConsoleCommands) {
            BlockPos at = src.getPosition();
            boolean placed = e != null || who.equals("COMMAND_BLOCK");
            LogWriter.log("console_commands", who, null,
                    placed && src.getEntityWorld() != null ? BlockUtil.dimKey(src.getEntityWorld()) : null,
                    at.getX(), at.getY(), at.getZ(), src.getName(), cmd);
        }
    }

    // ---------- sessions ----------

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.player instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.player;
        PlayerIndex.touch(sp);
        GameType mode = sp.interactionManager.getGameType();
        GAME_MODES.put(sp.getUniqueID(), mode);
        if (!HistoryKeeper.active() || !Config.get().logSessions) return;
        log("sessions", sp, sp.getPlayerIP(), mode == GameType.SURVIVAL ? "login" : "login (" + mode.getName() + ")");
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (!(event.player instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.player;
        PlayerIndex.touch(sp);
        if (HistoryKeeper.active()) {
            InventoryService.snapshot(sp, "logout", null);
            if (Config.get().logSessions) log("sessions", sp, null, "logout");
        }
        Inspector.clear(sp.getUniqueID());
        ContainerTracker.clear(sp.getUniqueID());
        GAME_MODES.remove(sp.getUniqueID());
    }

    /** 1.12.2 has no event for this, so compare every tick. */
    @SubscribeEvent
    public void onPlayerTick(TickEvent.PlayerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !(event.player instanceof EntityPlayerMP)) return;
        EntityPlayerMP sp = (EntityPlayerMP) event.player;
        GameType now = sp.interactionManager.getGameType();
        GameType was = GAME_MODES.put(sp.getUniqueID(), now);
        if (was == null || was == now || !HistoryKeeper.active() || !Config.get().logGameMode) return;
        log("game_mode", sp, null, was.getName() + " -> " + now.getName());
    }

    @SubscribeEvent
    public void onDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logDimensions || !(event.player instanceof EntityPlayerMP)) return;
        log("dimensions", event.player, BlockUtil.dimKey(event.fromDim), "changed dimension");
    }

    // ---------- items ----------

    @SubscribeEvent
    public void onPickup(PlayerEvent.ItemPickupEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logItemPickups || !(event.player instanceof EntityPlayerMP)) return;
        ItemStack st = event.getStack();
        if (!st.isEmpty()) log("item_pickups", event.player, BlockUtil.itemKey(st), "x" + st.getCount());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onToss(ItemTossEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logItemDrops || !(event.getPlayer() instanceof EntityPlayerMP)) return;
        ItemStack st = event.getEntityItem().getItem();
        if (!st.isEmpty()) log("item_drops", event.getPlayer(), BlockUtil.itemKey(st), "x" + st.getCount());
    }

    // ---------- deaths ----------

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onDeath(LivingDeathEvent event) {
        EntityLivingBase victim = event.getEntityLiving();
        if (victim.world.isRemote || !HistoryKeeper.active()) return;
        if (victim instanceof EntityPlayerMP) InventoryService.snapshot((EntityPlayerMP) victim, "death", null);

        Entity killer = event.getSource().getTrueSource();
        BlockPos at = new BlockPos(victim);
        boolean byPlayer = killer instanceof EntityPlayer;
        if (byPlayer ? !Config.get().logEntityKills : !Config.get().logEntityDeath) return;
        LogWriter.log(byPlayer ? "entity_kills" : "entity_death",
                byPlayer ? name((EntityPlayer) killer) : "SERVER", byPlayer ? uuid((EntityPlayer) killer) : null,
                BlockUtil.dimKey(victim.world), at.getX(), at.getY(), at.getZ(), Actor.entityName(victim),
                event.getSource().getDamageType() + (byPlayer || killer == null ? "" : " by " + Actor.entityName(killer)));
    }
}
