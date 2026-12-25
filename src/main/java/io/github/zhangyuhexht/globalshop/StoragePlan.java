package io.github.zhangyuhexht.globalshop;

import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

final class StoragePlan {
    record Fit(StoragePlan plan, int capacity) {}

    private final ItemStack[] before;
    private final ItemStack[] after;

    private StoragePlan(ItemStack[] before, ItemStack[] after) {
        this.before = before;
        this.after = after;
    }

    static int limit(PlayerInventory inventory, ItemStack item, Settings settings) {
        if (settings.flag("overstack.allow-overstack")) {
            int asserted = settings.number("overstack.delivery-stack-limit", 0, Settings.MAX_QUANTITY);
            if (asserted > 0) return asserted;
        }
        return Math.max(1, Math.min(inventory.getMaxStackSize(), item.getMaxStackSize()));
    }

    static StoragePlan takeHand(PlayerInventory inventory, int slot, ItemStack expected) {
        ItemStack[] before = copy(inventory.getStorageContents());
        if (slot != inventory.getHeldItemSlot() || !expected.equals(before[slot])) return null;
        ItemStack[] after = before.clone();
        after[slot] = null;
        return new StoragePlan(before, after);
    }

    static Fit fit(PlayerInventory inventory, ItemStack item, int quantity, Settings settings) {
        int limit = limit(inventory, item, settings);
        return fit(inventory.getStorageContents(), item, quantity, limit, settings.flag("overstack.split-delivery"));
    }

    static Fit fit(ItemStack[] contents, ItemStack item, int quantity, int limit, boolean split) {
        if (quantity < 1 || limit < 1) throw new IllegalArgumentException("quantity and limit must be positive");
        ItemStack[] before = copy(contents);
        ItemStack[] after = before.clone();
        int remaining = quantity;
        int largest = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int slot = 0; slot < after.length; slot++) {
                ItemStack stack = after[slot];
                boolean empty = empty(stack);
                if (pass == 0 && (empty || !stack.isSimilar(item)) || pass == 1 && !empty) continue;
                int current = empty ? 0 : stack.getAmount();
                int space = Math.max(0, limit - current);
                largest = Math.max(largest, space);
                if (space == 0 || !split && space < remaining) continue;
                int moved = Math.min(space, remaining);
                ItemStack changed = (empty ? item : stack).clone();
                changed.setAmount(current + moved);
                after[slot] = changed;
                remaining -= moved;
                if (remaining == 0) return new Fit(new StoragePlan(before, after), quantity);
            }
        }
        return new Fit(null, split ? quantity - remaining : largest);
    }

    boolean isBefore(PlayerInventory inventory) {
        return matches(inventory.getStorageContents(), before);
    }

    boolean isAfter(PlayerInventory inventory) {
        return matches(inventory.getStorageContents(), after);
    }

    void apply(PlayerInventory inventory) {
        inventory.setStorageContents(copy(after));
    }

    void restore(PlayerInventory inventory) {
        inventory.setStorageContents(copy(before));
    }

    private static boolean matches(ItemStack[] first, ItemStack[] second) {
        if (first.length != second.length) return false;
        for (int index = 0; index < first.length; index++) {
            ItemStack left = first[index];
            ItemStack right = second[index];
            if (empty(left) && empty(right)) continue;
            if (left == null || !left.equals(right)) return false;
        }
        return true;
    }

    private static ItemStack[] copy(ItemStack[] contents) {
        ItemStack[] result = new ItemStack[contents.length];
        for (int index = 0; index < contents.length; index++) {
            if (!empty(contents[index])) result[index] = contents[index].clone();
        }
        return result;
    }

    static boolean empty(ItemStack stack) {
        return stack == null || stack.getAmount() <= 0 || stack.getType().isAir();
    }
}
