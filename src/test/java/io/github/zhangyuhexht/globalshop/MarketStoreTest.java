package io.github.zhangyuhexht.globalshop;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.github.zhangyuhexht.globalshop.MarketData.*;
import static org.junit.jupiter.api.Assertions.*;

class MarketStoreTest {
    @TempDir Path directory;
    private MarketStore.Options options;
    private final UUID seller = UUID.randomUUID();
    private final UUID buyer = UUID.randomUUID();
    private final Prices.Rules rules = new Prices.Rules(1000, 100000, 2.5, 9999, 2);

    @BeforeEach
    void database() {
        options = new MarketStore.Options(directory.resolve("test.db"), false, "", 3306, "", "", "", "", 1000, "");
    }

    @Test
    void purchaseReservesTheWholeBatchAndIsIdempotentAcrossRestart() throws Exception {
        Listing listing = listing(99);
        UUID purchase = UUID.randomUUID();
        try (MarketStore store = open()) {
            await(store.prepareSale(listing));
            assertTrue(await(store.browse(null, Search.EMPTY, 0, 45)).items().isEmpty());
            await(store.finish(listing.id(), false));
            assertEquals(99, await(store.listing(listing.id())).quantity());
            CompletableFuture<Operation> first = store.prepareTake(purchase, Kind.BUY, buyer, "Buyer", listing.id(), 99, 2, rules);
            CompletableFuture<Operation> second = store.prepareTake(UUID.randomUUID(), Kind.BUY, UUID.randomUUID(), "Second",
                    listing.id(), 99, 2, rules);
            assertEquals(99, await(first).quantity());
            assertEquals("shop-busy", assertInstanceOf(Rejected.class,
                    assertThrows(ExecutionException.class, () -> await(second)).getCause()).key());
            await(store.advance(purchase, Phase.PREPARED, Phase.DEBITING));
            await(store.advance(purchase, Phase.DEBITING, Phase.FUNDED));
            await(store.finish(purchase, false));
            await(store.finish(purchase, false));
            assertTrue(await(store.browse(null, Search.EMPTY, 0, 45)).items().isEmpty());
        }
        try (MarketStore store = open()) {
            assertEquals(99, await(store.stats(buyer, true)).bought());
            assertEquals(198, await(store.stats(buyer, true)).platform());
            Stats stats = await(store.stats(seller, true));
            assertEquals(99, stats.sold());
            assertEquals(193.05, stats.earned());
            assertEquals(198, stats.saleGross());
            assertEquals(1, await(store.totals()).transactions());
            UUID token = UUID.randomUUID();
            assertEquals(193.05, await(store.claimPayout(purchase, token)).amount());
            assertNull(await(store.claimPayout(purchase, UUID.randomUUID())));
            await(store.resolvePayout(purchase, token, PayoutStatus.READY, "offline"));
        }
        try (MarketStore store = open()) {
            assertEquals(java.util.List.of(purchase), await(store.readyPayouts(seller)));
            UUID token = UUID.randomUUID();
            assertEquals(2, await(store.claimPayout(purchase, token)).attempts());
            await(store.resolvePayout(purchase, token, PayoutStatus.PAID, ""));
            assertTrue(await(store.readyPayouts(seller)).isEmpty());
        }
    }

    @Test
    void failedInsertRollsBackStockAndCreatesOneBuyerRefund() throws Exception {
        Listing listing = listing(99);
        UUID purchase = UUID.randomUUID();
        try (MarketStore store = open()) {
            await(store.prepareSale(listing));
            await(store.finish(listing.id(), false));
            await(store.prepareTake(purchase, Kind.BUY, buyer, "Buyer", listing.id(), 35, 2, rules));
            await(store.advance(purchase, Phase.PREPARED, Phase.DEBITING));
            await(store.advance(purchase, Phase.DEBITING, Phase.FUNDED));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + options.sqlite());
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER reject_transaction BEFORE INSERT ON transactions "
                        + "BEGIN SELECT RAISE(ABORT, 'test failure'); END");
            }
            assertThrows(ExecutionException.class, () -> await(store.finish(purchase, false)));
            assertEquals(99, await(store.listing(listing.id())).quantity());
            assertEquals(Phase.FUNDED, await(store.operation(purchase)).phase());
            await(store.abort(purchase, null, false, "rolled back"));
            await(store.abort(purchase, null, false, "retry"));
            assertEquals(1, await(store.totals()).pending());
            Payout refund = await(store.claimPayout(purchase, UUID.randomUUID()));
            assertEquals(PayoutKind.REFUND, refund.kind());
            assertEquals(buyer, refund.playerId());
            assertEquals(70, refund.amount());
        }
        try (MarketStore store = open()) {
            assertEquals(PayoutStatus.REVIEW, await(store.audit()).payouts().getFirst().status());
            assertNull(await(store.claimPayout(purchase, UUID.randomUUID())));
        }
    }

    @Test
    void searchFilterMatchesTextAndTreatsSqlWildcardsLiterally() throws Exception {
        try (MarketStore store = open()) {
            Listing listing = listing(99);
            await(store.prepareSale(listing));
            await(store.finish(listing.id(), false));
            assertEquals(1, await(store.browse(null, new Search("Totem_of_Undying", false, true, false, false), 0, 45)).items().size());
            assertEquals(1, await(store.browse(null, new Search("藏品", false, false, true, false), 0, 45)).items().size());
            assertEquals(1, await(store.browse(null, new Search("qa_seller", false, false, false, true), 0, 45)).items().size());
            assertTrue(await(store.browse(null, new Search("%", true, false, false, false), 0, 45)).items().isEmpty());
        }
    }

    private MarketStore open() throws Exception {
        MarketStore store = new MarketStore(options);
        await(store.initialize());
        return store;
    }

    private Listing listing(int amount) {
        return new Listing(UUID.randomUUID(), seller, "QA_Seller", new byte[]{1, 2}, "minecraft:totem_of_undying",
                "商品", "特别藏品", amount, 2, System.currentTimeMillis());
    }

    private static <T> T await(CompletableFuture<T> task) throws Exception {
        return task.get(5, TimeUnit.SECONDS);
    }
}
