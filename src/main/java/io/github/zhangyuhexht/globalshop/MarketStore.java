package io.github.zhangyuhexht.globalshop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import static io.github.zhangyuhexht.globalshop.MarketData.*;

final class MarketStore implements AutoCloseable {
    record Options(Path sqlite, boolean mysql, String host, int port, String database, String user,
                   String password, String sslMode, int timeout, String prefix) {}

    @FunctionalInterface
    interface Query<T> {
        T run(Connection connection) throws Exception;
    }

    private final Options options;
    private final String items;
    private final String transactions;
    private final String payouts;
    private final String operations;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "GlobalShop-Database");
        thread.setDaemon(true);
        return thread;
    });

    MarketStore(Options options) {
        this.options = options;
        items = options.prefix() + "shop_items";
        transactions = options.prefix() + "transactions";
        payouts = options.prefix() + "pending_payout";
        operations = options.prefix() + "shop_operations";
    }

    CompletableFuture<Void> initialize() {
        return submit(connection -> {
            String blob = options.mysql() ? "LONGBLOB" : "BLOB";
            String engine = options.mysql() ? " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4" : "";
            String itemIndexes = options.mysql() ? ", INDEX visible (status, created_at), INDEX seller (seller_id, status, created_at)" : "";
            String txIndexes = options.mysql() ? ", INDEX buyer (buyer_id), INDEX seller (seller_id)" : "";
            String payoutIndex = options.mysql() ? ", INDEX recipient (player_id, status, created_at)" : "";
            try (Statement statement = connection.createStatement()) {
                if (!options.mysql()) {
                    statement.execute("PRAGMA journal_mode=WAL");
                }
                statement.execute("CREATE TABLE IF NOT EXISTS " + items + " ("
                        + "id VARCHAR(36) PRIMARY KEY, seller_id VARCHAR(36) NOT NULL, seller_name VARCHAR(64) NOT NULL, "
                        + "item_data " + blob + " NOT NULL, material VARCHAR(128) NOT NULL, search_name TEXT NOT NULL, "
                        + "search_lore TEXT NOT NULL, quantity INT NOT NULL CHECK(quantity >= 0), "
                        + "unit_price DOUBLE NOT NULL CHECK(unit_price > 0), created_at BIGINT NOT NULL, "
                        + "status VARCHAR(12) NOT NULL" + itemIndexes + ")" + engine);
                statement.execute("CREATE TABLE IF NOT EXISTS " + transactions + " ("
                        + "id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, material VARCHAR(128) NOT NULL, "
                        + "buyer_id VARCHAR(36) NOT NULL, buyer_name VARCHAR(64) NOT NULL, "
                        + "seller_id VARCHAR(36) NOT NULL, seller_name VARCHAR(64) NOT NULL, "
                        + "quantity INT NOT NULL CHECK(quantity > 0), unit_price DOUBLE NOT NULL, total DOUBLE NOT NULL, "
                        + "fee DOUBLE NOT NULL, proceeds DOUBLE NOT NULL, created_at BIGINT NOT NULL" + txIndexes + ")" + engine);
                statement.execute("CREATE TABLE IF NOT EXISTS " + payouts + " ("
                        + "id VARCHAR(36) PRIMARY KEY, player_id VARCHAR(36) NOT NULL, player_name VARCHAR(64) NOT NULL, "
                        + "amount DOUBLE NOT NULL CHECK(amount > 0), kind VARCHAR(12) NOT NULL, status VARCHAR(12) NOT NULL, "
                        + "claim_token VARCHAR(36), attempts INT NOT NULL, created_at BIGINT NOT NULL, "
                        + "updated_at BIGINT NOT NULL, detail VARCHAR(1000) NOT NULL" + payoutIndex + ")" + engine);
                statement.execute("CREATE TABLE IF NOT EXISTS " + operations + " ("
                        + "id VARCHAR(36) PRIMARY KEY, item_id VARCHAR(36) NOT NULL, actor_id VARCHAR(36) NOT NULL, "
                        + "actor_name VARCHAR(64) NOT NULL, active_item VARCHAR(36) UNIQUE, active_actor VARCHAR(36) UNIQUE, "
                        + "kind VARCHAR(12) NOT NULL, phase VARCHAR(12) NOT NULL, quantity INT NOT NULL CHECK(quantity > 0), "
                        + "unit_price DOUBLE NOT NULL, total DOUBLE NOT NULL, fee DOUBLE NOT NULL, proceeds DOUBLE NOT NULL, "
                        + "created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, detail VARCHAR(1000) NOT NULL, "
                        + "item_data " + blob + ", material VARCHAR(128), search_name TEXT, search_lore TEXT)" + engine);
                if (!options.mysql()) {
                    statement.execute("CREATE INDEX IF NOT EXISTS " + items + "_visible ON " + items + " (status, created_at)");
                    statement.execute("CREATE INDEX IF NOT EXISTS " + items + "_seller ON " + items + " (seller_id, status, created_at)");
                    statement.execute("CREATE INDEX IF NOT EXISTS " + transactions + "_buyer ON " + transactions + " (buyer_id)");
                    statement.execute("CREATE INDEX IF NOT EXISTS " + transactions + "_seller ON " + transactions + " (seller_id)");
                    statement.execute("CREATE INDEX IF NOT EXISTS " + payouts + "_recipient ON " + payouts + " (player_id, status, created_at)");
                }
            }
            update(connection, "UPDATE " + payouts + " SET status='REVIEW',updated_at=?,detail=? WHERE status='SENDING'",
                    now(), "Server stopped during a Vault deposit. Verify the economy ledger before retrying.");
            return null;
        });
    }

    CompletableFuture<Page> browse(UUID owner, Search search, int requestedPage, int pageSize) {
        return submit(connection -> {
            List<Object> parameters = new ArrayList<>();
            StringBuilder where = new StringBuilder(" WHERE i.status='ACTIVE' AND NOT EXISTS (SELECT 1 FROM ")
                    .append(operations).append(" o WHERE o.active_item=i.id)");
            if (owner != null) {
                where.append(" AND i.seller_id=?");
                parameters.add(owner);
            }
            if (!search.term().isEmpty()) {
                List<String> fields = new ArrayList<>();
                if (search.name()) fields.add("i.search_name");
                if (search.material()) fields.add("REPLACE(i.material,'_',' ')");
                if (search.lore()) fields.add("i.search_lore");
                if (search.seller()) fields.add("LOWER(i.seller_name)");
                if (fields.isEmpty()) return new Page(List.of(), 0, 1);
                String escaped = search.term().toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_");
                String material = escaped.replace("!_", " ");
                where.append(" AND (");
                for (String field : fields) {
                    if (!field.equals(fields.getFirst())) where.append(" OR ");
                    where.append(field).append(" LIKE ? ESCAPE '!'");
                    parameters.add("%" + (field.equals("REPLACE(i.material,'_',' ')") ? material : escaped) + "%");
                }
                where.append(')');
            }
            long count = scalar(connection, "SELECT COUNT(*) FROM " + items + " i" + where, parameters.toArray());
            int pages = (int) Math.min(Integer.MAX_VALUE, Math.max(1, count / pageSize + (count % pageSize == 0 ? 0 : 1)));
            int page = Math.clamp(requestedPage, 0, pages - 1);
            parameters.add(pageSize);
            parameters.add((long) page * pageSize);
            String sql = "SELECT i.* FROM " + items + " i" + where + " ORDER BY i.created_at DESC,i.id DESC LIMIT ? OFFSET ?";
            List<Listing> result = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, sql, parameters.toArray()); ResultSet rows = query.executeQuery()) {
                while (rows.next()) result.add(readListing(rows));
            }
            return new Page(List.copyOf(result), page, pages);
        });
    }

    CompletableFuture<Listing> listing(UUID id) {
        return submit(connection -> requireListing(connection, id, false));
    }

    CompletableFuture<Operation> prepareSale(Listing draft) {
        return transaction(connection -> {
            Operation existing = findOperation(connection, "id", draft.id(), true);
            if (existing != null) return existing;
            requireFree(connection, "active_actor", draft.sellerId());
            insertOperation(connection, draft.id(), draft.id(), draft.sellerId(), draft.sellerName(), Kind.SELL,
                    Phase.READY, draft.quantity(), draft.unitPrice(), new Prices.Quote(0, 0, 0), draft);
            return findOperation(connection, "id", draft.id(), false);
        });
    }

    CompletableFuture<Operation> prepareTake(UUID id, Kind kind, UUID actor, String name, UUID itemId,
                                             int requested, double shownPrice, Prices.Rules rules) {
        return transaction(connection -> {
            Operation existing = findOperation(connection, "id", id, true);
            if (existing != null) return existing;
            Listing item = requireListing(connection, itemId, true);
            requireFree(connection, "active_actor", actor);
            requireFree(connection, "active_item", itemId);
            boolean delisting = kind == Kind.DELIST;
            if (delisting && !actor.equals(item.sellerId())) throw new Rejected("not-owner");
            if (!delisting && actor.equals(item.sellerId())) throw new Rejected("own-listing");
            if (!delisting && Double.compare(item.unitPrice(), shownPrice) != 0) throw new Rejected("price-changed");
            int quantity = delisting ? item.quantity() : requested;
            if (!delisting && (quantity < 1 || quantity > rules.maxQuantity())) throw new Rejected("invalid-quantity");
            if (quantity > item.quantity()) throw new Rejected("quantity-changed");
            Prices.Quote quote = delisting ? new Prices.Quote(0, 0, 0) : Prices.quote(item.unitPrice(), quantity, rules);
            Phase phase = delisting ? Phase.READY : Phase.PREPARED;
            insertOperation(connection, id, itemId, actor, name, kind, phase, quantity, item.unitPrice(), quote, null);
            return findOperation(connection, "id", id, false);
        });
    }

    private void insertOperation(Connection connection, UUID id, UUID itemId, UUID actor, String name, Kind kind,
                                 Phase phase, int quantity, double unit, Prices.Quote quote, Listing draft) throws SQLException {
        long time = draft == null ? now() : draft.createdAt();
        update(connection, "INSERT INTO " + operations
                        + " (id,item_id,actor_id,actor_name,active_item,active_actor,kind,phase,quantity,unit_price,total,fee,"
                        + "proceeds,created_at,updated_at,detail,item_data,material,search_name,search_lore)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, itemId, actor, name, itemId, actor, kind, phase, quantity, unit, quote.total(), quote.fee(),
                quote.proceeds(), time, time, "", draft == null ? null : draft.itemData(),
                draft == null ? null : draft.material(), draft == null ? null : draft.searchName(),
                draft == null ? null : draft.searchLore());
    }

    CompletableFuture<Operation> forActor(UUID actor) {
        return submit(connection -> findOperation(connection, "active_actor", actor, false));
    }

    CompletableFuture<Operation> operation(UUID id) {
        return transaction(connection -> findOperation(connection, "id", id, true));
    }

    CompletableFuture<Operation> advance(UUID id, Phase from, Phase to) {
        return transaction(connection -> {
            Operation operation = requireOperation(connection, id);
            if (operation.phase() == to) return operation;
            if (operation.phase() != from) throw new SQLException("Unexpected operation phase " + operation.phase() + " for " + id);
            update(connection, "UPDATE " + operations + " SET phase=?,updated_at=? WHERE id=?", to, now(), id);
            return findOperation(connection, "id", id, false);
        });
    }

    CompletableFuture<Operation> finish(UUID id, boolean reviewedInventory) {
        return transaction(connection -> {
            Operation op = requireOperation(connection, id);
            if (op.phase() == Phase.DONE) return op;
            if (reviewedInventory && op.phase() != Phase.ITEM_REVIEW) throw new Rejected("review-invalid");
            if (!reviewedInventory && op.phase() != Phase.READY && op.phase() != Phase.FUNDED) {
                throw new SQLException("Cannot finish operation in phase " + op.phase() + " for " + id);
            }
            Listing item = Objects.requireNonNull(op.item());
            if (op.kind() == Kind.SELL) {
                update(connection, "INSERT INTO " + items
                                + " (id,seller_id,seller_name,item_data,material,search_name,search_lore,quantity,unit_price,created_at,status)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,'ACTIVE')", item.id(), item.sellerId(), item.sellerName(),
                        item.itemData(), item.material(), item.searchName(), item.searchLore(), item.quantity(),
                        item.unitPrice(), item.createdAt());
            } else {
                int remaining = item.quantity() - op.quantity();
                String status = op.kind() == Kind.DELIST ? "REMOVED" : remaining == 0 ? "SOLD" : "ACTIVE";
                if (remaining < 0 || op.kind() == Kind.DELIST && remaining != 0 || update(connection,
                        "UPDATE " + items + " SET quantity=?,status=? WHERE id=? AND status='ACTIVE' AND quantity=?",
                        remaining, status, item.id(), item.quantity()) != 1) {
                    throw new SQLException("Reserved listing changed for operation " + id);
                }
                if (op.kind() == Kind.BUY) {
                    update(connection, "INSERT INTO " + transactions
                                    + " (id,item_id,material,buyer_id,buyer_name,seller_id,seller_name,quantity,unit_price,total,fee,proceeds,created_at)"
                                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", op.id(), item.id(), item.material(), op.actorId(),
                            op.actorName(), item.sellerId(), item.sellerName(), op.quantity(), op.unitPrice(), op.total(),
                            op.fee(), op.proceeds(), now());
                    insertPayout(connection, id, item.sellerId(), item.sellerName(), op.proceeds(), PayoutKind.SELLER);
                }
            }
            terminate(connection, id, Phase.DONE, "");
            return findOperation(connection, "id", id, false);
        });
    }

    CompletableFuture<Operation> abort(UUID id, Phase reviewedPhase, boolean confirmedDebit, String reason) {
        return transaction(connection -> {
            Operation op = requireOperation(connection, id);
            if (op.phase() == Phase.ABORTED) return op;
            if (op.phase() == Phase.DONE || reviewedPhase != null && op.phase() != reviewedPhase
                    || reviewedPhase == null && op.phase() == Phase.ITEM_REVIEW) throw new Rejected("review-invalid");
            if (op.phase() == Phase.FUNDED || reviewedPhase != null && confirmedDebit && op.kind() == Kind.BUY) {
                insertPayout(connection, id, op.actorId(), op.actorName(), op.total(), PayoutKind.REFUND);
            }
            terminate(connection, id, Phase.ABORTED, reason);
            return findOperation(connection, "id", id, false);
        });
    }

    CompletableFuture<Void> note(UUID id, String detail) {
        return submit(connection -> {
            update(connection, "UPDATE " + operations + " SET detail=?,updated_at=? WHERE id=? AND phase='DEBITING'",
                    trimDetail(detail), now(), id);
            return null;
        });
    }

    CompletableFuture<Void> flagInventory(UUID id, String detail) {
        return submit(connection -> {
            update(connection, "UPDATE " + operations + " SET phase='ITEM_REVIEW',detail=?,updated_at=?"
                    + " WHERE id=? AND phase IN ('READY','FUNDED')", trimDetail(detail), now(), id);
            return null;
        });
    }

    CompletableFuture<Listing> reprice(UUID id, UUID seller, double price, Prices.Rules rules) {
        return transaction(connection -> {
            Listing item = requireListing(connection, id, true);
            if (!seller.equals(item.sellerId())) throw new Rejected("not-owner");
            requireFree(connection, "active_item", id);
            requireFree(connection, "active_actor", seller);
            Prices.quote(price, item.quantity(), rules);
            update(connection, "UPDATE " + items + " SET unit_price=? WHERE id=?", price, id);
            return requireListing(connection, id, false);
        });
    }

    CompletableFuture<Stats> stats(UUID id, boolean platform) {
        return submit(connection -> {
            long bought;
            double spent;
            try (PreparedStatement query = prepare(connection, "SELECT SUM(quantity),SUM(total) FROM " + transactions
                    + " WHERE buyer_id=?", id); ResultSet rows = query.executeQuery()) {
                rows.next();
                bought = rows.getLong(1);
                spent = rows.getDouble(2);
            }
            try (PreparedStatement query = prepare(connection, "SELECT SUM(quantity),SUM(proceeds),SUM(total) FROM " + transactions
                    + " WHERE seller_id=?", id); ResultSet rows = query.executeQuery()) {
                rows.next();
                double turnover = platform ? sum(connection, "total") : 0;
                return new Stats(bought, rows.getLong(1), spent, rows.getDouble(2), rows.getDouble(3), turnover);
            }
        });
    }

    CompletableFuture<Totals> totals() {
        return submit(connection -> new Totals(scalar(connection, "SELECT COUNT(*) FROM " + items + " WHERE status='ACTIVE'"),
                scalar(connection, "SELECT COUNT(*) FROM " + transactions), sum(connection, "total"), sum(connection, "fee"),
                scalar(connection, "SELECT COUNT(*) FROM " + payouts + " WHERE status<>'PAID'")));
    }

    CompletableFuture<Audit> audit() {
        return submit(connection -> {
            List<Operation> active = new ArrayList<>();
            List<Payout> pending = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, "SELECT * FROM " + operations
                    + " WHERE active_actor IS NOT NULL ORDER BY updated_at DESC LIMIT 10"); ResultSet rows = query.executeQuery()) {
                while (rows.next()) active.add(readOperation(rows));
            }
            try (PreparedStatement query = prepare(connection, "SELECT * FROM " + payouts
                    + " WHERE status<>'PAID' ORDER BY updated_at DESC LIMIT 10"); ResultSet rows = query.executeQuery()) {
                while (rows.next()) pending.add(readPayout(rows));
            }
            return new Audit(List.copyOf(active), List.copyOf(pending));
        });
    }

    CompletableFuture<List<UUID>> readyPayouts(UUID player) {
        return submit(connection -> {
            List<UUID> result = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, "SELECT id FROM " + payouts
                    + " WHERE player_id=? AND status='READY' ORDER BY created_at", player); ResultSet rows = query.executeQuery()) {
                while (rows.next()) result.add(uuid(rows, "id"));
            }
            return result;
        });
    }

    CompletableFuture<Payout> claimPayout(UUID id, UUID token) {
        return transaction(connection -> {
            update(connection, "UPDATE " + payouts + " SET status='SENDING',claim_token=?,attempts=attempts+1,updated_at=?"
                    + " WHERE id=? AND status='READY'", token, now(), id);
            try (PreparedStatement query = prepare(connection, "SELECT * FROM " + payouts
                    + " WHERE id=? AND status='SENDING' AND claim_token=?", id, token); ResultSet rows = query.executeQuery()) {
                return rows.next() ? readPayout(rows) : null;
            }
        });
    }

    CompletableFuture<Void> resolvePayout(UUID id, UUID token, PayoutStatus status, String detail) {
        return submit(connection -> {
            update(connection, "UPDATE " + payouts + " SET status=?,updated_at=?,detail=?"
                    + " WHERE id=? AND status='SENDING' AND claim_token=?", status, now(), trimDetail(detail), id, token);
            return null;
        });
    }

    CompletableFuture<Void> reviewPayout(UUID id, boolean paid) {
        return transaction(connection -> {
            PayoutStatus status = paid ? PayoutStatus.PAID : PayoutStatus.READY;
            if (update(connection, "UPDATE " + payouts + " SET status=?,updated_at=?,detail=? WHERE id=? AND status='REVIEW'",
                    status, now(), "Vault ledger reviewed by an administrator", id) == 1) return null;
            try (PreparedStatement query = prepare(connection, "SELECT status FROM " + payouts + " WHERE id=?", id);
                 ResultSet rows = query.executeQuery()) {
                if (!rows.next() || !status.name().equals(rows.getString(1))) throw new Rejected("review-invalid");
            }
            return null;
        });
    }

    private void insertPayout(Connection connection, UUID id, UUID player, String name, double amount, PayoutKind kind)
            throws SQLException {
        if (amount <= 0) return;
        long time = now();
        update(connection, "INSERT INTO " + payouts
                        + " (id,player_id,player_name,amount,kind,status,attempts,created_at,updated_at,detail)"
                        + " VALUES (?,?,?,?,?,'READY',0,?,?,?)", id, player, name, amount, kind, time, time, "");
    }

    private void terminate(Connection connection, UUID id, Phase phase, String detail) throws SQLException {
        update(connection, "UPDATE " + operations + " SET phase=?,active_actor=NULL,active_item=NULL,item_data=NULL,"
                + "updated_at=?,detail=? WHERE id=?", phase, now(), trimDetail(detail), id);
    }

    private Operation requireOperation(Connection connection, UUID id) throws SQLException {
        Operation op = findOperation(connection, "id", id, true);
        if (op == null) throw new Rejected("review-invalid");
        return op;
    }

    private Operation findOperation(Connection connection, String field, UUID id, boolean lock) throws SQLException {
        Operation row;
        try (PreparedStatement query = prepare(connection, "SELECT * FROM " + operations + " WHERE " + field + "=?"
                + lock(lock), id); ResultSet rows = query.executeQuery()) {
            if (!rows.next()) return null;
            row = readOperation(rows);
        }
        if (row.kind() == Kind.SELL || row.phase() == Phase.DONE || row.phase() == Phase.ABORTED) return row;
        Listing item = findListing(connection, row.itemId(), lock);
        return new Operation(row.id(), row.itemId(), row.actorId(), row.actorName(), row.kind(), row.phase(), row.quantity(),
                row.unitPrice(), row.total(), row.fee(), row.proceeds(), row.createdAt(), row.detail(), item);
    }

    private Operation readOperation(ResultSet row) throws SQLException {
        UUID id = uuid(row, "id");
        UUID actor = uuid(row, "actor_id");
        String actorName = row.getString("actor_name");
        Kind kind = Kind.valueOf(row.getString("kind"));
        Phase phase = Phase.valueOf(row.getString("phase"));
        int quantity = row.getInt("quantity");
        double unit = row.getDouble("unit_price");
        long created = row.getLong("created_at");
        Listing draft = null;
        if (kind == Kind.SELL && (phase == Phase.READY || phase == Phase.ITEM_REVIEW)) {
            draft = new Listing(id, actor, actorName, row.getBytes("item_data"), row.getString("material"),
                    row.getString("search_name"), row.getString("search_lore"), quantity, unit, created);
        }
        return new Operation(id, uuid(row, "item_id"), actor, actorName, kind, phase, quantity, unit,
                row.getDouble("total"), row.getDouble("fee"), row.getDouble("proceeds"), created, row.getString("detail"), draft);
    }

    private Listing requireListing(Connection connection, UUID id, boolean lock) throws SQLException {
        Listing item = findListing(connection, id, lock);
        if (item == null) throw new Rejected("item-gone");
        return item;
    }

    private Listing findListing(Connection connection, UUID id, boolean lock) throws SQLException {
        try (PreparedStatement query = prepare(connection, "SELECT * FROM " + items + " WHERE id=? AND status='ACTIVE'"
                + lock(lock), id); ResultSet rows = query.executeQuery()) {
            return rows.next() ? readListing(rows) : null;
        }
    }

    private void requireFree(Connection connection, String field, UUID id) throws SQLException {
        try (PreparedStatement query = prepare(connection, "SELECT 1 FROM " + operations + " WHERE " + field + "=?", id);
             ResultSet rows = query.executeQuery()) {
            if (rows.next()) throw new Rejected("shop-busy");
        }
    }

    private String lock(boolean lock) {
        return options.mysql() && lock ? " FOR UPDATE" : "";
    }

    private static Listing readListing(ResultSet row) throws SQLException {
        return new Listing(uuid(row, "id"), uuid(row, "seller_id"), row.getString("seller_name"), row.getBytes("item_data"),
                row.getString("material"), row.getString("search_name"), row.getString("search_lore"), row.getInt("quantity"),
                row.getDouble("unit_price"), row.getLong("created_at"));
    }

    private static Payout readPayout(ResultSet row) throws SQLException {
        return new Payout(uuid(row, "id"), uuid(row, "player_id"), row.getString("player_name"), row.getDouble("amount"),
                PayoutKind.valueOf(row.getString("kind")), PayoutStatus.valueOf(row.getString("status")),
                row.getInt("attempts"), row.getLong("updated_at"), row.getString("detail"));
    }

    private double sum(Connection connection, String column) throws SQLException {
        try (PreparedStatement query = prepare(connection, "SELECT COALESCE(SUM(" + column + "),0) FROM " + transactions);
             ResultSet rows = query.executeQuery()) {
            rows.next();
            return rows.getDouble(1);
        }
    }

    private static long scalar(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement query = prepare(connection, sql, args); ResultSet rows = query.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static int update(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement query = prepare(connection, sql, args)) {
            return query.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... args) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int index = 0; index < args.length; index++) {
                Object value = args[index];
                if (value instanceof UUID || value instanceof Enum<?>) value = value.toString();
                statement.setObject(index + 1, value);
            }
            return statement;
        } catch (SQLException failure) {
            statement.close();
            throw failure;
        }
    }

    private Connection connect() throws Exception {
        Properties properties = new Properties();
        if (options.mysql()) {
            properties.setProperty("user", options.user());
            properties.setProperty("password", options.password());
            properties.setProperty("sslMode", options.sslMode());
            properties.setProperty("connectTimeout", Integer.toString(options.timeout()));
            properties.setProperty("socketTimeout", Integer.toString(options.timeout() * 2));
            return new com.mysql.cj.jdbc.Driver().connect("jdbc:mysql://" + options.host() + ':' + options.port()
                    + '/' + options.database(), properties);
        }
        Files.createDirectories(options.sqlite().getParent());
        properties.setProperty("busy_timeout", Integer.toString(options.timeout()));
        properties.setProperty("synchronous", "FULL");
        return new org.sqlite.JDBC().connect("jdbc:sqlite:" + options.sqlite(), properties);
    }

    private <T> CompletableFuture<T> transaction(Query<T> query) {
        return submit(connection -> {
            connection.setAutoCommit(false);
            try {
                T result = query.run(connection);
                connection.commit();
                return result;
            } catch (Exception failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        });
    }

    private <T> CompletableFuture<T> submit(Query<T> query) {
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            worker.execute(() -> {
                try {
                    T value;
                    try (Connection connection = connect()) {
                        value = query.run(connection);
                    }
                    result.complete(value);
                } catch (Exception | LinkageError failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        return UUID.fromString(row.getString(column));
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static String trimDetail(String detail) {
        return detail.length() <= 1000 ? detail : detail.substring(0, 1000);
    }

    @Override
    public void close() {
        worker.shutdown();
    }
}
