package com.vulpine.historykeeper.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.brigadier.ParseResults;
import com.vulpine.historykeeper.log.Causes;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Commands.class)
abstract class CommandsMixin {

    @WrapMethod(method = "performCommand")
    private void historykeeper$command(ParseResults<CommandSourceStack> parsed, String command, Operation<Void> original) {
        Causes.command(parsed.getContext().getSource(), () -> original.call(parsed, command));
    }
}
