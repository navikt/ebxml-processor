# Running ebms-async on multiple pods

## Ownership and delivery

The normal signal, payload, and outgoing-payload receivers run on every pod.
Kafka assigns partitions within their existing consumer groups. Extra pods only
receive work when partitions are available; each normal receiver also processes
independent records concurrently within its assigned partitions.

Nais elects one pod to run both retry consumers, the pending-ACK resend job,
and database payload cleanup. Cleanup timers remain active on every pod, but
followers skip each execution.
Followers can still publish failing messages to retry topics. Unknown elector
state disables leader-only work; it never falls back to local leadership.
LocalApp uses an explicit local leader and does not require Kubernetes.

Retry consumers use `subscribe()` with the existing groups `ebms-async-retry`
and `ebms-async-retry-out`. They keep polling while idle, but their partitions
are paused: idle polling does not process or publish messages. A trigger first
collects a bounded batch up to a per-partition end-offset snapshot, then pauses
fetching while processing that frozen batch. Newly requeued records cannot loop
back into the same batch. Existing eligibility headers, counters, intervals,
and per-trigger limits still apply.

Each consumer has a dedicated owner thread. Business processing runs separately
so slow HTTP calls do not stop polling. Offsets are committed only after
processing or successful re-publication. On rebalance, late completions lose
commit authority; unfinished work remains eligible for replay.

Delivery is **at least once**, including ACK resends. A crash or uncertain commit
after an external send can duplicate that send. Leadership is not a transaction
or a fencing token for an external request already in progress. Existing
check-then-send duplicate checks are not durable atomic deduplication.

Retry consumers now join the group when leadership is established, before the
scheduled startup delay expires. For a new group using `latest`, this is the
instant at which the initial position is selected; messages arriving after the
join can be included in the first scheduled batch. Existing committed offsets
take precedence. No group IDs or offsets are reset during deployment.
When a partition has no committed offset, the selected reset boundary is
persisted before fetching, so a leader change before the first processed record
does not select a later `latest` boundary and skip intervening arrivals.

## Parallel normal receivers

Signal, incoming payload, and outgoing payload receivers each admit up to four
records concurrently per pod, including within a single partition. The window
is bounded and starts processing immediately; it does not wait for a full batch.
Retry consumers and their batch limits are unchanged.

Settings are shared by the three normal receivers:

| Environment variable | Default | Meaning |
| --- | --- | --- |
| `NORMAL_RECEIVER_CONCURRENCY` | `4` | Maximum admitted records per receiver per pod |
| `NORMAL_RECEIVER_PROCESSING_TIMEOUT` | `180s` | Cooperative deadline for processing one admitted record |

Three active receivers can therefore admit up to twelve records per pod.
Worker admission waiting is outside the processing deadline. Kafka
acknowledgements are made in delivery order only after processing, or confirmed
publication to the matching retry topic. A completed later record cannot advance
an offset past unfinished work. Completed records retain their admission slot
until acknowledged; a slow earlier record can temporarily stall the window.
Set concurrency to `1` to restore sequential normal processing.

Uncaught per-record errors and processing timeouts are forwarded to the incoming
or outgoing retry topic using the original key, bytes, and headers. Existing
business retry decisions still handle ordinary business failures. If retry
publication fails or that direction's retry queue is disabled, the receiver
fails rather than acknowledging the failed record or later offsets.

Timeouts cancel and await processing before attempting fallback publication.
Shutdown cancellation does not publish a fallback. JDBC/XML work and other
non-cancellable operations may exceed the deadline; this is not a hard kill or
permission to run a retry alongside an uncancelled original. External sends
completed before cancellation or an uncertain publication can still duplicate.

Independent messages may complete out of order. Within each shared service
instance, incoming duplicates with the same CPA/conversation/message identity,
outgoing duplicates with the same message ID, and identical signal messages are
serialized around business processing. Locks are released after failure or
cancellation and removed when no callers remain. These are per-pod locks, not
cross-pod deduplication or ordering guarantees between different topics.
Dependent messages still require appropriate downstream handling; for example,
an ACK with no pending-message entry is currently ignored.

## Operator requests

The existing `/api/retry/incoming/limit/{retryLimit}` and outgoing equivalents
accept positive limits and must target the current leader. Followers have no
retry consumer and return 503; requests are not forwarded between pods.
No Kubernetes pod discovery or additional RBAC is required.

On a timeout or disconnected response, a batch may already have started.
Inspect progress before repeating. The batch deadline is
ten minutes, including serialized admission; an interrupted batch can replay.
Normal assignment acquisition is bounded to thirty seconds, collection to five
seconds, and commit recovery to five seconds.

