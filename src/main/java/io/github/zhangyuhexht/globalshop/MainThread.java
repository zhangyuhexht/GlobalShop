package io.github.zhangyuhexht.globalshop;

import org.bukkit.Bukkit;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;

import static io.github.zhangyuhexht.globalshop.MarketData.Rejected;

final class MainThread {
    private final JavaPlugin plugin;
    private final Settings settings;

    MainThread(JavaPlugin plugin, Settings settings) {
        this.plugin = plugin;
        this.settings = settings;
    }

    void next(Runnable action) {
        try {
            if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, action);
        } catch (IllegalPluginAccessException stopped) {
            // The database journal remains available to the next server instance.
        }
    }

    <T> void once(CompletableFuture<T> task, Consumer<T> success, Consumer<Throwable> failure) {
        task.whenComplete((value, error) -> next(() -> {
            if (error == null) success.accept(value);
            else failure.accept(error instanceof CompletionException && error.getCause() != null ? error.getCause() : error);
        }));
    }

    <T> void durable(Supplier<CompletableFuture<T>> task, Consumer<T> success, Consumer<Rejected> rejected,
                     UUID actor, String context) {
        retry(task, success, rejected, actor, context, 20);
    }

    private <T> void retry(Supplier<CompletableFuture<T>> task, Consumer<T> success, Consumer<Rejected> rejected,
                           UUID actor, String context, int delay) {
        once(task.get(), success, error -> {
            if (error instanceof Rejected refusal) {
                rejected.accept(refusal);
                return;
            }
            if (delay < 600) {
                plugin.getLogger().log(Level.WARNING, "数据库操作将在后台重试 " + context, error);
            } else {
                plugin.getLogger().warning("数据库操作将在后台重试 " + context + " " + error);
            }
            if (actor != null && delay == 20) settings.send(Bukkit.getPlayer(actor), "database-retry");
            Bukkit.getScheduler().runTaskLater(plugin,
                    () -> retry(task, success, rejected, actor, context, Math.min(600, delay * 2)), delay);
        });
    }

    void failure(org.bukkit.command.CommandSender sender, Throwable error) {
        if (error instanceof Rejected refusal) {
            settings.send(sender, refusal.key());
        } else {
            plugin.getLogger().log(Level.WARNING, "数据库操作失败", error);
            settings.send(sender, "database-error");
        }
    }
}
