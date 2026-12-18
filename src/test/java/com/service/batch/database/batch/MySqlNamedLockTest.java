package com.service.batch.database.batch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MySqlNamedLockTest {

    @Test
    void checkedWorkStopsIfTheOwningConnectionLosesItsLock() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        var acquire = mock(PreparedStatement.class);
        var owner = mock(PreparedStatement.class);
        var release = mock(PreparedStatement.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenReturn(acquire);
        when(connection.prepareStatement("SELECT IS_USED_LOCK(?) = CONNECTION_ID()")).thenReturn(owner);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(release);
        var held = result(1);
        var lost = result(0);
        var released = result(1);
        when(acquire.executeQuery()).thenReturn(held);
        when(owner.executeQuery()).thenReturn(lost);
        when(release.executeQuery()).thenReturn(released);
        assertThatThrownBy(() -> new MySqlNamedLock(source).runChecked("stock", Runnable::run))
                .hasMessageContaining("ownership lost");
        verify(release).executeQuery();
        verify(connection).close();
    }

    @Test
    void runsOnlyWhileNamedLockIsHeld() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement acquireStatement = mock(PreparedStatement.class);
        PreparedStatement releaseStatement = mock(PreparedStatement.class);
        ResultSet acquireResult = result(1);
        ResultSet releaseResult = result(1);
        AtomicBoolean ran = new AtomicBoolean();

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenReturn(acquireStatement);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(releaseStatement);
        when(acquireStatement.executeQuery()).thenReturn(acquireResult);
        when(releaseStatement.executeQuery()).thenReturn(releaseResult);

        boolean acquired = new MySqlNamedLock(dataSource).runIfAcquired("job", () -> {
            ran.set(true);
            return null;
        });

        assertThat(acquired).isTrue();
        assertThat(ran).isTrue();
        verify(releaseStatement).executeQuery();
    }

    @Test
    void skipsWhenAnotherInstanceHoldsTheLock() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement acquireStatement = mock(PreparedStatement.class);
        ResultSet acquireResult = result(0);
        AtomicBoolean ran = new AtomicBoolean();

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenReturn(acquireStatement);
        when(acquireStatement.executeQuery()).thenReturn(acquireResult);

        boolean acquired = new MySqlNamedLock(dataSource).runIfAcquired("job", () -> {
            ran.set(true);
            return null;
        });

        assertThat(acquired).isFalse();
        assertThat(ran).isFalse();
        verify(connection, never()).prepareStatement("SELECT RELEASE_LOCK(?)");
    }

    @Test
    void acquiresBeforeSubmittingAndReleasesAfterTheTask() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement acquireStatement = mock(PreparedStatement.class);
        PreparedStatement releaseStatement = mock(PreparedStatement.class);
        ResultSet acquireResult = result(1);
        ResultSet releaseResult = result(1);
        AtomicBoolean ran = new AtomicBoolean();

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenReturn(acquireStatement);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(releaseStatement);
        when(acquireStatement.executeQuery()).thenReturn(acquireResult);
        when(releaseStatement.executeQuery()).thenReturn(releaseResult);
        Executor directExecutor = Runnable::run;

        boolean accepted = new MySqlNamedLock(dataSource).submitIfAcquired("job", directExecutor, () -> ran.set(true));

        assertThat(accepted).isTrue();
        assertThat(ran).isTrue();
        verify(releaseStatement).executeQuery();
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void releasesTheLockOnceWhenSubmissionOrInlineExecutionFails(boolean rejectSubmission) throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement acquireStatement = mock(PreparedStatement.class);
        PreparedStatement releaseStatement = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenReturn(acquireStatement);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(releaseStatement);
        ResultSet acquireResult = result(1);
        ResultSet releaseResult = result(1);
        when(acquireStatement.executeQuery()).thenReturn(acquireResult);
        when(releaseStatement.executeQuery()).thenReturn(releaseResult);
        var failure = new RejectedExecutionException("test rejection");
        Executor executor = rejectSubmission ? action -> { throw failure; } : Runnable::run;

        assertThatThrownBy(() -> new MySqlNamedLock(dataSource).submitIfAcquired("job", executor, () -> {
            throw failure;
        })).isSameAs(failure);

        verify(releaseStatement).executeQuery();
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void holdsTheNewsInsertLockUntilCommitOrRollback(int completion) throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement acquire = mock(PreparedStatement.class);
        PreparedStatement release = mock(PreparedStatement.class);
        ResultSet acquireResult = result(1);
        ResultSet releaseResult = result(1);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 5)")).thenReturn(acquire);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(release);
        when(acquire.executeQuery()).thenReturn(acquireResult);
        when(release.executeQuery()).thenReturn(releaseResult);

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            new MySqlNamedLock(dataSource).holdUntilTransactionCompletes("service-batch:news-insert");
            verify(connection, never()).close();
            verify(release, never()).executeQuery();
            assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
            TransactionSynchronizationManager.getSynchronizations().getFirst().afterCompletion(completion);
            verify(release).executeQuery();
            verify(connection).close();
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }

    @Test
    void reportsInsertLockContentionAsRetryableAndClosesItsConnection() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement acquire = mock(PreparedStatement.class);
        ResultSet contention = result(0);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 5)")).thenReturn(acquire);
        when(acquire.executeQuery()).thenReturn(contention);

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> new MySqlNamedLock(dataSource).holdUntilTransactionCompletes("service-batch:news-insert"))
                    .isInstanceOf(MySqlNamedLock.LockTimeoutException.class);
            assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
            verify(connection).close();
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }

    private static ResultSet result(int value) throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getInt(1)).thenReturn(value);
        return resultSet;
    }
}
