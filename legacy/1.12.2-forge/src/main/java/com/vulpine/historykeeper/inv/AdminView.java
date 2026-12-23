package com.vulpine.historykeeper.inv;

import com.vulpine.historykeeper.HistoryKeeper;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.ClickType;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.ContainerChest;
import net.minecraft.inventory.InventoryBasic;
import net.minecraft.item.ItemStack;
import net.minecraft.world.IInteractionObject;

import java.util.function.BiConsumer;

/** A vanilla double-chest screen over someone else's items. */
public final class AdminView extends InventoryBasic implements IInteractionObject {
    static final int SIZE = 54;

    private final ItemStack[] shown = new ItemStack[SIZE];
    /** Gets every slot the viewer changed; null makes the view read-only. */
    private final BiConsumer<Integer, ItemStack> onChange;
    private boolean closed;

    AdminView(String title, BiConsumer<Integer, ItemStack> onChange) {
        super(title, true, SIZE);
        this.onChange = onChange;
    }

    /** Opens it. Only slots that differ from this moment on are written back, so nothing the owner does meanwhile is undone. */
    void open(EntityPlayer viewer) {
        for (int i = 0; i < SIZE; i++) shown[i] = getStackInSlot(i).copy();
        viewer.displayGUIChest(this);
    }

    @Override
    public void closeInventory(EntityPlayer player) {
        if (closed || onChange == null) return;
        closed = true;
        for (int i = 0; i < SIZE; i++) {
            ItemStack now = getStackInSlot(i);
            if (ItemStack.areItemStacksEqual(shown[i], now)) continue;
            try {
                onChange.accept(i, now.copy());
            } catch (RuntimeException e) {
                HistoryKeeper.LOGGER.error("[HistoryKeeper] failed to save slot {} of a viewed inventory", i, e);
            }
        }
        onSaved();
    }

    /** Runs once after all changed slots were handed over. */
    private Runnable saved;
    AdminView whenSaved(Runnable r) { saved = r; return this; }
    private void onSaved() { if (saved != null) saved.run(); }

    @Override
    public Container createContainer(InventoryPlayer inv, EntityPlayer player) {
        if (onChange != null) return new ContainerChest(inv, this, player);
        return new ContainerChest(inv, this, player) {
            @Override public ItemStack slotClick(int slot, int button, ClickType type, EntityPlayer p) { return ItemStack.EMPTY; }
            @Override public ItemStack transferStackInSlot(EntityPlayer p, int index) { return ItemStack.EMPTY; }
        };
    }

    @Override
    public String getGuiID() { return "minecraft:container"; }
}
