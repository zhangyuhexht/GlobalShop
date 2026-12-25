package io.github.zhangyuhexht.globalshop;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.function.Supplier;

final class Money {
    enum Status { SUCCESS, FAILURE, UNKNOWN }
    record Result(Status status, String detail) {}

    interface Account {
        int digits();
        boolean has(OfflinePlayer player, double amount);
        Result withdraw(OfflinePlayer player, double amount);
        Result deposit(OfflinePlayer player, double amount);
    }

    private Money() {}

    static Account account(Settings settings) {
        if (!settings.flag("economy.vault-enabled") || !Bukkit.getPluginManager().isPluginEnabled("Vault")) return null;
        return VaultAdapter.find();
    }

    private record VaultAdapter(Economy provider) implements Account {
        static Account find() {
            RegisteredServiceProvider<Economy> registration = Bukkit.getServicesManager().getRegistration(Economy.class);
            return registration == null || !registration.getProvider().isEnabled() ? null : new VaultAdapter(registration.getProvider());
        }

        @Override
        public int digits() {
            return provider.fractionalDigits();
        }

        @Override
        public boolean has(OfflinePlayer player, double amount) {
            return provider.has(player, amount);
        }

        @Override
        public Result withdraw(OfflinePlayer player, double amount) {
            return change(() -> provider.withdrawPlayer(player, amount), amount);
        }

        @Override
        public Result deposit(OfflinePlayer player, double amount) {
            return change(() -> provider.depositPlayer(player, amount), amount);
        }

        private Result change(Supplier<EconomyResponse> call, double expected) {
            try {
                EconomyResponse response = call.get();
                if (response == null || response.type == null) return new Result(Status.UNKNOWN, "Vault returned no result");
                if (response.transactionSuccess()) {
                    if (Double.compare(response.amount, expected) == 0) return new Result(Status.SUCCESS, "");
                    return new Result(Status.UNKNOWN, "Vault reported amount " + response.amount + "; expected " + expected);
                }
                if (response.amount != 0) {
                    return new Result(Status.UNKNOWN, "Vault reported a failed change with amount " + response.amount);
                }
                return new Result(Status.FAILURE, String.valueOf(response.errorMessage));
            } catch (RuntimeException | LinkageError exception) {
                return new Result(Status.UNKNOWN, exception.toString());
            }
        }
    }
}
