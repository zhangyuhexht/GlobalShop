package io.github.zhangyuhexht.globalshop;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

import static io.github.zhangyuhexht.globalshop.MarketData.*;

final class MarketService {
    enum BuyMode { ALL, ONE, CUSTOM }
    record SaleInput(int slot, ItemStack stack) {}
    private record Applied(StoragePlan plan, Player player, String previousMarker) {}

    private final JavaPlugin plugin;
    private final Settings settings;
    private final MainThread main;
    private final MarketStore store;
    private final NamespacedKey inventoryMarker;
    private final Set<UUID> busy = new HashSet<>();
    private final Set<UUID> debiting = new HashSet<>();
    private final Set<UUID> paying = new HashSet<>();
    private final Map<UUID, Long> lastSale = new HashMap<>();

    MarketService(JavaPlugin plugin, Settings settings, MainThread main, MarketStore store) {
        this.plugin = plugin;
        this.settings = settings;
        this.main = main;
        this.store = store;
        inventoryMarker = new NamespacedKey(plugin, "inventory_operation");
    }

    boolean locked(Player player) {
        return busy.contains(player.getUniqueId());
    }

    SaleInput saleInput(Player player) {
        requirePlayer(player, true);
        if (locked(player)) throw new Rejected("shop-busy");
        ItemStack held = player.getInventory().getItemInMainHand();
        checkSaleItem(player, held);
        return new SaleInput(player.getInventory().getHeldItemSlot(), held.clone());
    }

    void sell(Player seller, SaleInput input, String text) {
        try {
            requirePlayer(seller, true);
            checkSaleItem(seller, input.stack());
            if (hand(seller, input) == null) throw new Rejected("hand-changed");
            Prices.Rules rules = rules(false);
            double price = Prices.parse(text, rules);
            Prices.quote(price, input.stack().getAmount(), rules);
            Listing listing = listing(seller, input.stack(), price);
            lock(seller);
            main.durable(() -> store.prepareSale(listing), operation -> applySale(operation, input),
                    error -> reject(seller.getUniqueId(), error), seller.getUniqueId(), "prepare sell " + listing.id());
        } catch (Rejected refusal) {
            settings.send(seller, refusal.key());
        }
    }

    void buy(Player buyer, Listing listing, int quantity, BuyMode mode) {
        try {
            requirePlayer(buyer, false);
            if (mode == BuyMode.ALL && !settings.flag("purchase.allow-all")
                    || mode == BuyMode.CUSTOM && !settings.flag("purchase.allow-custom")) throw new Rejected("purchase-disabled");
            Prices.Rules rules = rules(true);
            if (quantity < 1 || quantity > rules.maxQuantity()) throw new Rejected("invalid-quantity");
            if (buyer.getUniqueId().equals(listing.sellerId())) throw new Rejected("own-listing");
            if (quantity > listing.quantity()) throw new Rejected("quantity-changed");
            lock(buyer);
            take(buyer, listing, Kind.BUY, quantity, rules);
        } catch (Rejected refusal) {
            settings.send(buyer, refusal.key());
        }
    }

    void delist(Player seller, Listing listing) {
        try {
            requirePlayer(seller, true);
            if (!seller.getUniqueId().equals(listing.sellerId())) throw new Rejected("not-owner");
            lock(seller);
            take(seller, listing, Kind.DELIST, 0, null);
        } catch (Rejected refusal) {
            settings.send(seller, refusal.key());
        }
    }

    void reprice(Player seller, Listing listing, String input) {
        try {
            requirePlayer(seller, true);
            if (locked(seller)) throw new Rejected("shop-busy");
            Prices.Rules rules = rules(false);
            double price = Prices.parse(input, rules);
            main.once(store.reprice(listing.id(), seller.getUniqueId(), price, rules), updated -> {
                settings.send(seller, "price-updated", "price", settings.money(price));
                log("reprice", updated.id() + " seller=" + updated.sellerId() + " price=" + price);
            }, error -> main.failure(seller, error));
        } catch (Rejected refusal) {
            settings.send(seller, refusal.key());
        }
    }

    private void take(Player player, Listing listing, Kind kind, int quantity, Prices.Rules rules) {
        UUID actor = player.getUniqueId();
        UUID id = UUID.randomUUID();
        String playerName = player.getName();
        main.durable(() -> store.prepareTake(id, kind, actor, playerName, listing.id(), quantity, listing.unitPrice(), rules),
                operation -> {
                    if (kind == Kind.BUY) checkBeforeDebit(operation);
                    else deliver(operation);
                }, error -> reject(actor, error), actor, "prepare " + kind + " " + id);
    }

