package io.github.zhangyuhexht.globalshop;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import io.papermc.paper.datacomponent.DataComponentType;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.inventory.tooltip.TooltipContext;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerItemMendEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.logging.Level;

import static io.github.zhangyuhexht.globalshop.MarketData.*;

final class ShopGui implements Listener {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private record View(UUID owner, Search search, int page) {}
    private record Prompt(Object ticket, Consumer<String> input, Runnable cancel) {}
    private record CachedStats(Stats stats, long time, boolean platform) {}

    private final GlobalShop plugin;
    private final Settings settings;
    private final MainThread main;
    private final MarketStore store;
    private final MarketService market;
    private final Map<UUID, Prompt> prompts = new ConcurrentHashMap<>();
    private final Map<UUID, Object> tickets = new HashMap<>();
    private final Map<UUID, CachedStats> statCache = new HashMap<>();

    ShopGui(GlobalShop plugin, Settings settings, MainThread main, MarketStore store, MarketService market) {
        this.plugin = plugin;
        this.settings = settings;
        this.main = main;
        this.store = store;
        this.market = market;
    }

    void home(Player player) {
        Menu menu = menu("main", 27);
        button(menu, 10, "browse", Material.COMPASS, () -> browse(player));
        button(menu, 12, "sell", Material.EMERALD, () -> sell(player));
        button(menu, 14, "profile", Material.PLAYER_HEAD, () -> profile(player));
        button(menu, 16, "about", Material.BOOK, () -> about(player));
        if (settings.flag("search.enabled")) button(menu, 20, "search", Material.SPYGLASS,
                () -> search(player, new View(null, Search.EMPTY, 0)));
        if (settings.flag("gui.show-help-button")) button(menu, 22, "help", Material.WRITABLE_BOOK,
                () -> help(player));
        button(menu, 24, "close", Material.BARRIER, player::closeInventory);
        show(player, menu);
    }

    void profile(Player player) {
        Menu menu = new Menu(ShopText.title(settings.text("gui.titles.profile")), InventoryType.HOPPER);
        button(menu, 1, "listings", Material.CHEST, () -> catalog(player, new View(player.getUniqueId(), Search.EMPTY, 0)));
        button(menu, 3, "stats", Material.PAPER, () -> stats(player));
        button(menu, 4, "back", Material.ARROW, () -> home(player));
        show(player, menu);
    }

    void browse(Player player) {
        catalog(player, new View(null, Search.EMPTY, 0));
    }

    void sell(Player player) {
        player.closeInventory();
        try {
            MarketService.SaleInput sample = market.saleInput(player);
            prompt(player, "enter-unit-price", input -> market.sell(player, sample, input), () -> home(player),
                    "quantity", sample.stack().getAmount());
        } catch (Rejected refusal) {
            settings.send(player, refusal.key());
        }
    }

    void help(Player player) {
        settings.sendHelp(player, "help", plugin.commandName());
    }

    private void about(Player player) {
        String metadataName = plugin.getPluginMeta().getName();
        String configuredName = settings.text("about.name");
        String name = configuredName.isBlank() ? metadataName : configuredName;
        List<Component> lore = new ArrayList<>(settings.loreLines("about.credits", "author", settings.text("about.author"),
                "assistant", settings.text("about.ai-assistant")));
        String display = settings.text("about.version-mode").toLowerCase(java.util.Locale.ROOT);
        if (!display.equals("hidden")) {
            String version = display.equals("custom") ? settings.text("about.custom-version") : plugin.getPluginMeta().getVersion();
            lore.add(settings.lore("about.version-line", "version", version));
        }
        String server = settings.text("about.server-name");
        if (!server.isBlank()) lore.add(settings.lore("about.server-line", "server", server));
        lore.addAll(settings.loreLines("about.description"));
        Menu menu = menu("about", 27);
        menu.put(13, icon("about", Material.BOOK, ShopText.label(name), lore), null);
        button(menu, 22, "back", Material.ARROW, () -> home(player));
        show(player, menu);
    }

