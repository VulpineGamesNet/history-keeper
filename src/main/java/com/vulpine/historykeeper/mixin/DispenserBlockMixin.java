package com.vulpine.historykeeper.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.vulpine.historykeeper.log.Causes;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;

/** TNT, lava and fire out of a dispenser belong to whoever placed it. */
@Mixin(DispenserBlock.class)
abstract class DispenserBlockMixin {

    @WrapMethod(method = "dispenseFrom")
    private void historykeeper$dispense(ServerLevel level, BlockState state, BlockPos pos, Operation<Void> original) {
        Causes.block(level, pos, () -> original.call(level, state, pos));
    }
}
