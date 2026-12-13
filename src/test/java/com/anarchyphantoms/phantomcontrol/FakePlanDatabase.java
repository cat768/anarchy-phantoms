package com.anarchyphantoms.phantomcontrol;

import com.djrapitops.plan.query.CommonQueries;
import com.djrapitops.plan.query.QueryService;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * A real SQLite database behind a stand-in for Plan's QueryService, for
 * testing the plugin's SQL and its handling of Plan's behavior without a
 * running Plan.
 *
 * <p>It reproduces what Plan's own implementation does (QuerySvc, SQLDB,
 * Transaction, QueryAPIExecutable in Plan 5.x), including the parts the
 * plugin has to work around:
 * <ul>
 *   <li>writes run asynchronously, one at a time, on a single transaction
 *       thread, over one shared connection (Plan's SQLite setup);</li>
 *   <li>a failed write is recorded in {@link #planErrors} (Plan logs it) and
 *       its future still completes <i>normally</i>;</li>
 *   <li>a failed write is neither committed nor rolled back, so whatever it
 *       half-did stays pending on the shared connection and is committed by
 *       the next successful write, unless the plugin rolled back itself.</li>
 * </ul>
 */
final class FakePlanDatabase implements AutoCloseable {

    final Connection connection;
    private final ReentrantLock connectionLock = new ReentrantLock();
    private final ExecutorService transactionThread = Executors.newSingleThreadExecutor();

    /** Every error Plan would have logged (to its console/error log). */
    final List<Throwable> planErrors = Collections.synchronizedList(new ArrayList<>());

    /** Player names Plan knows, for CommonQueries#fetchNameOf. */
    final Map<UUID, String> knownNames = new HashMap<>();

    private volatile boolean closed;

    FakePlanDatabase() throws SQLException {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        connection.setAutoCommit(false);
    }

    /** A QueryService for this database, as a freshly enabled (or reloaded) Plan would provide. */
    Service newService(UUID serverUuid) {
        return new Service(serverUuid);
    }

    /** Simulates Plan's database shutting down: later writes are refused immediately. */
    void markClosed() {
        closed = true;
    }

    /** Waits for every queued write to finish. */
    void awaitQueuedWrites() throws Exception {
        transactionThread.submit(() -> { }).get(10, TimeUnit.SECONDS);
    }

    /** Runs a query directly, for test assertions. */
    long count(String sql, Object... parameters) throws SQLException {
        connectionLock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (ResultSet set = statement.executeQuery()) {
                return set.next() ? set.getLong(1) : 0L;
            }
        } finally {
            connectionLock.unlock();
        }
    }

    /** Runs statements directly and commits, for test setup. */
    void run(String... sql) throws SQLException {
        connectionLock.lock();
        try (Statement statement = connection.createStatement()) {
            for (String each : sql) {
                statement.execute(each);
            }
            connection.commit();
        } finally {
            connectionLock.unlock();
        }
    }

    @Override
    public void close() throws Exception {
        transactionThread.shutdownNow();
        connection.close();
    }

    final class Service implements QueryService {

        private final UUID serverUuid;
        final List<Consumer<UUID>> playerRemoveSubscribers = new ArrayList<>();
        final List<VoidFunction> clearSubscribers = new ArrayList<>();
        volatile int executeCalls;

        private Service(UUID serverUuid) {
            this.serverUuid = serverUuid;
        }

        @Override
        public String getDBType() {
            return "SQLITE";
        }

        @Override
        public <T> T query(String sql, ThrowingFunction<PreparedStatement, T> performQuery) {
            connectionLock.lock();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                return performQuery.apply(statement);
            } catch (SQLException e) {
                throw new IllegalStateException("query failed: " + sql, e);
            } finally {
                connectionLock.unlock();
            }
        }

        @Override
        public CompletableFuture<Void> execute(String sql, ThrowingConsumer<PreparedStatement> performStatement) {
            if (closed) {
                throw new IllegalStateException("Transaction tried to execute although database is closed.");
            }
            executeCalls++;
            return CompletableFuture.runAsync(() -> {
                connectionLock.lock();
                try {
                    try (PreparedStatement statement = connection.prepareStatement(sql)) {
                        performStatement.accept(statement);
                    }
                    connection.commit();
                } catch (SQLException | RuntimeException failure) {
                    // Plan: no commit, no rollback, error logged, future completes normally.
                    planErrors.add(failure);
                } finally {
                    connectionLock.unlock();
                }
            }, transactionThread);
        }

        @Override
        public void subscribeToPlayerRemoveEvent(Consumer<UUID> eventListener) {
            playerRemoveSubscribers.add(eventListener);
        }

        @Override
        public void subscribeDataClearEvent(VoidFunction eventListener) {
            clearSubscribers.add(eventListener);
        }

        @Override
        public Optional<UUID> getServerUUID() {
            return Optional.ofNullable(serverUuid);
        }

        @Override
        public CommonQueries getCommonQueries() {
            return (CommonQueries) Proxy.newProxyInstance(CommonQueries.class.getClassLoader(),
                    new Class<?>[]{CommonQueries.class}, (proxy, method, args) -> {
                        if (method.getName().equals("fetchNameOf")) {
                            return Optional.ofNullable(knownNames.get((UUID) args[0]));
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }
    }
}
