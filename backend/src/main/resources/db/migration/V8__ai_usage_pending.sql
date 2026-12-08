-- AI calls are logged as PENDING before they start, so calls still in flight count toward the hourly limit.
alter table ai_usage drop constraint ai_usage_status_check;
alter table ai_usage add constraint ai_usage_status_check
    check (status in ('PENDING', 'OK', 'CACHED', 'ERROR', 'TIMEOUT', 'INVALID_OUTPUT', 'RATE_LIMITED'));
