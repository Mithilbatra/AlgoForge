package com.algoforge.judge;

import com.algoforge.common.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Postgres-backed job queue: workers claim with FOR UPDATE SKIP LOCKED, refresh locked_at while busy, and jobs whose
 * worker disappeared are re-queued (or failed after max attempts). Finished jobs keep their result but drop their
 * payload (code and custom input, up to 1 MB), which nothing reads after the run.
 */
@Component
public class JobQueue {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public JobQueue(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Job(long id, String type, Long userId, Long submissionId, String payload, int attempts) {}

    public record Recovered(long id, String type, Long submissionId, String status) {}

    /** Jobs one user may have queued or running at once, so one user cannot keep every worker busy. */
    static final int MAX_ACTIVE_PER_USER = 5;

    @Transactional  // holds the lock below until the caller's transaction commits
    public long enqueue(String type, Long userId, Long submissionId, Object payload) {
        if (userId != null) {
            // One enqueue per user at a time, so parallel requests cannot all pass the count. Key 3: RecommendationService uses 2.
            jdbc.sql("select pg_advisory_xact_lock(3, ?)").param(Math.toIntExact(userId)).query((rs, i) -> 0).list();
            if (jdbc.sql("select count(*) from execution_jobs where user_id = ? and status in ('QUEUED', 'RUNNING')")
                    .param(userId).query(Long.class).single() >= MAX_ACTIVE_PER_USER) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "You already have " + MAX_ACTIVE_PER_USER
                        + " runs, submissions, evaluations or twins in progress; wait for one to finish");
            }
        }
        return jdbc.sql("insert into execution_jobs (type, user_id, submission_id, payload) values (?, ?, ?, cast(? as jsonb)) returning id")
                .params(type, userId, submissionId, write(payload)).query(Long.class).single();
    }

    /**
     * Twins, deep evaluations and debugging-round preparation hold a thread for minutes (AI calls, benchmarks, test runs),
     * so a worker process runs one of them at a time and its other threads keep judging.
     * shortcut: two threads claiming at the same instant can both take one; lock per worker if that ever matters.
     */
    public Optional<Job> claim(String workerId) {
        return jdbc.sql("""
                update execution_jobs set status = 'RUNNING', worker_id = :worker, locked_at = now(), attempts = attempts + 1
                 where id = (select id from execution_jobs where status = 'QUEUED'
                                and (type not in ('TWIN', 'EVALUATE', 'DEBUG') or not exists (select 1 from execution_jobs r
                                     where r.status = 'RUNNING' and r.worker_id = :worker and r.type in ('TWIN', 'EVALUATE', 'DEBUG')))
                              order by id for update skip locked limit 1)
                returning id, type, user_id, submission_id, payload::text, attempts""")
                .param("worker", workerId).query(Job.class).optional();
    }

    public void heartbeat(List<Long> ids) {
        if (ids.isEmpty()) return;
        jdbc.sql("update execution_jobs set locked_at = now() where id = any(?) and status = 'RUNNING'")
                .param(ids.toArray(Long[]::new)).update();
    }

    public void complete(long id, Object result) {
        jdbc.sql("update execution_jobs set status = 'DONE', result = cast(? as jsonb), payload = '{}', finished_at = now() where id = ?")
                .params(result == null ? null : write(result), id).update();
    }

    public void fail(long id, String error) {
        jdbc.sql("update execution_jobs set status = 'FAILED', error = ?, payload = '{}', finished_at = now() where id = ?")
                .params(error, id).update();
    }

    public List<Recovered> recoverStale(int staleAfterSeconds, int maxAttempts) {
        return jdbc.sql("""
                update execution_jobs
                   set status = case when attempts >= :max then 'FAILED' else 'QUEUED' end,
                       error = case when attempts >= :max then 'Worker stopped while running this job' end,
                       finished_at = case when attempts >= :max then now() end,
                       payload = case when attempts >= :max then '{}' else payload end,
                       worker_id = null, locked_at = null
                 where status = 'RUNNING' and locked_at < now() - make_interval(secs => :stale)
                returning id, type, submission_id, status""")
                .param("max", maxAttempts).param("stale", staleAfterSeconds).query(Recovered.class).list();
    }

    String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
