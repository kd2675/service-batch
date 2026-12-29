package com.service.batch.database.batch;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
@RequiredArgsConstructor
public class MySqlNamedLock {
    @Qualifier("batchMasterDatasource")
    private final DataSource dataSource;

    public boolean runIfAcquired(String lockName, Callable<?> action) throws Exception {
        return runChecked(lockName, ignored -> action.call());
    }

    @FunctionalInterface
    public interface LockedTask {
        void run(Runnable checkOwner) throws Exception;
    }

    // Long external requests can outlive a MySQL session. Check on the owning connection.
    public boolean runChecked(String lockName, LockedTask action) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            if (!execute(connection, "SELECT GET_LOCK(?, 0)", lockName)) {
                return false;
            }

            try {
                action.run(() -> {
                    try {
                        if (!execute(connection, "SELECT IS_USED_LOCK(?) = CONNECTION_ID()", lockName))
                            throw new IllegalStateException("Named lock ownership lost");
                    } catch (SQLException e) {
                        throw new IllegalStateException("Cannot verify named lock ownership", e);
                    }
                });
                return true;
            } finally {
                release(connection, lockName);
            }
        }
    }

    public boolean submitIfAcquired(String lockName, Executor executor, Runnable action) throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            if (!execute(connection, "SELECT GET_LOCK(?, 0)", lockName)) {
                connection.close();
                return false;
            }
        } catch (SQLException e) {
            close(connection, lockName);
            throw e;
        }

        AtomicBoolean started = new AtomicBoolean();
        try {
            executor.execute(() -> {
                started.set(true);
                try {
                    action.run();
                } finally {
                    releaseAndClose(connection, lockName);
                }
            });
            return true;
        } catch (RuntimeException e) {
            if (!started.get()) {
                releaseAndClose(connection, lockName);
            }
            throw e;
        }
    }

    public void holdUntilTransactionCompletes(String lockName) throws SQLException {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("A transaction is required for the named lock");
        }

        Connection connection = dataSource.getConnection();
        boolean acquired = false;
        long waitStartedAt = System.nanoTime();
        try {
            acquired = execute(connection, "SELECT GET_LOCK(?, 5)", lockName);
            if (!acquired) {
                log.warn("Timed out waiting for named lock {}: waitMs={}", lockName,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStartedAt));
                throw new LockTimeoutException();
            }
            long acquiredAt = System.nanoTime();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    releaseAndClose(connection, lockName);
                    long heldMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acquiredAt);
                    if (heldMillis >= 2_000) {
                        log.warn("Named lock {} released: holdMs={} transactionStatus={}", lockName, heldMillis, status);
                    }
                }
            });
        } catch (SQLException | RuntimeException failure) {
            if (acquired) {
                releaseAndClose(connection, lockName);
            } else {
                close(connection, lockName);
            }
            throw failure;
        }
    }

    public static final class LockTimeoutException extends SQLTransientException {
        private LockTimeoutException() {
            super("Timed out waiting for a MySQL named lock");
        }
    }

    private void releaseAndClose(Connection connection, String lockName) {
        try {
            release(connection, lockName);
        } finally {
            close(connection, lockName);
        }
    }

    private void release(Connection connection, String lockName) {
        try {
            if (!execute(connection, "SELECT RELEASE_LOCK(?)", lockName)) {
                throw new SQLException("The MySQL session no longer owns the named lock");
            }
        } catch (SQLException e) {
            log.warn("MySQL named lock release failed: {}", lockName, e);
            try {
                connection.abort(Runnable::run);
            } catch (SQLException abortError) {
                log.error("Could not close the physical lock connection: {}", lockName, abortError);
            }
        }
    }

    private void close(Connection connection, String lockName) {
        try {
            connection.close();
        } catch (SQLException e) {
            log.warn("MySQL named lock connection close failed: {}", lockName, e);
        }
    }

    private boolean execute(Connection connection, String sql, String lockName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, lockName);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("MySQL lock query returned no row");
                }
                int result = resultSet.getInt(1);
                if (resultSet.wasNull()) {
                    throw new SQLException("MySQL lock query returned NULL");
                }
                return result == 1;
            }
        }
    }
}
