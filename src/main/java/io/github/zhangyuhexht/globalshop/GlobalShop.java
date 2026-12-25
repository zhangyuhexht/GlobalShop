package io.github.zhangyuhexht.globalshop;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

public final class GlobalShop extends JavaPlugin {
    private MarketStore store;
    private ShopCommand command;
    private boolean ready;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Settings settings = new Settings(getConfig());
        checkRollbackSetting(settings);
        try {
            store = new MarketStore(settings.database(getDataFolder().toPath()));
        } catch (IllegalArgumentException error) {
            getLogger().log(Level.SEVERE, "数据库配置无效", error);
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        MainThread main = new MainThread(this, settings);
        MarketService market = new MarketService(this, settings, main, store);
        ShopGui gui = new ShopGui(this, settings, main, store, market);
        command = new ShopCommand(this, settings, main, store, market, gui);
        command.install();
        Bukkit.getPluginManager().registerEvents(gui, this);
        Bukkit.getPluginManager().registerEvents(command, this);
        main.once(store.initialize(), ignored -> {
            ready = true;
            Bukkit.getOnlinePlayers().forEach(market::join);
            if (settings.flag("economy.vault-enabled")) {
                try {
                    if (market.account(false) == null) getLogger().warning("未找到 Vault Economy 服务，购买会在经济服务就绪后开放。");
                } catch (MarketData.Rejected unavailable) {
                    getLogger().warning("Vault Economy 服务暂不可用。");
                }
            }
            getLogger().info("全球商店数据库已就绪，主指令 /" + commandName());
        }, error -> {
            getLogger().log(Level.SEVERE, "全球商店数据库初始化失败", error);
            Bukkit.getPluginManager().disablePlugin(this);
        });
    }

    @Override
    public void onDisable() {
        ready = false;
        if (command != null) command.uninstall();
        if (store != null) store.close();
    }

    boolean ready() {
        return ready;
    }

    String commandName() {
        return command == null ? "gs" : command.getName();
    }

    void checkRollbackSetting(Settings settings) {
        if (!settings.flag("overstack.rollback-on-delivery-failure")) {
            getLogger().warning("overstack.rollback-on-delivery-failure 必须启用以保护交易，当前按 true 执行。");
        }
    }
}
