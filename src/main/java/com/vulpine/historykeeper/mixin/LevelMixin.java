package com.vulpine.historykeeper.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.vulpine.historykeeper.log.BlockChanges;
import com.vulpine.historykeeper.log.Causes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Every block change of a loaded level passes here. World generation writes to its chunks directly and does not. */
@Mixin(Level.class)
abstract class LevelMixin {
    @Shadow @Final public boolean isClientSide;

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z", at = @At("HEAD"))
    private void historykeeper$before(BlockPos pos, BlockState state, int flags, int depth, CallbackInfoReturnable<Boolean> cir) {
        BlockChanges.before((Level) (Object) this, pos, state);
    }

    @Inject(method = "markAndNotifyBlock", at = @At("HEAD"))
    private void historykeeper$after(BlockPos pos, LevelChunk chunk, BlockState old, BlockState now, int flags, int depth, CallbackInfo ci) {
        BlockChanges.after((Level) (Object) this, pos, old, now, flags);
    }

    /** Notes which block entity is next. Optional: without it machines are recorded, but not whose they are. */
    @ModifyExpressionValue(method = "tickBlockEntities", require = 0, at = @At(value = "INVOKE", target = "Ljava/util/Iterator;next()Ljava/lang/Object;"))
    private Object historykeeper$ticking(Object ticker) {
        if (!isClientSide && ticker instanceof TickingBlockEntity be) Causes.ticking(be);
        return ticker;
    }

    @WrapMethod(method = "tickBlockEntities")
    private void historykeeper$machines(Operation<Void> original) {
        Causes.blockEntities((Level) (Object) this, original::call);
    }
}
