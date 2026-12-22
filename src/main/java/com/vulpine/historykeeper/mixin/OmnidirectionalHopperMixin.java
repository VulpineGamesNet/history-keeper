package com.vulpine.historykeeper.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.vulpine.historykeeper.log.HopperLog;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;

/**
 * PneumaticCraft's omnidirectional hopper. With an Entity Tracker upgrade it empties the inventory
 * of any player standing at its input, which no event reports. Optional: without PneumaticCraft
 * nothing is applied.
 */
@Pseudo
@Mixin(targets = "me.desht.pneumaticcraft.common.block.entity.hopper.OmnidirectionalHopperBlockEntity", remap = false)
abstract class OmnidirectionalHopperMixin {

    @Shadow(remap = false) public abstract IItemHandler getItemHandler(Direction dir);

    @WrapOperation(method = {"tryEntityImport", "tryEntityExport"}, require = 0, remap = false, at = @At(value = "INVOKE",
            target = "Lme/desht/pneumaticcraft/common/util/IOHelper;getSidedInventoryForEntity(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/Direction;)Ljava/util/Optional;"))
    private Optional<IItemHandler> historykeeper$player(Entity entity, Direction side, Operation<Optional<IItemHandler>> original) {
        Optional<IItemHandler> inv = original.call(entity, side);
        if (!(entity instanceof Player p)) return inv;
        return inv.map(h -> new HopperLog.PlayerInventory(h, p, (BlockEntity) (Object) this));
    }

    @WrapOperation(method = "doImport", require = 0, remap = false, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/item/ItemEntity;discard()V"))
    private void historykeeper$pickUpAll(ItemEntity entity, Operation<Void> original) {
        HopperLog.pickedUp((BlockEntity) (Object) this, entity, entity.getItem());
        original.call(entity);
    }

    @WrapOperation(method = "doImport", require = 0, remap = false, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/item/ItemEntity;setItem(Lnet/minecraft/world/item/ItemStack;)V"))
    private void historykeeper$pickUpSome(ItemEntity entity, ItemStack rest, Operation<Void> original) {
        ItemStack had = entity.getItem();
        HopperLog.pickedUp((BlockEntity) (Object) this, entity, had.copyWithCount(had.getCount() - rest.getCount()));
        original.call(entity, rest);
    }

    @WrapMethod(method = "doExport", require = 0, remap = false)
    private boolean historykeeper$push(int maxItems, Operation<Boolean> original) {
        BlockEntity self = (BlockEntity) (Object) this;
        if (!HopperLog.enabled(self.getLevel())) return original.call(maxItems);
        var before = HopperLog.count(getItemHandler(null));
        boolean moved = original.call(maxItems);
        if (moved) HopperLog.pushed(self, before, HopperLog.count(getItemHandler(null)));
        return moved;
    }
}
