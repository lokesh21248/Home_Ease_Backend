# HomeEase geospatial improvements — safe pilot

## Scope and guarantees

All production behavior defaults to the existing paths. No database migrations, new endpoints, mobile
app changes, Redis key changes, booking/offer selection changes, PIN behavior changes, or deployment
changes are required. Google Routes remains the only authoritative road route / ETA; Redis GEO,
presence, eligibility, distance, pincode, schedule, locking and allocation remain authoritative.

| Environment variable | Default | Scope when enabled |
| --- | --- | --- |
| NEARBY_WORKERS_H3_ENABLED | false | H3 resolution 13 partition for the existing short-lived nearby-worker **preview** cache; existing radius, service and TTL keys retained |
| ARRIVAL_ENHANCED_ENABLED | false | conservative automatic arrival, only ON_THE_WAY and assigned worker; manual arrival unchanged |
| OSRM_PILOT_ENABLED | false | sampled, asynchronous route comparisons with Google Routes (successful uncached Google requests only) |
| OSRM_PILOT_BASE_URL | empty | trusted private OSRM origin, e.g. http://osrm:5000 (no public demo URL) |
| OSRM_PILOT_SAMPLE_PERCENT | 5 | stable percentage of booking IDs, 0–100 |
| OSRM_PILOT_MIN_INTERVAL_MS | 1000 | shared per-process throttle, minimum 1 second; one background worker, no queued requests |
| OSRM_PILOT_MATCH_ENABLED | false | additionally evaluate up to five recent accepted raw fixes with OSRM Match (requires OSRM_PILOT_ENABLED) |

H3 is a real hexagonal spatial cache index, not a replacement for the Redis GEO candidate index.
A preview cache hit may share approximate distances within a small cell, as before. The H3 library
loads only if the flag is on and the cache is enabled; native loading/index errors fall back to existing
rounded coordinate keys. No H3-based candidate exclusions. H3 can be extended later to zone aggregation
without changing booking eligibility.

The current core Dockerfile uses Alpine (musl); the H3 Linux JNI library links against glibc. For a
Docker staging build set `H3_GLIBC_COMPAT=true` in the Compose environment before building the
backend; the optional build argument installs Alpine's gcompat layer. Leave it false for unchanged
images. The layer is not yet verified in the actual production container: on first preview request
look for `H3 preview cache active at resolution 13`; a warning means the old cache is active instead.
If native loading still fails, use a tested glibc-based runtime in staging or leave H3 disabled.
Do not switch production images merely to enable a pilot.

Enhanced automatic arrival requires a numerical accuracy radius contained within the configured
75 m default fence, three or more increasing fresh fixes, configured dwell, slow movement, no
inter-fix gap over 25 s, maximum fix age 30 s, and matching assigned worker identity. Unknown or
weak accuracy does not confirm arrival. A new worker or destination resets the streak. Under the
existing DB booking row lock, assignment and destination are rechecked before the normal ARRIVED
transition. A 10-second cadence usually needs at least 20 seconds of good observations. It does not
assert GPS can identify a particular apartment. The existing manual arrival and PIN checks remain.

OSRM is an **observational** pilot. It cannot supply fake or snapped customer positions, alter ETA,
assign a worker, or trigger arrival. The Match API reports confidence and matched fraction only.
Route comparison uses the absolute distance difference and, when available, Google's **static**
duration rather than comparing traffic-aware ETA to static OSRM. No API keys, raw coordinates, IDs or
upstream URLs in metrics. Traces are in memory (up to 500 sampled bookings, 3–5 fresh points),
pruned on subsequent observations, and cleared on service shutdown. Do not send live customer
addresses to external demos; deploy an operator-controlled private OSRM service using the approved
regional OSM data/profile, and restrict its access/log retention. Configure ingress and network
allowlists; no public route endpoint is provided by this change.

## Rollout

1. Merge only after CI passes. Deploy with all flags false and verify existing backend health/Redis
   readiness, instant booking, scheduled booking, safe worker assignment, on-the-way, customer
   location timestamps, manual and automatic arrival, PIN, start, complete, cancel and reassignment.
2. In staging with dedicated test workers and synthetic addresses enable H3 only. Verify nearby
   preview counts, radius boundaries, service/pincode filtering and Redis discovery fallback.
3. Keep Google Routes live. Set a private OSRM URL, enable the route pilot with 5% sampling
   (100% for the isolated test customer cohort), then enable Match. Confirm metrics, no public egress,
   no route response changes, and that OSRM timeout or shutdown never blocks customer tracking.
4. Enable enhanced arrival in staging and test an actual two-device journey with successive GPS
   fixes 10 seconds apart. Check poor accuracy, stale and duplicate fixes, drive-bys, address change,
   cancellation and worker reassignment. Verify manual arrival still works and PIN is issued once.
5. Only after staging and device evidence, independently enable flags in production as appropriate.
   Review these Actuator/Micrometer metrics (no booking labels):
   - homeease.osrm.pilot.route.success / failure
   - homeease.osrm.pilot.match.success / failure
   - homeease.osrm.pilot.dropped
   - homeease.osrm.pilot.distance.delta.meters
   - homeease.osrm.pilot.static.duration.delta.seconds
   - homeease.osrm.pilot.match.confidence / fraction

Rollback: set any corresponding flag to false and restart just the existing core service. No schema
or Redis migration rollback needed. An OSRM endpoint is not provisioned by this change, and the
pilot must be disabled until a trusted endpoint is available. Re-evaluate based on measurements
before making OSRM authoritative or replacing the existing worker matching machinery.