    private void applySale(Operation op, SaleInput input) {
        Player player = online(op.actorId());
        try {
            requirePlayer(player, true);
            checkSaleItem(player, input.stack());
            StoragePlan plan = hand(player, input);
            if (plan == null) throw new Rejected("hand-changed");
            apply(op, player, plan);
        } catch (Rejected refusal) {
            abort(op, refusal.key());
        }
    }

    private void checkBeforeDebit(Operation op) {
        try {
            checkBuyer(op);
        } catch (Rejected refusal) {
            abort(op, refusal.key());
            return;
        }
        debiting.add(op.id());
        main.durable(() -> store.advance(op.id(), Phase.PREPARED, Phase.DEBITING), this::debit,
                error -> reject(op.actorId(), error), op.actorId(), "begin debit " + op.id());
    }

    private void debit(Operation op) {
        Money.Account account;
        try {
            account = checkBuyer(op);
        } catch (Rejected refusal) {
            abort(op, refusal.key());
            return;
        }
        Money.Result result = account.withdraw(online(op.actorId()), op.total());
        switch (result.status()) {
            case FAILURE -> {
                plugin.getLogger().warning("Vault 拒绝扣款 " + op.id() + " " + result.detail());
                abort(op, "withdraw-failed");
            }
            case SUCCESS -> main.durable(() -> store.advance(op.id(), Phase.DEBITING, Phase.FUNDED), funded -> {
                debiting.remove(op.id());
                deliver(funded);
            }, error -> reject(op.actorId(), error), op.actorId(), "record debit " + op.id());
            case UNKNOWN -> {
                plugin.getLogger().severe("Vault 扣款结果待核对 " + op.id() + " buyer=" + op.actorId()
                        + " amount=" + op.total() + " " + result.detail());
                main.durable(() -> store.note(op.id(), result.detail()), ignored -> {
                    debiting.remove(op.id());
                    busy.remove(op.actorId());
                    settings.send(online(op.actorId()), "operation-review", "id", op.id());
                }, error -> reject(op.actorId(), error), op.actorId(), "flag debit " + op.id());
            }
        }
    }

