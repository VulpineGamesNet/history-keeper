package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.cmd.HistoryKeeperCommand;
import com.vulpine.historykeeper.cmd.Inspector;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.inv.InventoryService;
import com.vulpine.historykeeper.util.BlockUtil;
import com.vulpine.historykeeper.util.Ticker;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.item.ItemTossEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.level.PistonEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.List;

/** All gameplay hooks. Everything here must stay cheap: enqueue and return. */
public class EventListeners {

    private static String name(Player p) { return p.getGameProfile().getName(); }
    private static String uuid(Player p) { return p.getUUID().toString(); }

    // ---------- who is acting ----------

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Pre event) {
        Causes.clear();
        Causes.forgetTick();
    }

    @SubscribeEvent
    public void onLevelTick(LevelTickEvent.Pre event) { newTurn(event.getLevel()); }

    @SubscribeEvent
    public void onLevelTicked(LevelTickEvent.Post event) { newTurn(event.getLevel()); }

    private static void newTurn(Level level) {
        if (level.isClientSide()) return;
        Causes.clear();
        Causes.forgetTick();
    }

    @SubscribeEvent
    public void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) Causes.unload(level);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onEntityTick(EntityTickEvent.Pre event) {
        if (!event.getEntity().level().isClientSide()) Causes.entity(event.getEntity());
    }

    @SubscribeEvent
    public void onEntityTicked(EntityTickEvent.Post event) {
        if (!event.getEntity().level().isClientSide()) Causes.clear();
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onPlayerTick(PlayerTickEvent.Pre event) {
        if (event.getEntity() instanceof ServerPlayer sp) Causes.player(sp);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onPlayerTicked(PlayerTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer) Causes.clear();
    }

    /** Clicks set the cause until the packet is dealt with; ServerTaskMixin ends it. */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onClick(PlayerInteractEvent.RightClickBlock event) { clicked(event); }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onClick(PlayerInteractEvent.RightClickItem event) { clicked(event); }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onClick(PlayerInteractEvent.LeftClickBlock event) { clicked(event); }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onClick(PlayerInteractEvent.EntityInteract event) { clicked(event); }

    private static void clicked(PlayerInteractEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) Causes.player(sp);
    }

    /** Remembers who built a wither, lit TNT or started a contraption, for everything it destroys later. */
    @SubscribeEvent
    public void onJoinLevel(EntityJoinLevelEvent event) {
        if (event.loadedFromDisk() || !(event.getLevel() instanceof ServerLevel level)) return;
        Entity e = event.getEntity();
        boolean tnt = e instanceof PrimedTnt;
        if (!tnt && !(e instanceof WitherBoss) && !Causes.vehicle(e)) return;
        if (!Causes.tracked(level) || Actor.owner(e, 0) != null) return;
        Actor by = tnt ? Causes.owner(level, e.blockPosition()) : null;
        if (by == null) by = Causes.acting(level, e.blockPosition());
        // lit by redstone or another blast, and placed before the last restart
        if (tnt && (by == null || by.playerOnly() == null)) by = Actor.of(new Machine(BlockUtil.dimKey(level), e.getBlockX(), e.getBlockY(), e.getBlockZ(), "minecraft:tnt"));
        if (by != null && tnt) by = by.called("tnt");
        if (by != null) by.own(e);
    }

    // ---------- blocks ----------

    @SubscribeEvent
    public void onInspectBreak(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level) || !(event.getPlayer() instanceof ServerPlayer sp)
                || !Inspector.isInspecting(sp)) return;
        event.setCanceled(true);
        Inspector.showBlock(sp, level, event.getPos(), 1);
    }

    /** Last, so that a break another mod cancels never gets here. {@link BlockChanges} logs it once it happens. */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onBreak(BlockEvent.BreakEvent event) {
        if (!HistoryKeeper.active() || !(event.getLevel() instanceof ServerLevel level) || !Causes.tracked(level)) return;
        Player player = event.getPlayer();
        BlockPos pos = event.getPos();
        boolean byHand = byHand(player, pos);
        if (byHand) Causes.player(player);
        BlockChanges.announce(level, pos, new Causes.Pending(Actor.of(player), "break", !byHand,
                Config.get().logBlockBreak, event.getState(), BlockUtil.blockEntityNbt(level, pos)));
    }

    /**
     * Quarries break blocks as a fake player, usually under their owner's name, so the name says
     * nothing. A few pass the real player instead, hence the distance check; it is wide enough
     * for hammers and vein miners.
     */
    private static boolean byHand(Player player, BlockPos pos) {
        return player instanceof ServerPlayer && !(player instanceof FakePlayer)
                && player.blockPosition().closerThan(pos, 32);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onPlace(BlockEvent.EntityPlaceEvent event) {
        if (!HistoryKeeper.active() || !(event.getLevel() instanceof ServerLevel level) || !Causes.tracked(level)) return;
        BlockChanges.placed(level, event.getEntity(), event);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onFluidPlace(BlockEvent.FluidPlaceBlockEvent event) {
        if (!HistoryKeeper.active() || !(event.getLevel() instanceof ServerLevel level) || !Causes.tracked(level)) return;
        BlockChanges.byFluid(level, event.getPos().immutable(), event.getLiquidPos(), event.getOriginalState(), event.getNewState());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!HistoryKeeper.active() || !(event.getLevel() instanceof ServerLevel level) || !Causes.tracked(level)) return;
        var explosion = event.getExplosion();
        Entity src = explosion.getDirectSourceEntity();
        Actor by = Actor.owner(src, 0);
        if (by == null) by = Actor.owner(explosion.getIndirectSourceEntity(), 0);
        if (by == null) by = src != null ? Actor.of(src) : Causes.acting(level, BlockPos.containing(explosion.center()));
        if (by == null) by = new Actor("EXPLOSION", null);

        List<BlockPos> affected = event.getAffectedBlocks();
        int solid = 0;
        for (BlockPos pos : affected) if (!level.getBlockState(pos).isAir()) solid++;
        // ATM10 has explosions that clear thousands of blocks at once. Logging every
        // one would flood the writer queue, so oversized blasts are summarised instead.
        int limit = Config.get().explosionBlockLimit;
        boolean log = Config.get().logExplosions, each = log && (limit < 0 || solid <= limit) && BlastBudget.take(solid);
        if (log && !each) {
            BlockPos at = affected.get(0);
            LogWriter.log("explosions", by, BlockUtil.dimKey(level),
                    at.getX(), at.getY(), at.getZ(), null,
                    "destroyed " + solid + " blocks (not individually logged)");
        }
        for (BlockPos pos : affected) {
            BlockState state = level.getBlockState(pos);
            // the contents of a chest are worth a row in any blast
            boolean row = each || log && state.hasBlockEntity() && BlastBudget.take(1);
            BlockChanges.announce(level, pos, new Causes.Pending(by, "explode", true, row, state, null));
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onPiston(PistonEvent.Pre event) {
        if (!HistoryKeeper.active() || !(event.getLevel() instanceof ServerLevel level) || !Causes.tracked(level)) return;
        var blocks = event.getStructureHelper();
        if (blocks != null && blocks.resolve()) BlockChanges.pushed(level, blocks.getToPush(), blocks.getPushDirection());
    }

    // ---------- interactions ----------

    @SubscribeEvent
    public void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        BlockPos pos = event.getPos();

        if (Inspector.isInspecting(sp)) {
            event.setCanceled(true);
            event.setCancellationResult(net.minecraft.world.InteractionResult.SUCCESS);
            Inspector.showBlock(sp, level, pos, 1);
            return;
        }
        if (!HistoryKeeper.active()) return;
        BlockState state = level.getBlockState(pos);
        String blockId = state.getBlock().builtInRegistryHolder().key().location().toString();
        if (level.getBlockEntity(pos) != null) ContainerTracker.rememberBlock(sp, pos, blockId);
        if (!Config.get().logInteractions) return;
        LogWriter.log("interactions", name(sp), uuid(sp), BlockUtil.dimKey(level),
                pos.getX(), pos.getY(), pos.getZ(),
                blockId,
                "right_click with " + event.getItemStack().getItem().builtInRegistryHolder().key().location());
    }

    @SubscribeEvent
    public void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (!HistoryKeeper.active() || !Config.get().logInteractions) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        Entity target = event.getTarget();
        LogWriter.log("interactions", name(sp), uuid(sp), BlockUtil.dimKey(sp.level()),
                (int) target.getX(), (int) target.getY(), (int) target.getZ(),
                target.getType().builtInRegistryHolder().key().location().toString(), "entity_interact");
    }

    @SubscribeEvent
    public void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (event.getEntity() instanceof ServerPlayer sp) ContainerTracker.forgetBlock(sp);
    }

    @SubscribeEvent
    public void onTick(ServerTickEvent.Post event) {
        Causes.clear(); // console commands run last
        Ticker.run();
        if (event.getServer().getTickCount() % 20 == 0) HopperLog.flush(false);
    }

    // ---------- containers ----------

    @SubscribeEvent
    public void onContainerOpen(PlayerContainerEvent.Open event) {
        if (!HistoryKeeper.active() || !Config.get().logContainers) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        ContainerTracker.onOpen(sp, event.getContainer());
    }

    @SubscribeEvent
    public void onContainerClose(PlayerContainerEvent.Close event) {
        if (!HistoryKeeper.active() || !Config.get().logContainers) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        ContainerTracker.onClose(sp, event.getContainer());
    }

    // ---------- chat & commands ----------

    @SubscribeEvent
    public void onChat(ServerChatEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logChat) return;
        ServerPlayer sp = event.getPlayer();
        LogWriter.log("chat", name(sp), uuid(sp), BlockUtil.dimKey(sp.level()),
                sp.getBlockX(), sp.getBlockY(), sp.getBlockZ(), null, event.getRawText());
    }

    @SubscribeEvent
    public void onCommand(CommandEvent event) {
        HistoryKeeperCommand.refundSpam(event.getParseResults());
        if (!HistoryKeeper.active()) return;
        String cmd = "/" + event.getParseResults().getReader().getString();
        Config cfg = Config.get();
        if (!cfg.commandAllowed(cmd)) return;
        var src = event.getParseResults().getContext().getSource();
        ServerPlayer sp = src.getPlayer();
        if (sp != null) {
            if (!cfg.logCommands) return;
            LogWriter.log("commands", name(sp), uuid(sp), BlockUtil.dimKey(sp.level()),
                    sp.getBlockX(), sp.getBlockY(), sp.getBlockZ(), null, cmd);
        } else {
            if (!cfg.logConsoleCommands) return;
            LogWriter.log("console_commands", "CONSOLE", null, null, 0, 0, 0, src.getTextName(), cmd);
        }
    }

    // ---------- sessions ----------

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        PlayerIndex.touch(sp);
        if (!HistoryKeeper.active() || !Config.get().logSessions) return;
        LogWriter.log("sessions", name(sp), uuid(sp), BlockUtil.dimKey(sp.level()),
                sp.getBlockX(), sp.getBlockY(), sp.getBlockZ(), sp.getIpAddress(), "login");
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        PlayerIndex.touch(sp);
        if (!HistoryKeeper.active()) return;
        InventoryService.snapshot(sp, "logout");
        if (Config.get().logSessions) {
            LogWriter.log("sessions", name(sp), uuid(sp), BlockUtil.dimKey(sp.level()),
                    sp.getBlockX(), sp.getBlockY(), sp.getBlockZ(), null, "logout");
        }
        Inspector.clear(sp.getUUID());
        ContainerTracker.clear(sp.getUUID());
    }

    @SubscribeEvent
    public void onDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logDimensions) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        LogWriter.log("dimensions", name(sp), uuid(sp), event.getTo().location().toString(),
                sp.getBlockX(), sp.getBlockY(), sp.getBlockZ(),
                event.getFrom().location().toString(), "changed dimension");
    }

    // ---------- items ----------

    @SubscribeEvent
    public void onPickup(ItemEntityPickupEvent.Post event) {
        if (!HistoryKeeper.active() || !Config.get().logItemPickups) return;
        if (!(event.getPlayer() instanceof ServerPlayer sp)) return;
        ItemStack st = event.getOriginalStack();
        LogWriter.log("item_pickups", name(sp), uuid(sp), BlockUtil.dimKey(sp.level()),
                sp.getBlockX(), sp.getBlockY(), sp.getBlockZ(),
                st.getItem().builtInRegistryHolder().key().location().toString(), "x" + st.getCount());
    }

    @SubscribeEvent
    public void onToss(ItemTossEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logItemDrops) return;
        if (!(event.getPlayer() instanceof ServerPlayer sp)) return;
        ItemStack st = event.getEntity().getItem();
        LogWriter.log("item_drops", name(sp), uuid(sp), BlockUtil.dimKey(sp.level()),
                sp.getBlockX(), sp.getBlockY(), sp.getBlockZ(),
                st.getItem().builtInRegistryHolder().key().location().toString(), "x" + st.getCount());
    }

    // ---------- deaths ----------

    @SubscribeEvent
    public void onDeath(LivingDeathEvent event) {
        if (!HistoryKeeper.active()) return;
        var victim = event.getEntity();
        Level level = victim.level();
        if (level.isClientSide()) return;
        Entity killer = event.getSource().getEntity();

        if (victim instanceof ServerPlayer dead) {
            InventoryService.snapshot(dead, "death");
        }
        String victimId = victim instanceof Player p ? name(p)
                : victim.getType().builtInRegistryHolder().key().location().toString();

        if (killer instanceof Player kp && Config.get().logEntityKills) {
            LogWriter.log("entity_kills", name(kp), uuid(kp), BlockUtil.dimKey(level),
                    victim.getBlockX(), victim.getBlockY(), victim.getBlockZ(), victimId,
                    event.getSource().getMsgId());
        } else if (Config.get().logEntityDeath) {
            LogWriter.log("entity_death", killer instanceof Player kp2 ? name(kp2) : "SERVER",
                    killer instanceof Player kp3 ? uuid(kp3) : null, BlockUtil.dimKey(level),
                    victim.getBlockX(), victim.getBlockY(), victim.getBlockZ(), victimId,
                    event.getSource().getMsgId());
        }
    }
}
