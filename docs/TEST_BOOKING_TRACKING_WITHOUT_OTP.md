# HomeEase Booking + Live Tracking QA (no OTP screen)

This runbook uses the **existing guest CUSTOMER session** and existing worker identity. It does not disable JWT verification, booking ownership, worker authorization or STOMP topic checks. Do not deploy the QA profile on the production EC2 server.

## A. Automated full-lifecycle test — no phone verification

The backend already includes `FullApplicationBookingFlowPostgresTest`. It provisions a temporary PostgreSQL database and mock Redis, creates dedicated synthetic customer/worker identities with real JWTs, and exercises HTTP booking -> dispatch -> worker offer -> accept -> start travel -> location -> arrival -> customer PIN -> completion. It is **not** a physical-phone or live-cloud verification.

In the backend repository:

```powershell
mvn -B test "-Dtest=FullApplicationBookingFlowPostgresTest,GuestSessionControllerTest"
mvn -B test "-Dtest=!BookingKafkaIntegrationTest"
mvn -B -f homeease-tracking-service/pom.xml test
```

For mobile code checks in each separate app:

```powershell
npm run test:tracking
npx tsc --noEmit
npx expo lint
```

The live multi-service test `LiveDualServiceTrackingUpstashStompLiveTest` also exists but intentionally requires `REDIS_URL` and `REDIS_LIVE_ALLOW_SHARED_KEYS=true`; it is not run by default. Run it **only** against an isolated Redis instance with no production data, after building the tracking JAR. Its route provider uses an HTTP stub, not live Google Routes.

## B. Real two-phone QA without typing an OTP

**Only on a private dev/staging backend and database**:

1. Use `SPRING_PROFILES_ACTIVE=dev`; the dev YAML sets `homeease.auth.guest-booking-enabled=true`. Never run `dev` with `prod`; do not reuse production DB credentials or Redis keys.
2. Start the backend with a disposable PostgreSQL/Redis setup. Confirm its health and a successful `POST /api/v1/auth/guest-session` request; check that the response has a guest `g:` marker, a JWT and role CUSTOMER. Do not print or share the returned JWT.
3. Open the Customer App **Booking Summary**, enter a customer name and 10-digit contact number, select an actual service address and **COD**. The app calls `ensureGuestSession()` and submits the booking through existing protected endpoints. Customer contact details are not proof of ownership of the real phone number; this is a test-only guest customer.
4. Use an already enrolled test worker on the Worker Android app (with valid worker credentials and service/pincode eligibility). Guest sessions do **not** replace worker authentication.
5. Verify in order: booking ID -> assigned request on worker -> accept -> ON_THE_WAY -> first real GPS accepted -> subsequent Redis latest GPS -> authorized booking-specific STOMP MESSAGE -> blue road route and ETA -> ARRIVED -> customer PIN -> IN_PROGRESS -> COMPLETED.
6. Preserve screenshots, timestamps, booking ID and privacy-redacted backend logs. If no phones are attached, label the device steps **NOT VERIFIED**, not PASS.

## C. Troubleshooting and expected error classification

- `503 GUEST_BOOKING_DISABLED`: staging is not configured for guest booking; never switch on the production profile.
- `503 GUEST_UNAVAILABLE`: Redis/rate limiter unavailable; fix the test infrastructure.
- `429 GUEST_RATE_LIMITED`: 20 guest sessions per remote IP per hour; do not bypass limits.
- `401` on booking: the guest token must be stored and sent as an authorized CUSTOMER bearer token.
- No worker offer: inspect online Redis presence, selected sub-services, pincode, distance, active/scheduled conflicts and assignment logs.
- No map movement: verify authenticated Tracking API POST, Redis persistence, STOMP booking topic subscription and genuine GPS freshness.
- Straight line / no ETA: inspect Google Routes API key/config and route response in the environment; automated stub tests do not prove real provider readiness.

**Release rule:** never infer real-device production readiness from mock GPS, static tests, CI green, a WebSocket 101 response, or simulated routes.
