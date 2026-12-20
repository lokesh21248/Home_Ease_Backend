# HomeEase — Railway staging deployment and cutover runbook

## Architecture
```mermaid
flowchart TD
 Customer -->|REST bookings and routes| Core[Railway Core Java 17]
 Worker -->|Booking actions/worker offers WSS| Core
 Customer -->|Latest GPS REST| Tracking[Railway Tracking Java 17]
 Worker -->|GPS HTTPS| Tracking
 Admin -->|REST admin and WSS| Core
 Tracking -->|private TCP GPS and publish| Redis[Railway Redis]
 Core <-->|private TCP locks and Pub/Sub| Redis
 Core -->|JDBC TLS| Supabase[Existing Supabase PostgreSQL + Storage]
 Core --> Maps[Google Routes]
 Core -->|WSS booking and GPS via Redis bridge| Customer
```

## Safety and configuration
Railway account and repository installation must be accessible. Deploy **staging only** from branch railway-migration-20261220. Create isolated Supabase staging data (existing test project/database if available); never run booking/OTP/payment tests against production. Use sandbox credentials and staging storage endpoints. For staging and production use `SPRING_PROFILES_ACTIVE=prod,railway`; the second profile is Railway configuration, not a relaxed dev profile. The old AWS workflow and main branch remain unchanged.

