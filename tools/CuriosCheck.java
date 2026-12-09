import com.vulpine.historykeeper.inv.OfflineInventoryView;
import com.vulpine.historykeeper.inv.OfflineInventoryView.CurioCell;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;

import java.util.List;

/**
 * /hk curios reads the NBT layout Curios saves instead of its API, so the layout is the contract.
 * This rebuilds that layout (as seen in live ATM10 playerdata, Curios 9.5.1) and checks where each
 * item lands in the 54-cell chest view. No test framework, no new deps.
 *
 * Run after ./gradlew build:
 *   CP=build/classes/java/main:build/moddev/artifacts/neoforge-21.1.248-merged.jar:$(paste -sd: build/moddev/serverLegacyClasspath.txt)
 *   javac -cp $CP -d /tmp/hkchk tools/CuriosCheck.java
 *   java  -cp $CP:/tmp/hkchk CuriosCheck
 */
public class CuriosCheck {

    static int checks = 0;
    static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }

    static CompoundTag item(int slot, String id, int count) {
        CompoundTag t = new CompoundTag();
        t.putInt("Slot", slot);
        t.putString("id", id);
        t.putInt("count", count);
        return t;
    }

    static CompoundTag part(int size, CompoundTag... items) {
        CompoundTag t = new CompoundTag();
        t.putInt("Size", size);
        ListTag list = new ListTag();
        for (CompoundTag i : items) list.add(i);
        t.put("Items", list);
        return t;
    }

    static CompoundTag type(String id, CompoundTag stacks, CompoundTag cosmetics) {
        CompoundTag handler = new CompoundTag();
        handler.put("Stacks", stacks);
        handler.put("Cosmetics", cosmetics);
        CompoundTag t = new CompoundTag();
        t.putString("Identifier", id);
        t.put("StacksHandler", handler);
        return t;
    }

    public static void main(String[] args) {
        ListTag types = new ListTag();
        types.add(type("ring", part(2, item(1, "irons_jewelry:ring", 1)), part(2, item(0, "minecraft:stick", 3))));
        types.add(type("talisman", part(0), part(0)));                                       // zero-size type, seen live
        types.add(type("charm", part(11, item(0, "artifacts:crystal_heart", 1), item(2, "artifacts:obsidian_skull", 1)), part(11)));
        types.add(type("broken", part(1, item(7, "minecraft:dirt", 1)), part(1)));           // slot outside its own size
        types.add(type("huge", part(60, item(59, "minecraft:diamond", 64)), part(60)));      // past the 54 cells

        List<CurioCell> cells = OfflineInventoryView.layoutCurios(types, 54);
        check(cells.size() == 6, "every occupied slot is reported, worn and cosmetic");

        check(cells.get(0).cell() == 1 && cells.get(0).line().equals("ring[1]: 1x irons_jewelry:ring"),
                "ring[1] sits in cell 1, empty ring[0] keeps cell 0");
        check(cells.get(1).cell() == 2 && cells.get(2).cell() == 4,
                "charm starts right after ring (a zero-size type takes no cells)");
        check(cells.get(3).cell() == 54 && cells.get(3).line().endsWith("(not in the chest view)"),
                "a slot outside its type's size never lands on another type's cell");
        check(cells.get(4).cell() >= 54 && cells.get(4).line().equals("huge[59]: 64x minecraft:diamond (not in the chest view)"),
                "an item past the 54 cells is still listed in chat");
        check(cells.get(5).line().equals("ring[0] (cosmetic): 3x minecraft:stick (not in the chest view)"),
                "cosmetic items come after all worn cells and are labelled");

        ListTag small = new ListTag();
        small.add(type("ring", part(2), part(2, item(1, "minecraft:stick", 3))));
        List<CurioCell> fits = OfflineInventoryView.layoutCurios(small, 54);
        check(fits.size() == 1 && fits.get(0).cell() == 2 && fits.get(0).line().equals("ring[1] (cosmetic): 3x minecraft:stick"),
                "a cosmetic item that fits takes the first cell after the worn slots");

        check(OfflineInventoryView.layoutCurios(new ListTag(), 54).isEmpty(), "no slot types at all is fine");
        ListTag junk = new ListTag();
        junk.add(new CompoundTag());
        check(OfflineInventoryView.layoutCurios(junk, 54).isEmpty(), "a type with none of the expected keys is fine");

        System.out.println(checks + " checks passed");
    }
}
