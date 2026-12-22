package com.vulpine.historykeeper.log;

import com.vulpine.historykeeper.Config;
import com.vulpine.historykeeper.HistoryKeeper;
import com.vulpine.historykeeper.cmd.HistoryKeeperCommand;
import com.vulpine.historykeeper.cmd.Inspector;
import com.vulpine.historykeeper.db.LogWriter;
import com.vulpine.historykeeper.inv.InventoryService;
import com.vulpine.historykeeper.util.BlockUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.SubscribeEvent;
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
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.UUID;

/** All gameplay hooks. Everything here must stay cheap: enqueue and return. */
public class EventListeners {

    private static String name(Player p) { return p.getGameProfile().getName(); }
    private static String uuid(Player p) { return p.getUUID().toString(); }

    // ---------- blocks ----------

    @SubscribeEvent
    public void onBreak(BlockEvent.BreakEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logBlockBreak) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Player player = event.getPlayer();
        BlockPos pos = event.getPos();
        BlockState state = event.getState();

        if (player instanceof ServerPlayer sp && Inspector.isInspecting(sp)) {
            event.setCanceled(true);
            Inspector.showBlock(sp, level, pos, 1);
            return;
        }
        if (!byHand(player, pos)) {
            LogWriter.logBulkBlock(name(player), uuid(player), BlockUtil.dimKey(level),
                    pos.getX(), pos.getY(), pos.getZ(), "break",
                    BlockUtil.serialize(state), BlockUtil.blockEntityNbt(level, pos));
            return;
        }
        LogWriter.logBlock(name(player), uuid(player), BlockUtil.dimKey(level),
                pos.getX(), pos.getY(), pos.getZ(), "break",
                BlockUtil.serialize(state), null, BlockUtil.blockEntityNbt(level, pos));
    }

    /**
     * Quarries break blocks as a fake player, usually under their owner's name, so the name says
     * nothing. A few pass the real player instead, hence the distance check; it is wide enough
     * for hammers and vein miners.
     */
    private static boolean byHand(Player player, BlockPos pos) {
        return player instanceof ServerPlayer && !(player instanceof net.neoforged.neoforge.common.util.FakePlayer)
                && player.blockPosition().closerThan(pos, 32);
    }

    @SubscribeEvent
    public void onPlace(BlockEvent.EntityPlaceEvent event) {
        if (!HistoryKeeper.active() || !Config.get().logBlockPlace) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Entity entity = event.getEntity();
        String actor = entity instanceof Player p ? name(p) : (entity == null ? "SERVER" : entity.getType().toShortString());
        String id = entity instanceof Player p ? uuid(p) : null;
        BlockPos pos = event.getPos();
        LogWriter.logBlock(actor, id, BlockUtil.dimKey(level),
                pos.getX(), pos.getY(), pos.getZ(), "place",
                BlockUtil.serialize(event.getBlockSnapshot().getState()),
                BlockUtil.serialize(event.getPlacedBlock()), null);
    }

    @SubscribeEvent
    public void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!HistoryKeeper.active() || !Config.get().logExplosions) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Entity src = event.getExplosion().getDirectSourceEntity();
        String actor = src instanceof Player p ? name(p) : (src == null ? "EXPLOSION" : src.getType().toShortString());
        String dim = BlockUtil.dimKey(level);
        // ATM10 has explosions that clear thousands of blocks at once. Logging every
        // one would flood the writer queue, so oversized blasts are summarised instead.
        var affected = event.getAffectedBlocks();
        int limit = Config.get().explosionBlockLimit;
        if (limit >= 0 && affected.size() > limit) {
            BlockPos at = affected.isEmpty() ? BlockPos.ZERO : affected.get(0);
            LogWriter.log("explosions", actor, src instanceof Player p ? uuid(p) : null, dim,
                    at.getX(), at.getY(), at.getZ(), null,
                    "destroyed " + affected.size() + " blocks (not individually logged)");
            return;
        }
        for (BlockPos pos : affected) {
            BlockState state = level.getBlockState(pos);
            if (state.isAir()) continue;
            LogWriter.logBulkBlock(actor, src instanceof Player p ? uuid(p) : null, dim,
                    pos.getX(), pos.getY(), pos.getZ(), "explode",
                    BlockUtil.serialize(state), BlockUtil.blockEntityNbt(level, pos));
        }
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
    public void onTick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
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
