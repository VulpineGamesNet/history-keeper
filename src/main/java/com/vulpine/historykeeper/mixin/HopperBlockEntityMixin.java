package com.vulpine.historykeeper.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.vulpine.historykeeper.log.HopperLog;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(HopperBlockEntity.class)
abstract class HopperBlockEntityMixin {

    @WrapMethod(method = "ejectItems")
    private static boolean historykeeper$push(Level level, BlockPos pos, HopperBlockEntity hopper, Operation<Boolean> original) {
        if (!HopperLog.enabled(level)) return original.call(level, pos, hopper);
        var before = HopperLog.count(new InvWrapper(hopper));
        boolean moved = original.call(level, pos, hopper);
        if (moved) HopperLog.pushed(hopper, before, HopperLog.count(new InvWrapper(hopper)));
        return moved;
    }

    @WrapMethod(method = "addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/entity/item/ItemEntity;)Z")
    private static boolean historykeeper$pickUp(Container container, ItemEntity entity, Operation<Boolean> original) {
        if (!(container instanceof HopperBlockEntity hopper)) return original.call(container, entity);
        ItemStack before = entity.getItem().copy();
        boolean all = original.call(container, entity);
        int left = all ? 0 : entity.getItem().getCount();
        HopperLog.pickedUp(hopper, entity, before.copyWithCount(before.getCount() - left));
        return all;
    }
}