    private Money.Account checkBuyer(Operation op) {
        Player player = online(op.actorId());
        requirePlayer(player, false);
        Money.Account account = account(true);
        try {
            if (!account.has(player, op.total())) throw new Rejected("insufficient-funds");
        } catch (Rejected refusal) {
            throw refusal;
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING, "Vault 余额检查失败 " + op.id(), error);
            throw new Rejected("economy-unavailable");
        }
        deliveryPlan(player, op);
        return account;
    }

    private void deliver(Operation op) {
        Player player = online(op.actorId());
        try {
            requirePlayer(player, op.kind() == Kind.DELIST);
            apply(op, player, deliveryPlan(player, op));
        } catch (Rejected refusal) {
            abort(op, refusal.key());
        }
    }

    private StoragePlan deliveryPlan(Player player, Operation op) {
        ItemStack item;
        try {
            item = ItemStack.deserializeBytes(op.item().itemData());
            if (StoragePlan.empty(item) || item.getAmount() != 1) throw new IllegalStateException("Invalid serialized prototype");
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "商品无法反序列化 " + op.itemId(), error);
            throw new Rejected("item-data");
        }
        StoragePlan.Fit fit = StoragePlan.fit(player.getInventory(), item, op.quantity(), settings);
        if (fit.plan() != null) return fit.plan();
        if (settings.flag("purchase.detailed-inventory-error")) {
            settings.send(player, "inventory-detail", "quantity", op.quantity(), "capacity", fit.capacity());
            throw new Rejected("inventory-detail-shown");
        }
        throw new Rejected("inventory-full");
    }

    private void apply(Operation op, Player player, StoragePlan plan) {
        if (!plan.isBefore(player.getInventory())) {
            abort(op, "inventory-changed");
            return;
        }
        Applied applied = new Applied(plan, player, marker(player));
        try {
            plan.apply(player.getInventory());
            if (!plan.isAfter(player.getInventory())) throw new IllegalStateException("Server changed the inventory delivery");
            setMarker(player, op.id().toString());
            player.saveData();
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "背包变更失败 " + op.id(), error);
            if (restore(op, applied)) abort(op, "inventory-changed");
            else flagInventory(op, error.toString());
            return;
        }
        main.once(store.finish(op.id(), false), this::complete, error -> checkFinish(op, applied, error));
    }

    private void checkFinish(Operation op, Applied applied, Throwable error) {
        plugin.getLogger().log(Level.WARNING, "核对交易提交状态 " + op.id(), error);
        main.durable(() -> store.operation(op.id()), current -> {
            if (current != null && current.phase() == Phase.DONE) {
                complete(current);
                return;
            }
            if (current == null || current.phase() != op.phase()) {
                flagInventory(op, "Unexpected database state after applying the inventory change");
                return;
            }
            Player player = online(op.actorId());
            if (player == applied.player() && op.id().toString().equals(marker(player))
                    && applied.plan().isAfter(player.getInventory())) {
                if (restore(op, applied)) abort(op, "transaction-rolled-back");
                else flagInventory(op, "Inventory rollback could not be verified");
            } else {
                finishRecovered(op);
            }
        }, refusal -> flagInventory(op, refusal.key()), op.actorId(), "verify commit " + op.id());
    }

    private boolean restore(Operation op, Applied applied) {
        Player player = applied.player();
        try {
            applied.plan().restore(player.getInventory());
            if (!applied.plan().isBefore(player.getInventory())) return false;
            setMarker(player, applied.previousMarker());
            player.saveData();
            return true;
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "背包回滚无法确认 " + op.id(), error);
            return false;
        }
    }

    private void flagInventory(Operation op, String detail) {
        plugin.getLogger().severe("背包结果待核对 " + op.id() + " player=" + op.actorId() + " " + detail);
        main.durable(() -> store.flagInventory(op.id(), detail), ignored -> {
            busy.remove(op.actorId());
            settings.send(online(op.actorId()), "operation-review", "id", op.id());
        }, error -> reject(op.actorId(), error), op.actorId(), "flag inventory " + op.id());
    }

    private void finishRecovered(Operation op) {
        main.durable(() -> store.finish(op.id(), false), this::complete, error -> flagInventory(op, error.key()),
                op.actorId(), "complete inventory operation " + op.id());
    }

    private void complete(Operation op) {
        busy.remove(op.actorId());
        debiting.remove(op.id());
        announceCompletion(op);
    }

    private void announceCompletion(Operation op) {
        Player player = online(op.actorId());
        switch (op.kind()) {
            case SELL -> {
                if (player != null) lastSale.put(op.actorId(), op.createdAt());
                settings.send(player, "listed", "quantity", op.quantity(), "price", settings.money(op.unitPrice()));
                log("list", audit(op));
            }
            case DELIST -> {
                settings.send(player, "delisted", "quantity", op.quantity());
                log("delist", audit(op));
            }
            case BUY -> {
                settings.send(player, "purchased", "quantity", op.quantity(), "price", settings.money(op.total()));
                log("purchase", audit(op) + " total=" + op.total() + " fee=" + op.fee() + " net=" + op.proceeds());
                if (op.proceeds() > 0) pay(op.id());
            }
        }
    }

    private void abort(Operation op, String reason) {
        main.durable(() -> store.abort(op.id(), null, false, reason), result -> {
            debiting.remove(op.id());
            busy.remove(op.actorId());
            settings.send(online(op.actorId()), reason);
            if (op.phase() == Phase.FUNDED) pay(op.id());
            log("rollback", audit(result) + " reason=" + reason);
        }, error -> {
            debiting.remove(op.id());
            reject(op.actorId(), error);
        }, op.actorId(), "abort " + op.id());
    }

    void join(Player player) {
        UUID id = player.getUniqueId();
        if (busy.add(id)) {
            main.durable(() -> store.forActor(id), op -> recover(id, op), error -> reject(id, error), id,
                    "load player recovery " + id);
        }
        if (settings.flag("pending-payout.enabled") && settings.flag("pending-payout.pay-on-join")) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (online(id) != null) main.once(store.readyPayouts(id), ids -> ids.forEach(this::pay),
                        error -> main.failure(online(id), error));
            }, settings.number("pending-payout.join-delay-ticks", 1, 1200));
        }
    }

    private void recover(UUID actor, Operation op) {
        Player player = online(actor);
        if (op == null || player == null) {
            busy.remove(actor);
        } else if (op.phase() == Phase.DEBITING || op.phase() == Phase.ITEM_REVIEW) {
            busy.remove(actor);
            settings.send(player, "operation-review", "id", op.id());
            plugin.getLogger().warning("玩家有待核对操作 " + audit(op) + " phase=" + op.phase());
        } else if ((op.phase() == Phase.READY || op.phase() == Phase.FUNDED) && op.id().toString().equals(marker(player))) {
            finishRecovered(op);
        } else {
            abort(op, "operation-recovered");
        }
    }

    void pay(UUID id) {
        if (!paying.add(id)) return;
        UUID token = UUID.randomUUID();
        main.durable(() -> store.claimPayout(id, token), payout -> {
            if (payout == null) {
                paying.remove(id);
                return;
            }
            Money.Result result;
            Money.Account account;
            try {
                account = account(false);
            } catch (Rejected unavailable) {
                account = null;
            }
            if (account == null) {
                result = new Money.Result(Money.Status.FAILURE, "Vault economy unavailable");
            } else {
                result = account.deposit(Bukkit.getOfflinePlayer(payout.playerId()), payout.amount());
            }
            PayoutStatus status = switch (result.status()) {
                case SUCCESS -> PayoutStatus.PAID;
                case FAILURE -> PayoutStatus.READY;
                case UNKNOWN -> PayoutStatus.REVIEW;
            };
            main.durable(() -> store.resolvePayout(id, token, status, result.detail()), ignored -> {
                paying.remove(id);
                payoutMessage(payout, status, result.detail());
            }, error -> paying.remove(id), payout.playerId(), "record payout " + id);
        }, error -> paying.remove(id), null, "claim payout " + id);
    }

    private void payoutMessage(Payout payout, PayoutStatus status, String detail) {
        String amount = settings.money(payout.amount());
        Player player = online(payout.playerId());
        String audit = payout.id() + " player=" + payout.playerId() + " amount=" + payout.amount() + " type=" + payout.kind();
        if (status == PayoutStatus.REVIEW) {
            plugin.getLogger().severe("Vault 入账结果待核对 " + audit + " " + detail);
            settings.send(player, "operation-review", "id", payout.id());
        } else if (status == PayoutStatus.PAID) {
            log("payout", audit + " attempt=" + payout.attempts() + " online=" + (player != null));
            if (settings.flag("pending-payout.notify")) {
                settings.send(player, payout.kind() == PayoutKind.REFUND ? "refund-paid" : "payout-paid", "amount", amount);
            }
        } else {
            log("payout", "待入账 " + audit + " " + detail);
            if (payout.kind() == PayoutKind.REFUND || settings.flag("pending-payout.notify")) {
                settings.send(player, "payout-pending", "amount", amount, "id", payout.id());
            }
        }
    }

    void reviewDebit(CommandSender sender, UUID id, boolean charged) {
        if (debiting.contains(id)) {
            settings.send(sender, "shop-busy");
            return;
        }
        main.once(store.abort(id, Phase.DEBITING, charged, "Vault debit reviewed by " + sender.getName()), op -> {
            settings.send(sender, "review-done", "id", id);
            plugin.getLogger().info("已核对 Vault 扣款 " + audit(op) + " charged=" + charged + " by=" + sender.getName());
            if (charged) pay(id);
        }, error -> main.failure(sender, error));
    }

    void reviewInventory(CommandSender sender, UUID id, boolean applied) {
        if (applied) {
            main.once(store.finish(id, true), op -> {
                plugin.getLogger().info("已核对背包变更 " + audit(op) + " applied=true by=" + sender.getName());
                announceCompletion(op);
                settings.send(sender, "review-done", "id", id);
            }, error -> main.failure(sender, error));
        } else {
            main.once(store.abort(id, Phase.ITEM_REVIEW, true, "Inventory restored; reviewed by " + sender.getName()), op -> {
                plugin.getLogger().info("已核对背包变更 " + audit(op) + " applied=false by=" + sender.getName());
                if (op.kind() == Kind.BUY) pay(id);
                settings.send(sender, "review-done", "id", id);
            }, error -> main.failure(sender, error));
        }
    }

    void reviewPayout(CommandSender sender, UUID id, String action) {
        if (paying.contains(id)) {
            settings.send(sender, "shop-busy");
            return;
        }
        if (action.equals("attempt")) {
            pay(id);
            settings.send(sender, "payout-attempt", "id", id);
            return;
        }
        boolean paid = action.equals("paid");
        main.once(store.reviewPayout(id, paid), ignored -> {
            plugin.getLogger().info("已核对 Vault 入账 " + id + " paid=" + paid + " by=" + sender.getName());
            settings.send(sender, "review-done", "id", id);
            if (!paid) pay(id);
        }, error -> main.failure(sender, error));
    }

    Prices.Rules rules(boolean required) {
        try {
            Money.Account account = account(required);
            return settings.rules(account == null ? -1 : account.digits());
        } catch (Rejected refusal) {
            throw refusal;
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING, "读取 Vault 货币精度失败", error);
            throw new Rejected("economy-unavailable");
        }
    }

    Money.Account account(boolean required) {
        try {
            Money.Account account = Money.account(settings);
            if (required && account == null) throw new Rejected("economy-unavailable");
            return account;
        } catch (Rejected refusal) {
            throw refusal;
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING, "读取 Vault 经济服务失败", error);
            throw new Rejected("economy-unavailable");
        }
    }

    private void checkSaleItem(Player player, ItemStack stack) {
        if (!settings.flag("listing.enabled")) throw new Rejected("listing-disabled");
        if (StoragePlan.empty(stack)) throw new Rejected("empty-hand");
        if (settings.blacklisted(stack.getType())) throw new Rejected("blacklisted");
        int quantity = stack.getAmount();
        if (quantity > settings.number("listing.max-quantity", 1, Settings.MAX_QUANTITY)) throw new Rejected("listing-limit");
        if (settings.flag("overstack.allow-overstack")) {
            if (quantity > settings.number("overstack.max-stack-amount", 1, Settings.MAX_QUANTITY)) throw new Rejected("overstack-limit");
        } else if (quantity > StoragePlan.limit(player.getInventory(), stack, settings)) {
            throw new Rejected("overstack-disabled");
        }
        long cooldown = settings.number("listing.cooldown-seconds", 0, 86_400) * 1000L;
        long time = System.currentTimeMillis();
        long previous = lastSale.getOrDefault(player.getUniqueId(), 0L);
        if (!player.hasPermission("globalshop.bypass") && previous + cooldown > time) {
            settings.send(player, "cooldown", "seconds", Math.ceilDiv(previous + cooldown - time, 1000));
            throw new Rejected("cooldown-shown");
        }
        if (lastSale.size() > 4096) lastSale.values().removeIf(value -> value + 86_400_000L < time);
    }

    private Listing listing(Player seller, ItemStack original, double price) {
        ItemStack prototype = original.clone();
        prototype.setAmount(1);
        try {
            byte[] data = prototype.serializeAsBytes();
            if (!prototype.equals(ItemStack.deserializeBytes(data))) throw new IllegalStateException("Item serialization round trip changed its data");
            ItemMeta meta = prototype.getItemMeta();
            PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
            String name = "";
            String lore = "";
            if (meta != null) {
                if (meta.hasDisplayName()) name = plain.serialize(meta.displayName());
                if (meta.hasItemName()) name += " " + plain.serialize(meta.itemName());
                if (meta.lore() != null) lore = String.join("\n", meta.lore().stream().map(plain::serialize).toList());
            }
            return new Listing(UUID.randomUUID(), seller.getUniqueId(), seller.getName(), data,
                    prototype.getType().getKey().toString(), name.toLowerCase(Locale.ROOT), lore.toLowerCase(Locale.ROOT),
                    original.getAmount(), price, System.currentTimeMillis());
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "主手物品序列化失败 " + seller.getUniqueId(), error);
            throw new Rejected("item-data");
        }
    }

    private static StoragePlan hand(Player player, SaleInput input) {
        return StoragePlan.takeHand(player.getInventory(), input.slot(), input.stack());
    }

    private static void requirePlayer(Player player, boolean sell) {
        if (player == null || !player.isOnline() || player.isDead()) throw new Rejected("player-unavailable");
        if (!player.hasPermission("globalshop.use") || sell && !player.hasPermission("globalshop.sell")) {
            throw new Rejected("no-permission");
        }
    }

    private void lock(Player player) {
        if (!busy.add(player.getUniqueId())) throw new Rejected("shop-busy");
    }

    private void reject(UUID actor, Rejected refusal) {
        busy.remove(actor);
        settings.send(online(actor), refusal.key());
    }

    private String marker(Player player) {
        return player.getPersistentDataContainer().get(inventoryMarker, PersistentDataType.STRING);
    }

    private void setMarker(Player player, String value) {
        if (value == null) player.getPersistentDataContainer().remove(inventoryMarker);
        else player.getPersistentDataContainer().set(inventoryMarker, PersistentDataType.STRING, value);
    }

    private static Player online(UUID id) {
        Player player = Bukkit.getPlayer(id);
        return player != null && player.isOnline() ? player : null;
    }

    private void log(String action, String details) {
        if (settings.flag("logging." + action)) plugin.getLogger().info("[" + action + "] " + details);
    }

    private static String audit(Operation op) {
        return op.id() + " actor=" + op.actorId() + " item=" + op.itemId() + " quantity=" + op.quantity();
    }
}
