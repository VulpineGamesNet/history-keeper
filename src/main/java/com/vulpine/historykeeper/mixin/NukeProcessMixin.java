package com.vulpine.historykeeper.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.vulpine.historykeeper.log.Nukes;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The start of such an explosion, while whoever or whatever set it off is still known. */
@Pseudo
@Mixin(targets = {"com.brandon3055.draconicevolution.blocks.reactor.ProcessExplosion", "com.buuz135.industrial.utils.explosion.ProcessExplosion"}, remap = false)
abstract class NukeProcessMixin {

    @Inject(method = "<init>", at = @At("RETURN"), require = 0, remap = false)
    private void historykeeper$started(CallbackInfo ci, @Local(argsOnly = true) BlockPos origin, @Local(argsOnly = true) ServerLevel level) {
        Nukes.started(level, origin);
    }
}
