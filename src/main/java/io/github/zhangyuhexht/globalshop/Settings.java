package io.github.zhangyuhexht.globalshop;

import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

final class Settings {
    static final int MAX_QUANTITY = 1_000_000;
    private FileConfiguration config;
    private Set<String> blacklist;
    private DateTimeFormatter dates;

    Settings(FileConfiguration config) {
        replace(config);
    }

    void replace(FileConfiguration next) {
        config = next;
        blacklist = strings("listing.blacklist").stream().map(value -> value.strip().toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        try {
            dates = DateTimeFormatter.ofPattern(text("gui.date-format"), Locale.SIMPLIFIED_CHINESE).withZone(ZoneId.systemDefault());
        } catch (IllegalArgumentException exception) {
            dates = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
        }
    }

    MarketStore.Options database(Path dataFolder) {
        String prefix = text("database.table-prefix");
        if (!prefix.matches("[A-Za-z0-9_]{0,30}") || !prefix.isEmpty() && Character.isDigit(prefix.charAt(0))) {
            throw new IllegalArgumentException("database.table-prefix 必须以字母或下划线开头，最多 30 位");
        }
        String database = text("database.mysql.database");
        if (flag("database.mysql.enabled") && !database.matches("[A-Za-z0-9_]{1,64}")) {
            throw new IllegalArgumentException("database.mysql.database 只能使用字母、数字和下划线");
        }
        return new MarketStore.Options(dataFolder.resolve(text("database.sqlite-file")).toAbsolutePath().normalize(),
                flag("database.mysql.enabled"), text("database.mysql.host"), number("database.mysql.port", 1, 65_535),
                database, text("database.mysql.username"), text("database.mysql.password"), text("database.mysql.ssl-mode"),
                number("database.connection-timeout-ms", 500, 60_000), prefix);
    }

    Prices.Rules rules(int digits) {
        double fee = flag("economy.fee.enabled") ? config.getDouble("economy.fee.percent") : 0;
        fee = Double.isFinite(fee) ? Math.clamp(fee, 0, 100) : 0;
        return new Prices.Rules(positive("economy.max-unit-price", 1e9), positive("economy.max-total-price", 1e12),
                fee, number("purchase.max-quantity", 1, MAX_QUANTITY), digits < 0 ? -1 : Math.min(digits, 15));
    }

    DateTimeFormatter dates() {
        return dates;
    }

    boolean blacklisted(Material material) {
        return blacklist.contains(material.name().toLowerCase(Locale.ROOT)) || blacklist.contains(material.getKey().toString());
    }

    boolean flag(String key) {
        return config.getBoolean(key);
    }

    int number(String key, int minimum, int maximum) {
        return Math.clamp(config.getInt(key), minimum, maximum);
    }

    String text(String key) {
        return config.getString(key, "");
    }

    List<String> strings(String key) {
        return config.getStringList(key);
    }

    Material button(String key, Material fallback) {
        Material material = Material.matchMaterial(text("gui.materials." + key));
        return material == null || !material.isItem() || material.isAir() ? fallback : material;
    }

    String money(double value) {
        return money(Double.isFinite(value) ? BigDecimal.valueOf(value) : null);
    }

    String money(BigDecimal value) {
        return text("economy.currency-symbol") + (value == null ? "∞" : value.stripTrailingZeros().toPlainString());
    }

    void send(CommandSender sender, String key, Object... replacements) {
        if (sender != null) {
            String message = text("messages." + key);
            if (!message.isEmpty()) sender.sendMessage(ShopText.message(message, replacements));
        }
    }

    void sendHelp(CommandSender sender, String key, String command) {
        strings("messages." + key).forEach(line -> sender.sendMessage(ShopText.message(line, "command", command)));
    }

    void sendPrompt(CommandSender sender, String key, Object... replacements) {
        String message = text("messages." + key);
        if (!message.isEmpty()) sender.sendMessage(ShopText.prompt(message, replacements));
    }

    Component lore(String key, Object... replacements) {
        return ShopText.lore(text(key), replacements);
    }

    List<Component> loreLines(String key, Object... replacements) {
        return strings(key).stream().map(line -> ShopText.lore(line, replacements)).toList();
    }

    private double positive(String key, double fallback) {
        double value = config.getDouble(key);
        return Double.isFinite(value) && value > 0 ? value : fallback;
    }
}