    private void catalog(Player player, View view) {
        int size = settings.number("gui.page-size", 1, 45);
        load(player, store.browse(view.owner(), view.search(), view.page(), size), page -> {
            View current = new View(view.owner(), view.search(), page.number());
            boolean personal = current.owner() != null;
            Menu menu = menu(personal ? "listings" : "browse", 54);
            int slot = 0;
            for (Listing listing : page.items()) {
                menu.put(slot++, listingIcon(player, listing), () -> details(player, listing.id(), current));
            }
            if (page.items().isEmpty()) button(menu, 22, "empty", Material.BARRIER, null);
            if (page.number() > 0) button(menu, 45, "previous", Material.ARROW,
                    () -> catalog(player, new View(current.owner(), current.search(), page.number() - 1)));
            if (page.number() + 1 < page.pages()) button(menu, 53, "next", Material.ARROW,
                    () -> catalog(player, new View(current.owner(), current.search(), page.number() + 1)));
            button(menu, 47, "back", Material.ARROW, personal ? () -> profile(player) : () -> home(player));
            if (!personal && settings.flag("search.enabled")) {
                button(menu, 48, "search", Material.SPYGLASS, () -> search(player, current));
                if (!current.search().term().isEmpty()) button(menu, 51, "clear-search", Material.MILK_BUCKET, () -> browse(player));
            }
            Object[] context = {"page", page.number() + 1, "pages", page.pages(), "query", current.search().term()};
            button(menu, 49, "page", Material.PAPER, null, context);
            button(menu, 50, "refresh", Material.CLOCK, () -> catalog(player, current));
            show(player, menu);
        });
    }

    private void search(Player player, View from) {
        if (!settings.flag("search.enabled")) {
            settings.send(player, "search-disabled");
            return;
        }
        prompt(player, "enter-search", input -> {
            String term = input.strip();
            if (!settings.flag("search.enabled")) {
                settings.send(player, "search-disabled");
                return;
            }
            if (term.codePointCount(0, term.length()) > settings.number("search.max-length", 1, 256)) {
                settings.send(player, "search-length");
                return;
            }
            Search filter = new Search(term, settings.flag("search.fields.name"), settings.flag("search.fields.material"),
                    settings.flag("search.fields.lore"), settings.flag("search.fields.seller"));
            catalog(player, new View(null, filter, 0));
        }, () -> catalog(player, from));
    }

    private void details(Player player, UUID item, View from) {
        load(player, store.listing(item), listing -> {
            boolean own = player.getUniqueId().equals(listing.sellerId());
            Menu menu = menu(own ? "manage" : "purchase", 27);
            menu.put(4, listingIcon(player, listing), null);
            if (own) {
                if (player.hasPermission("globalshop.sell")) {
                    button(menu, 11, "edit-price", Material.NAME_TAG,
                            () -> prompt(player, "enter-new-price", text -> market.reprice(player, listing, text),
                                    () -> details(player, item, from)));
                    button(menu, 15, "delist", Material.HOPPER, () -> {
                        player.closeInventory();
                        market.delist(player, listing);
                    });
                }
            } else {
                if (settings.flag("purchase.allow-all")) button(menu, 11, "buy-all", Material.CHEST,
                        () -> buy(player, listing, listing.quantity(), MarketService.BuyMode.ALL),
                        "quantity", listing.quantity(), "price", settings.money(Prices.amount(listing.unitPrice(), listing.quantity())));
                button(menu, 13, "buy-one", Material.GOLD_NUGGET,
                        () -> buy(player, listing, 1, MarketService.BuyMode.ONE), "price", settings.money(listing.unitPrice()));
                if (settings.flag("purchase.allow-custom")) button(menu, 15, "buy-custom", Material.WRITABLE_BOOK,
                        () -> prompt(player, "enter-quantity", text -> customQuantity(player, listing, text),
                                () -> details(player, item, from), "quantity",
                                Math.min(listing.quantity(), settings.number("purchase.max-quantity", 1, Settings.MAX_QUANTITY))));
            }
            button(menu, 22, "back", Material.ARROW, () -> catalog(player, from));
            show(player, menu);
        });
    }

    private void customQuantity(Player player, Listing listing, String text) {
        try {
            int quantity = Integer.parseInt(text);
            buy(player, listing, quantity, MarketService.BuyMode.CUSTOM);
        } catch (NumberFormatException exception) {
            settings.send(player, "invalid-quantity");
        }
    }

