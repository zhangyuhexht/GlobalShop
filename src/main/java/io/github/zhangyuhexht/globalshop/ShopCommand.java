package io.github.zhangyuhexht.globalshop;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.command.defaults.BukkitCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class ShopCommand extends BukkitCommand implements Listener, PluginIdentifiableCommand {
    private static final String NAMESPACE = "globalshop";
    private final GlobalShop plugin;
    private final Settings settings;
    private final MainThread main;
    private final MarketStore store;
    private final MarketService market;
    private final ShopGui gui;
    private String warnedOwner;

    ShopCommand(GlobalShop plugin, Settings settings, MainThread main, MarketStore store, MarketService market, ShopGui gui) {
        super(label(settings));
        this.plugin = plugin;
        this.settings = settings;
        this.main = main;
        this.store = store;
        this.market = market;
        this.gui = gui;
        setDescription("打开全球商店");
        setUsage("/" + getName() + " [browse|sell|me|help]");
        setPermission("globalshop.use");
        setAliases(settings.strings("command.aliases").stream().map(ShopCommand::normalize)
                .filter(alias -> valid(alias) && !alias.equals(getName())).distinct().toList());
    }

    void install() {
        CommandMap map = Bukkit.getCommandMap();
        Command incumbent = map.getCommand(getName());
        setAliases(getAliases().stream().filter(alias -> map.getCommand(alias) == null).toList());
        map.register(getName(), NAMESPACE, this);
        if (incumbent != null && map.getCommand(getName()) == this) {
            map.getKnownCommands().put(getName(), incumbent);
        }
        checkConflict();
    }

    void uninstall() {
        CommandMap map = Bukkit.getCommandMap();
        map.getKnownCommands().values().removeIf(command -> command == this);
        unregister(map);
    }

    @EventHandler
    public void serverLoad(ServerLoadEvent event) {
        checkConflict();
    }

    private void checkConflict() {
        if (!settings.flag("command.check-conflicts")) return;
        Command found = Bukkit.getCommandMap().getCommand(getName());
        if (found == this) return;
        String owner = found instanceof PluginIdentifiableCommand foreign ? foreign.getPlugin().getName()
                : found == null ? "未注册" : found.getClass().getSimpleName();
        if (owner.equals(warnedOwner)) return;
        warnedOwner = owner;
        plugin.getLogger().warning("指令 /" + getName() + " 冲突，当前归属 " + owner + "。可使用 /" + NAMESPACE + ':'
                + getName() + "，或修改 config.yml 的 command.main 后重启服务器。");
    }

    @Override
    public boolean execute(CommandSender sender, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("admin")) {
            if (!sender.hasPermission("globalshop.admin")) settings.send(sender, "no-permission");
            else if (!plugin.ready()) settings.send(sender, "starting");
            else admin(sender, args);
            return true;
        }
        if (!(sender instanceof Player player)) settings.send(sender, "players-only");
        else if (!sender.hasPermission("globalshop.use")) settings.send(sender, "no-permission");
        else if (!plugin.ready()) settings.send(sender, "starting");
        else if (market.locked(player)) settings.send(sender, "shop-busy");
        else if (args.length == 0) gui.home(player);
        else if (args.length > 1) gui.help(player);
        else switch (normalize(args[0])) {
            case "browse" -> gui.browse(player);
            case "sell" -> gui.sell(player);
            case "me" -> gui.profile(player);
            default -> gui.help(player);
        }
        return true;
    }

    private void admin(CommandSender sender, String[] args) {
        if (args.length == 2) {
            switch (normalize(args[1])) {
                case "reload" -> {
                    plugin.reloadConfig();
                    settings.replace(plugin.getConfig());
                    plugin.checkRollbackSetting(settings);
                    settings.send(sender, "reloaded");
                }
                case "stats" -> main.once(store.totals(), stats -> settings.send(sender, "admin-stats",
                        "listings", stats.listings(), "transactions", stats.transactions(), "turnover", settings.money(stats.turnover()),
                        "fees", settings.money(stats.fees()), "pending", stats.pending()), error -> main.failure(sender, error));
                case "status" -> main.once(store.audit(), audit -> {
                    settings.send(sender, "admin-status");
                    audit.operations().forEach(op -> settings.send(sender, "admin-operation", "id", op.id(), "kind", op.kind(),
                            "state", op.phase(), "player", op.actorId(), "amount", settings.money(op.total()), "detail", op.detail()));
                    audit.payouts().forEach(payout -> settings.send(sender, "admin-payout", "id", payout.id(), "kind", payout.kind(),
                            "state", payout.status(), "player", payout.playerId(), "amount", settings.money(payout.amount()),
                            "detail", payout.detail()));
                }, error -> main.failure(sender, error));
                default -> adminHelp(sender);
            }
        } else if (args.length == 4) {
            UUID id;
            try {
                id = UUID.fromString(args[2]);
            } catch (IllegalArgumentException error) {
                settings.send(sender, "invalid-id");
                return;
            }
            String action = normalize(args[3]);
            switch (normalize(args[1])) {
                case "debit" -> {
                    if (action.equals("charged") || action.equals("uncharged")) market.reviewDebit(sender, id, action.equals("charged"));
                    else adminHelp(sender);
                }
                case "payout" -> {
                    if (List.of("attempt", "retry", "paid").contains(action)) market.reviewPayout(sender, id, action);
                    else adminHelp(sender);
                }
                case "inventory" -> {
                    if (action.equals("applied") || action.equals("restored")) market.reviewInventory(sender, id, action.equals("applied"));
                    else adminHelp(sender);
                }
                default -> adminHelp(sender);
            }
        } else {
            adminHelp(sender);
        }
    }

    private void adminHelp(CommandSender sender) {
        settings.sendHelp(sender, "admin-help", getName());
    }

    @Override
    public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
        if (args.length == 1) {
            List<String> options = new ArrayList<>();
            if (sender instanceof Player && sender.hasPermission("globalshop.use")) {
                options.addAll(List.of("browse", "me", "help"));
                if (sender.hasPermission("globalshop.sell")) options.add("sell");
            }
            if (sender.hasPermission("globalshop.admin")) options.add("admin");
            return complete(options, args[0]);
        }
        if (args.length > 1 && args[0].equalsIgnoreCase("admin") && sender.hasPermission("globalshop.admin")) {
            if (args.length == 2) return complete(List.of("reload", "stats", "status", "debit", "inventory", "payout"), args[1]);
            if (args.length == 4) {
                return switch (normalize(args[1])) {
                    case "debit" -> complete(List.of("charged", "uncharged"), args[3]);
                    case "inventory" -> complete(List.of("applied", "restored"), args[3]);
                    case "payout" -> complete(List.of("attempt", "retry", "paid"), args[3]);
                    default -> List.of();
                };
            }
        }
        return List.of();
    }

    @Override
    public GlobalShop getPlugin() {
        return plugin;
    }

    private static List<String> complete(List<String> labels, String input) {
        String prefix = normalize(input);
        return labels.stream().filter(label -> label.startsWith(prefix)).toList();
    }

    private static String label(Settings settings) {
        String name = normalize(settings.text("command.main"));
        return valid(name) ? name : "gs";
    }

    private static boolean valid(String name) {
        return name.matches("[a-z0-9][a-z0-9_-]{0,31}") && !name.equals("shop");
    }

    private static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }
}
