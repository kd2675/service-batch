package com.service.batch.api.batch.dispatch;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@ConditionalOnProperty(name = "batch.dispatch.enabled", havingValue = "true")
public class BatchDispatchStore {
    private static final String COLUMNS = "run_id, kind, job_type, payload, state, accepted_at, started_at, finished_at";
    private final JdbcTemplate jdbc;

    public BatchDispatchStore(@Qualifier("batchMasterDatasource") DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(5);
    }

    public Run accept(Kind kind, String jobType, String runKey, String payload) {
        String id = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO BATCH_DISPATCH
                        (run_id, kind, job_type, run_key, payload, state, available_at, accepted_at)
                    VALUES (?, ?, ?, ?, ?, 'QUEUED', CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                    """, id, kind.name(), jobType, runKey, payload);
        } catch (DuplicateKeyException e) {
            return read("kind = ? AND job_type = ? AND run_key = ?", kind.name(), jobType, runKey).orElseThrow(() -> e);
        }
        return find(id).orElseThrow();
    }

    public Optional<Run> find(String id) {
        return read("run_id = ?", id);
    }

    public Optional<Claim> claimNext() {
        List<String> candidates = jdbc.queryForList("""
                SELECT run_id FROM BATCH_DISPATCH
                WHERE state = 'QUEUED' AND kind IN ('JOB', 'SERVICE') AND available_at <= CURRENT_TIMESTAMP(6)
                ORDER BY available_at, accepted_at, run_id LIMIT 8
                """, String.class);
        for (String id : candidates) {
            Optional<Claim> claim = claim(id, 45);
            if (claim.isPresent()) {
                return claim;
            }
        }
        return Optional.empty();
    }

    public Optional<Claim> claim(String id, int leaseSeconds) {
        String token = UUID.randomUUID().toString();
        int updated = jdbc.update("""
                UPDATE BATCH_DISPATCH SET state = 'RUNNING', claim_token = ?, started_at = CURRENT_TIMESTAMP(6),
                    lease_until = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE run_id = ? AND state = 'QUEUED' AND available_at <= CURRENT_TIMESTAMP(6)
                """, token, leaseSeconds, id);
        return updated == 1 ? find(id).map(run -> new Claim(run, token)) : Optional.empty();
    }

    void heartbeat(Claim claim) {
        jdbc.update("""
                UPDATE BATCH_DISPATCH SET lease_until = TIMESTAMPADD(SECOND, 45, CURRENT_TIMESTAMP(6))
                WHERE run_id = ? AND claim_token = ? AND state = 'RUNNING'
                """, claim.run().id(), claim.token());
    }

    void defer(Claim claim) {
        jdbc.update("""
                UPDATE BATCH_DISPATCH SET state = 'QUEUED', started_at = NULL, claim_token = NULL,
                    lease_until = NULL, available_at = TIMESTAMPADD(SECOND, 5, CURRENT_TIMESTAMP(6))
                WHERE run_id = ? AND claim_token = ? AND state = 'RUNNING'
                """, claim.run().id(), claim.token());
    }

    public void finish(Claim claim, State state) {
        if (state == State.QUEUED || state == State.RUNNING) {
            throw new IllegalArgumentException("Expected a terminal dispatch state");
        }
        jdbc.update("""
                UPDATE BATCH_DISPATCH SET state = ?, finished_at = CURRENT_TIMESTAMP(6), lease_until = NULL,
                    claim_token = NULL
                WHERE run_id = ? AND claim_token = ? AND state IN ('RUNNING', 'REVIEW')
                """, state.name(), claim.run().id(), claim.token());
    }

    int markExpired() {
        return jdbc.update("""
                UPDATE BATCH_DISPATCH SET state = 'REVIEW', finished_at = CURRENT_TIMESTAMP(6), lease_until = NULL
                WHERE state = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP(6)
                """);
    }

    public void checkReady() {
        jdbc.queryForList("SELECT run_id FROM BATCH_DISPATCH LIMIT 1", String.class);
    }

    private Optional<Run> read(String predicate, Object... parameters) {
        return jdbc.query("SELECT " + COLUMNS + " FROM BATCH_DISPATCH WHERE " + predicate,
                (row, index) -> new Run(row.getString("run_id"), Kind.valueOf(row.getString("kind")),
                        row.getString("job_type"), row.getString("payload"), State.valueOf(row.getString("state")),
                        row.getObject("accepted_at", LocalDateTime.class), row.getObject("started_at", LocalDateTime.class),
                        row.getObject("finished_at", LocalDateTime.class)), parameters).stream().findFirst();
    }

    public enum Kind { JOB, SERVICE, PURCHASE }

    public enum State { QUEUED, RUNNING, SUCCEEDED, FAILED, REVIEW }

    public record Run(String id, Kind kind, String jobType, String payload, State state,
                      LocalDateTime acceptedAt, LocalDateTime startedAt, LocalDateTime finishedAt) {
    }

    public record Claim(Run run, String token) {
    }
}