    private void buy(Player player, Listing listing, int quantity, MarketService.BuyMode mode) {
        player.closeInventory();
        market.buy(player, listing, quantity, mode);
    }

    private void stats(Player player) {
        UUID id = player.getUniqueId();
        int cacheSeconds = settings.number("statistics.cache-seconds", 0, 3600);
        boolean platform = settings.flag("statistics.show-platform");
        long now = System.currentTimeMillis();
        CachedStats cached = statCache.get(id);
        if (cacheSeconds > 0 && cached != null && cached.platform() == platform && now - cached.time() < cacheSeconds * 1000L) {
            showStats(player, cached.stats(), platform);
            return;
        }
        load(player, store.stats(id, platform), result -> {
            if (cacheSeconds > 0) statCache.put(id, new CachedStats(result, now, platform));
            showStats(player, result, platform);
        });
    }

    private void showStats(Player player, Stats stats, boolean platform) {
        List<Component> lore = new ArrayList<>(settings.loreLines("gui.stats-lines", "bought", stats.bought(), "sold", stats.sold(),
                "spent", settings.money(stats.spent()), "earned", settings.money(stats.earned()),
                "sold-total", settings.money(stats.saleGross()), "personal", settings.money(stats.spent() + stats.saleGross())));
        if (platform) lore.add(settings.lore("gui.platform-line", "platform", settings.money(stats.platform())));
        Menu menu = menu("stats", 27);
        menu.put(13, icon("stats", Material.PAPER, ShopText.label(settings.text("gui.labels.stats")), lore), null);
        button(menu, 22, "back", Material.ARROW, () -> profile(player));
        show(player, menu);
    }

