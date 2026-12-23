# HomeEase tracking reliability — Option A

Scope: existing customer app, worker app, core and tracking service on AWS EC2. No change to instant or scheduled booking, dispatch, booking status transitions, PIN generation/verification, Google Routes primary provider, H3, OSRM shadow pilot, geofence settings, Nginx, infrastructure credentials or Railway settings.

## Flags (all default false)

| Runtime | Environment variable | Purpose |
| --- | --- | --- |
| Tracking service | TRACKING_RELIABILITY_ENABLED | Validate genuine device timestamps; Redis assignment/version fence, atomic GPS/sequence write, persisted-only latest GPS, retryable authorization/storage outage; core owns terminal closure. |
| Core | TRACKING_SINGLE_WRITER_ENABLED | Prevent the legacy core GPS POST/GET from bypassing the fenced tracking service; check live relay and snapshot against current assignment. |
| Core | TRACKING_RELIABLE_ROUTES_ENABLED | Assignment-aware route cache; preserve last good Google route for up to five minutes on provider error, explicitly stale only for opted-in clients. |
| Core | TRACKING_CLOSURE_RECOVERY_ENABLED | Read committed PostgreSQL terminal travel stages and repair Redis, newest 25 then a rotating older 25 each 15 seconds; 48-hour lookback. No booking/OTP mutations. |
| Worker and customer Expo builds | EXPO_PUBLIC_TRACKING_RELIABILITY_ENABLED | Worker timestamp gate; customer accepted-frame watchdog, recovery, stale ETA, lifecycle/assignment guard and stale route opt-in. |

## Release sequence / safety gates

1. Run all PR CI jobs with flags off, plus new real-Redis tests. Keep AWS as the deployment target. No change to automatic deploy workflow; it runs only on main merges or manual dispatch. Branch builds do not deploy via that workflow.
2. Verify the deployed Nginx/EC2 mapping BEFORE enabling core single-writer: worker GPS POST and customer latest-location GET must reach tracking service (:8082); booking snapshot/route/lifecycle must reach core (:8080). Check both services use the same single logical Redis and confirm EVAL and MGET on isolated keys. Redis Cluster cross-slot keys are not supported by this version; don't enable in cluster mode. Never test with real booking IDs, real worker accounts, or production coordinates.
3. Test all flags ON on a staging environment with test customer and test worker. Build apps with the Expo flag enabled. Upgrade backend first, then app releases. For a planned AWS maintenance window enable the tracking service flag first, verify new GPS snapshots carry assignmentWorkerId / assignmentVersion and sequence; then core single-writer, closure, routes flags. Core flags must stay off unless the dedicated GPS endpoint is healthy. The first new GPS fix replaces legacy snapshots; old route request contracts remain unchanged.
4. Validate instant and scheduled booking offer, accept/reject, ON_THE_WAY, movement/route, arrival, existing PIN issue/verify, start, completion, cancellation; repeat with reassignment, reconnect, lost WebSocket, paused GPS, Redis unavailable and provider 5xx. Measure accepted GPS-to-customer latency, P95, stale frames, HTTP 503, Redis latency, and closure repair. Target: normal device updates 5s (3s near destination), location watchdog starts recovery at 8s of silence, poll bounded to 3–5s between starts; real networks/OS can exceed 10s. On Redis failure no false storage confirmation; transient failures can trigger bounded retries.
5. Do NOT merge or enable production flags until CI, two-device testing, and test Redis EVAL compatibility pass. For rollback, turn core route/single-writer/closure flags off first, then tracking reliability flag off and rebuild/release app flag off if needed. Existing storage key formats are additive/backward compatible; no schema or DB migration.

## Recovery model

GPS write fence compares exact assignment JSON and persisted sequence in one Redis Lua script, atomically writes the existing location and sequence keys, and only then publishes. Retry of an already committed script payload is idempotent; old/duplicate GPS never advances stored state. Redis Pub/Sub remains best effort, not a durable event log: recovery uses the authoritative Redis snapshot plus actual booking state. A Redis process crash or data loss can still lose the most recent in-memory snapshot; stronger storage durability depends on the actual Redis provider configuration, not an application acknowledgment. Route fallback is a bounded in-process cache, not durable across a core restart. Stale route cannot be used as ETA by the upgraded customer app. The closure job is a repair mechanism rather than a claim of instantaneous recovery during outages; existing synchronous booking arrival/cancellation remains the primary path. No PIN is issued by the repair job.

Tests: existing Java and mobile tracking suites extended; new isolated Redis CI job runs exact Lua scripts against a disposable Redis 7. Production Redis connectivity, Android GPS/background permissions, and actual network latency require live validation on dedicated test accounts.
