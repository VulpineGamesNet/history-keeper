package com.vulpine.historykeeper.mixin;

import com.vulpine.historykeeper.log.Nukes;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Removes the blocks of a Draconic reactor or an Infinity Nuke; both mods have a copy of the same class. */
@Pseudo
@Mixin(targets = {"com.brandon3055.draconicevolution.lib.ExplosionHelper", "com.buuz135.industrial.utils.explosion.ExplosionHelper"}, remap = false)
abstract class NukeHelperMixin {
    @Shadow(remap = false) @Final private ServerLevel serverWorld;
    @Shadow(remap = false) private BlockPos start;

    @Inject(method = "setBlocksForRemoval", at = @At("HEAD"), require = 0, remap = false)
    private void historykeeper$planned(CallbackInfo ci) {
        Nukes.planned(this, serverWorld, start);
    }

    /** A ModifyVariable because the method returns something in one of the two. */
    @ModifyVariable(method = "removeBlock", at = @At("HEAD"), argsOnly = true, require = 0, remap = false)
    private BlockPos historykeeper$removing(BlockPos pos) {
        Nukes.removing(this, serverWorld, pos);
        return pos;
    }
}