1. In the Railway project create a separate staging environment. In that environment use + New → Database → Redis; name service homeease-redis. Confirm private `REDIS_URL`, no TCP proxy/public URL, authenticated default user, persistent volume appropriate for retained state; configure backups and noeviction with memory headroom. Railway's Redis template is single node unless HA is separately configured.
2. Add GitHub service homeease-core from this branch, root directory /, Dockerfile at /Dockerfile.
3. Add GitHub service homeease-tracking from same branch, root directory /homeease-tracking-service, Dockerfile at that root. Do not add unnecessary Dispatch/Notification/Kafka services. Choose same Singapore region where available; measure latency to Supabase.
4. Both services: Healthcheck path /actuator/health, timeout 300 seconds, always-on (disable sleeping), one replica initially, restart on failure; use Dockerfile auto-detection. Railway's config-as-code JSON/TOML is being retired; set dashboard settings or adopt validated new IaC only when account supports it.
5. Both: use REDIS_URL=${{homeease-redis.REDIS_URL}} and same environment-specific JWT_SECRET. Set CORS_ALLOWED_ORIGINS to comma-separated exact admin preview origins; native apps use token-authenticated WSS. Core-only DB_HOST, DB_PORT, DB_NAME, DB_USER, DB_PASS (or SPRING_DATASOURCE_URL with jdbc:postgresql://... sslmode=require and pooling); see .env.railway.example. Core Flyway is the only migration runner. Tracking needs no PostgreSQL credentials. Use different secrets for stage vs prod, never EXPO_PUBLIC.
6. Inspect Redis host variable before deploy; must end with .railway.internal. Verify Redis noeviction, persistent volume, backup retention, maxmemory leaving process overhead. Monitor evictions/used_memory. Keep Upstash operational.
7. Set GOOGLE_ROUTES_API_KEY / GOOGLE_MAPS_API_KEY on relevant service, dedicated restricted backend keys; if IP restricted, verify Railway egress configuration instead of disabling restrictions. OS-native Android Maps SDK restricted key only in apps. Configure Firebase and actual OTP provider credentials via existing env names; inspect provider implementation, use a staging provider/account. Configure Supabase storage endpoints/access credentials and Razorpay sandbox keys. No secrets in logs.
8. Before enabling auto deployments, confirm migration branch push CI (Core, Tracking, dispatch + throwaway PostGIS + both Docker builds) succeeds. In Railway enable Wait for CI for both services; choose either CI-gated GitHub autodeploy or manual deploy, not both. Initial deployment must be gated manually. Generate unique HTTPS public domains on Core and Tracking only; no Redis public endpoint.
9. Verify both HTTPS /actuator/health endpoints return 200 status UP (Core checks DB and Redis, Tracking Redis). /api/v1/health is liveness only. Check deployment logs, JWT auth and DB migration health. Test unauthed GET of a booking topic/resources against staging expecting denial. Detailed actuator metrics are not exposed publicly.
10. Configure both mobile staging EAS profiles: API_URL=https://<core>/api/v1, TRACKING_API_URL=https://<tracking>/api/v1, TRACKING_WS_URL=wss://<core>/ws, with EXPO_PUBLIC_ prefix. Customer auth enabled. Build internal APK only after CI and deployment. Admin preview VITE_API_BASE_URL=https://<core>/api/v1/admin and VITE_WS_URL=wss://<core>/ws. Do not alter production EAS/Vercel bindings yet.

## QA gates (all currently NOT RUN against Railway)
- CI status, Docker build, actual DB/Redis health and compatibility; check Supabase pool connections, SQL migration logs, no real prod writes.
- Test instant and scheduled bookings, service catalog/admin, worker matching and accept races, auth/OTP, PIN, completion, earnings and sandbox payments, cancellation, retry, assignment restore.
- Two physical Android phones: worker online, accept booking, travel, validate 10s steady GPS and faster near arrival/turn exceptions, ETA, blue polyline, marker/bearing, live tracking, app backgrounding, disconnect/reconnect, stop on arrival, PIN and completion. Verify latest snapshot and route are Core-owned, GPS REST Tracking-owned, WSS Core. Verify different accounts cannot access each other's booking/topic. Verify logs lack secrets and customer GPS payloads.
- Test Redis and backend restart/failure recovery; DB must remain authoritative for assignments, not cache. Refresh live workers and sessions; validate active booking rehydration. A restart that loses assignment state is a launch blocker.
- Existing high-volume scripts use synthetic unauthenticated IDs, so don't use them for production-like results. Use tests/load/railway_tracking.js with an untracked JSON array of distinct pre-seeded authorized ON_THE_WAY bookings and worker/customer JWT pairs and coordinates far from destination. Example local only: CONFIRM_ISOLATED_STAGING=YES WORKERS=100 TRACKING_BASE=https://<staging-tracking>/api/v1 CORE_WS=wss://<staging-core>/ws FIXTURES_FILE=./fixtures.local.json k6 run tests/load/railway_tracking.js. Start at 100, then 500 and 1000 after review; larger tiers only with cost approval. The GPS loop targets 10s; WS checks receipt and measures only available server timestamps; measure missing/dropped frames, p50/p95/p99, Redis commands/latency, CPU/RAM, DB, booking races, and sustained/reconnect load separately. Mock paid external integrations. Never use live customer credentials or database.
- P95 targets: booking <500 ms, GPS <200 ms, delivery <1s after ingest, error <0.1%, no unauthorized subscriptions or duplicate assignment. These are targets only. QA report must distinguish actual measured results and untested items.

## Cost planning (not a measured bill)
Initially Core ~1 GB, Tracking ~0.5–1 GB, Redis ~0.256–0.512 GB; use service metrics before raising limits. One replica each, set spend alerts, keep below user budget where feasible. Core may need >1GB if heap/metaspace/direct/native memory usage requires; Redis memory limits must leave process/persistence overhead. For example ~2.5 GB average RAM + 0.5 average vCPU = $35/month before egress/storage/taxes at $10/GB and $20/vCPU planning rates; staging running in parallel costs extra. Supabase, Maps, OTP, payments and paid upgrades separate. Validate current Railway pricing before purchase.

## Production and rollback (approval required)
- No change to AWS, DNS, Upstash or existing production database during staging. No paid resources unless approved.
- After every launch gate passes, take verified backup of database and required Redis durable state. Inventory all Redis keys/TTLs, classify durable vs ephemeral. Drain active bookings or schedule maintenance; stop AWS writers, scheduler/dispatch and payment jobs before enabling Railway writer set. Never run independent Redis locks against the same production DB.
- Reconstruct authoritative active assignment state from DB using existing recovery mechanisms and fresh worker heartbeats. Do not copy old GPS, expired online state, rate-limits or locks blindly. If code cannot safely rehydrate active bookings, require all jobs drained before cutover. Verify Redis restart behavior in stage. Restore durable keys selectively with original TTL and source/destination validation only if necessary.
- Production project/environment must have independent Redis and production secrets, one active Core and Tracking and no staging data. Disable auto deployment until explicit launch approval. Enable production API domains and route frontends and DNS only after approval. Keep prior deployment and client version rollback path. Freeze new bookings when switching writers.
- Rollback: stop Railway writers/schedulers, reconcile database records created after cutover (shared authoritative DB, no destructive restore), invalidate stale Upstash state, rebuild active assignments from DB, require fresh heartbeats/GPS, restart AWS with validated Redis and switch routing back. If active bookings cannot recover safely, pause and resolve before restoring traffic. Never restore pre-cutover DB snapshot over new bookings or copy Redis locks blindly.
- Watch for at least 48–72 hours; require explicit approval before decommissioning EC2/EBS/DNS or Upstash.
