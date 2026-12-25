package io.github.zhangyuhexht.globalshop;

import java.util.List;
import java.util.UUID;

final class MarketData {
    private MarketData() {}

    enum Kind { SELL, BUY, DELIST }
    enum Phase { READY, PREPARED, DEBITING, FUNDED, ITEM_REVIEW, DONE, ABORTED }
    enum PayoutKind { SELLER, REFUND }
    enum PayoutStatus { READY, SENDING, PAID, REVIEW }

    record Listing(UUID id, UUID sellerId, String sellerName, byte[] itemData, String material,
                   String searchName, String searchLore, int quantity, double unitPrice, long createdAt) {}

    record Operation(UUID id, UUID itemId, UUID actorId, String actorName, Kind kind, Phase phase,
                     int quantity, double unitPrice, double total, double fee, double proceeds,
                     long createdAt, String detail, Listing item) {}

    record Payout(UUID id, UUID playerId, String playerName, double amount, PayoutKind kind,
                  PayoutStatus status, int attempts, long updatedAt, String detail) {}

    record Search(String term, boolean name, boolean material, boolean lore, boolean seller) {
        static final Search EMPTY = new Search("", true, true, true, true);
    }

    record Page(List<Listing> items, int number, int pages) {}

    record Stats(long bought, long sold, double spent, double earned, double saleGross, double platform) {}

    record Totals(long listings, long transactions, double turnover, double fees, long pending) {}

    record Audit(List<Operation> operations, List<Payout> payouts) {}

    static final class Rejected extends RuntimeException {
        private final String key;

        Rejected(String key) {
            super(key);
            this.key = key;
        }

        String key() {
            return key;
        }
    }
}
