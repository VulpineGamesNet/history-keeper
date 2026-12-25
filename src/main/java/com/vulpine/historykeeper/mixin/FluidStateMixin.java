package com.vulpine.historykeeper.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.vulpine.historykeeper.log.Causes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(FluidState.class)
abstract class FluidStateMixin {

    @WrapMethod(method = "tick")
    private void historykeeper$flow(Level level, BlockPos pos, Operation<Void> original) {
        Causes.fluid(level, pos, () -> original.call(level, pos));
    }
}
