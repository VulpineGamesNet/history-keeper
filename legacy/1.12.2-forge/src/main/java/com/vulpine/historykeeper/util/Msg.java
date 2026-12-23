package com.vulpine.historykeeper.util;

import com.vulpine.historykeeper.HistoryKeeper;
import net.minecraft.command.ICommandSender;
import net.minecraft.network.rcon.RConConsoleSource;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraft.util.text.event.HoverEvent;

/** Plain chat components only, so clients need nothing. */
public final class Msg {

    public static ITextComponent text(String s, TextFormatting color) {
        ITextComponent c = new TextComponentString(s);
        c.getStyle().setColor(color);
        return c;
    }

    public static ITextComponent hover(ITextComponent c, String tip) {
        c.getStyle().setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new TextComponentString(tip)));
        return c;
    }

    public static ITextComponent button(String label, String command) {
        ITextComponent c = hover(text("[" + label + "]", TextFormatting.GREEN), command);
        c.getStyle().setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        return c;
    }

    /**
     * Safe from any thread. An RCON client only gets what is sent before its command returns, and
     * most answers here come later from the database, so those also go to the server log.
     */
    public static void send(ICommandSender to, ITextComponent msg) {
        HistoryKeeper.onServerThread(() -> {
            to.sendMessage(msg);
            if (to instanceof RConConsoleSource) HistoryKeeper.LOGGER.info(msg.getUnformattedText());
        });
    }

    public static void send(ICommandSender to, String msg, TextFormatting color) { send(to, text(msg, color)); }

    private Msg() { }
}