`/api/pauseretry` and `/api/resumeretry` require the receiving pod to be the
current leader; followers or unknown leadership return 503 with "Not leader"
without changing the pause flag. They affect only scheduled retries on that pod.
Pausing does not terminate an admitted batch or stop Kafka polling. A leader
change does not carry the pause flag to the successor. Explicit manual batches
continue to bypass the scheduled pause, as before.

Offset-based rerun, forced-retry, and redelivery endpoints are unchanged and can
execute on any pod. Their separate `assign()`/`seek()` readers do not advance the
scheduled consumers' offsets. These APIs are not partition-aware: do not
increase retry-topic partition counts until their offset ambiguity is addressed.
Replaying a message concurrently with another replay or normal processing can
still duplicate external side effects.

## Leadership monitoring and recovery

`GET /internal/leader` on any pod returns its observed election state:

```json
{"pod":"responding-pod","leader":"elected-pod","isLeader":false}
```

The endpoint returns 200 when a leader is known, or 503 with `"leader":null`
when election state is unknown, and disables response caching. It reads the same
periodically refreshed state used by background jobs, without interpod or
Kubernetes API calls. A known leader is not proof of health or job progress;
combine this endpoint with progress metrics and pod-health monitoring.

Nais leadership lasts until the elected **pod is deleted**. A hanging process or
a container in CrashLoopBackOff does not automatically transfer leadership.
See the [Nais lifecycle caveat](https://doc.nais.io/services/leader-election/).

Both deployment manifests include PrometheusRule resources for missing/duplicate
reported leadership and active jobs without progress. Nais routes these alerts
through the team's configured alert channel. Confirm their ingestion and routing
in dev before relying on them; no alert resources are deployed by local builds.

Metrics, with bounded `job` labels `retry-in`, `retry-out`, and `ack-resend`:

| Metric | Meaning |
| --- | --- |
| `background_job_leader` | Whether this pod currently reports itself as elected |
| `background_job_active` | A batch/resend execution is active |
| `background_job_last_progress_seconds` | Last execution start or completed record, Unix seconds |
| `background_job_last_success_seconds` | Last successfully completed batch, including empty batches |
| `background_job_errors_total` | Failed executions |

An idle or paused job is not an active stalled job. Check schedule cadence,
last-success timestamps, Kafka lag, and error counters as well as alerts; adjust
alert thresholds if individual processing timeouts are changed.

When alerted:

1. Establish the leader from elector responses and pod logs. Inspect pod state,
   restart count, job progress, Kafka lag, and downstream failures.
2. Do not delete a healthy leader merely because there are no eligible retries
   or pending acknowledgements. Retry batches requeue not-yet-due messages.
3. If the leader is stuck, obtain approval for recovery and delete that exact
   pod. A container-only restart will not elect a different pod. Expect replay
   and possible duplicate external sends around the interruption.
4. Confirm a successor becomes leader, retry consumers resume at committed
   offsets, and ACK-resend progress resumes.

## Deployment and rollback gates

Replica counts and topic partition counts remain unchanged at this stage.
Production cluster inspection is not required for this change; verification
starts in dev-fss.

Before the first rollout, record actual group offsets and partition counts.
**Do not overlap old and new application versions during migration:** the old
manually assigned consumers and ungated resend jobs ignore leader election.
Arrange an approved no-overlap deployment/maintenance procedure before invoking
the existing deployment workflow; the default rolling strategy alone is not a
safe migration procedure.

If the earlier forwarding revision was deployed, remove its
`ebms-async-leader-discovery` RoleBinding and Role after rolling out the
simplified version. Removing resources from a manifest does not delete existing
cluster resources.

Deploy to dev with one replica and verify:

- The PrometheusRule was applied along with Application.
- Elector failure disables leader work, while normal receivers remain active.
- Empty/paused consumers poll without generating retry records.
- A retry batch stops after its snapshot/limit, even if every message requeues.
- Manual batches execute on the leader and return 503 on followers.
- Alerts are visible and reach the configured team channel.

Then obtain separate approval for a dev replica change and exercise scale up,
scale down, leader deletion during a batch, and shutdown during slow processing.
Inspect duplicate effects and committed offsets. Do not reset offsets to make
the check pass. A single retry partition is sufficient for singleton failover.

Keep the termination grace period longer than normal cancellation/consumer close
time. Forced termination can replay work. Payload cleanup checks leadership
before starting; an already-running database cleanup is not cancelled solely
because leadership changes.

For rollback, return to one replica and ensure no incompatible old/new pods
overlap before restoring old code. Preserve topic data and committed offsets.
Changing production replicas, topic partitions, group IDs, retention, or reset
policies requires a separate reviewed change.
