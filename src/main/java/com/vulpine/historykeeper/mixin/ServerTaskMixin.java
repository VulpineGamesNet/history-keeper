package com.vulpine.historykeeper.mixin;

import com.vulpine.historykeeper.log.Causes;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A player's packet is one server task. When it is done, the player is no longer behind what happens next. */
@Mixin(MinecraftServer.class)
abstract class ServerTaskMixin {

    @Inject(method = "doRunTask(Lnet/minecraft/server/TickTask;)V", at = @At("RETURN"))
    private void historykeeper$taskDone(CallbackInfo ci) { Causes.clear(); }
}