    @SuppressWarnings("UnstableApiUsage")
    private ItemStack listingIcon(Player viewer, Listing listing) {
        try {
            ItemStack item = ItemStack.deserializeBytes(listing.itemData());
            ItemMeta meta = item.getItemMeta();
            if (meta == null) throw new IllegalStateException("Shop icon has no item metadata");
            List<Component> tooltip = item.computeTooltipLines(TooltipContext.create(), viewer);
            Component name = tooltip.isEmpty() ? item.displayName() : tooltip.getFirst();
            List<Component> lore = new ArrayList<>();
            for (int index = 1; index < tooltip.size(); index++) lore.add(ShopText.preview(tooltip.get(index)));
            lore.addAll(settings.loreLines("gui.listing-lines", "seller", listing.sellerName(),
                    "time", settings.dates().format(Instant.ofEpochMilli(listing.createdAt())),
                    "unit", settings.money(listing.unitPrice()), "quantity", listing.quantity(),
                    "total", settings.money(Prices.amount(listing.unitPrice(), listing.quantity()))));
            if (listing.quantity() > item.getMaxStackSize()) lore.add(settings.lore("gui.overstack-line", "quantity", listing.quantity()));
            meta.displayName(ShopText.preview(name));
            meta.lore(lore);
            item.setItemMeta(meta);
            // Show the recolored tooltip once on the menu copy, including vanilla item details.
            Set<DataComponentType> hidden = new HashSet<>(item.getDataTypes());
            hidden.removeAll(Set.of(DataComponentTypes.CUSTOM_NAME, DataComponentTypes.ITEM_NAME, DataComponentTypes.LORE,
                    DataComponentTypes.TOOLTIP_DISPLAY));
            item.setData(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hiddenComponents(hidden));
            item.setAmount(1);
            return item;
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "无法创建商品图标 " + listing.id(), error);
            return icon("empty", Material.BARRIER, ShopText.label(settings.text("messages.item-data")), List.of());
        }
    }

    private void prompt(Player player, String message, Consumer<String> input, Runnable cancel, Object... replacements) {
        player.closeInventory();
        Object ticket = ticket(player);
        UUID id = player.getUniqueId();
        Prompt prompt = new Prompt(ticket, input, cancel);
        prompts.put(id, prompt);
        settings.sendPrompt(player, message, replacements);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (prompts.remove(id, prompt)) {
                tickets.remove(id, ticket);
                settings.send(player, "input-timeout");
            }
        }, settings.number("gui.input-timeout-seconds", 5, 600) * 20L);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void chat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        Prompt prompt = prompts.remove(id);
        if (prompt == null) return;
        event.setCancelled(true);
        String value = PLAIN.serialize(event.originalMessage()).strip();
        main.next(() -> {
            if (!player.isOnline() || tickets.get(id) != prompt.ticket()) return;
            if (!player.hasPermission("globalshop.use")) {
                settings.send(player, "no-permission");
            } else if (ShopText.cancelsInput(value)) {
                settings.send(player, "input-cancelled");
                prompt.cancel().run();
            } else {
                prompt.input().accept(value);
            }
        });
    }

    private <T> void load(Player player, CompletableFuture<T> task, Consumer<T> view) {
        Object ticket = ticket(player);
        Inventory previous = player.getOpenInventory().getTopInventory();
        main.once(task, value -> {
            if (current(player, ticket, previous) && player.hasPermission("globalshop.use")) view.accept(value);
        }, error -> {
            if (current(player, ticket, previous)) main.failure(player, error);
        });
    }

    private boolean current(Player player, Object ticket, Inventory previous) {
        return player.isOnline() && tickets.get(player.getUniqueId()) == ticket
                && Objects.equals(previous, player.getOpenInventory().getTopInventory());
    }

    private Object ticket(Player player) {
        Object ticket = new Object();
        UUID id = player.getUniqueId();
        prompts.remove(id);
        tickets.put(id, ticket);
        return ticket;
    }

    private void show(Player player, Menu menu) {
        ticket(player);
        player.openInventory(menu.getInventory());
    }

    private Menu menu(String title, int slots) {
        return new Menu(ShopText.title(settings.text("gui.titles." + title)), slots);
    }

    private void button(Menu menu, int slot, String key, Material fallback, Runnable action, Object... replacements) {
        menu.put(slot, icon(key, fallback, ShopText.label(settings.text("gui.labels." + key), replacements),
                settings.loreLines("gui.button-lore." + key, replacements)), action);
    }

    private ItemStack icon(String key, Material fallback, Component name, List<Component> lore) {
        ItemStack stack = new ItemStack(settings.button(key, fallback));
        stack.editMeta(meta -> {
            meta.displayName(name);
            meta.lore(lore);
        });
        return stack;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder(false) instanceof Menu menu)) {
            if (market.locked(player)) event.setCancelled(true);
            return;
        }
        event.setCancelled(true);
        if (event.getRawSlot() < 0 || event.getRawSlot() >= top.getSize()
                || event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT) return;
        Runnable action = menu.actions.get(event.getRawSlot());
        if (action == null) return;
        main.next(() -> {
            if (!player.isOnline() || player.getOpenInventory().getTopInventory().getHolder(false) != menu) return;
            if (!player.hasPermission("globalshop.use")) settings.send(player, "no-permission");
            else if (market.locked(player)) settings.send(player, "shop-busy");
            else action.run();
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof Menu
                || event.getWhoClicked() instanceof Player player && market.locked(player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void join(PlayerJoinEvent event) {
        if (plugin.ready()) market.join(event.getPlayer());
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        prompts.remove(id);
        tickets.remove(id);
        statCache.remove(id);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && market.locked(player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void held(PlayerItemHeldEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interact(PlayerInteractEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interactEntity(PlayerInteractEntityEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void editBook(PlayerEditBookEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(PlayerItemDamageEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mend(PlayerItemMendEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        if (market.locked(event.getPlayer())) event.setCancelled(true);
    }

    private static final class Menu implements InventoryHolder {
        private final Inventory inventory;
        private final Map<Integer, Runnable> actions = new HashMap<>();

        Menu(Component title, int slots) {
            inventory = Bukkit.createInventory(this, slots, title);
        }

        Menu(Component title, InventoryType type) {
            inventory = Bukkit.createInventory(this, type, title);
        }

        void put(int slot, ItemStack item, Runnable action) {
            inventory.setItem(slot, item);
            if (action != null) actions.put(slot, action);
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
