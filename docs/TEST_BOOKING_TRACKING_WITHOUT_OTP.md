# HomeEase Booking + Live Tracking QA (no OTP screen)

This runbook books **without customer sign-in** and uses an existing worker identity. The customer app receives a credential for that one booking. It does not disable JWT verification, booking ownership, worker authorization or STOMP topic checks. Do not deploy the QA profile on the production EC2 server.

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
2. Start the backend with a disposable PostgreSQL/Redis setup and confirm its health. Point both apps' `.env` URLs at it. Leave `EXPO_PUBLIC_CUSTOMER_AUTH_ENABLED` unset in the Customer App.
3. Open the Customer App **Booking Summary**, enter a customer name and 10-digit contact number, select an actual service address and **COD**. The app sends `POST /api/v1/guest/bookings` with no sign-in, then uses the returned booking-scoped credential for status, PIN, tracking and cancel. Do not print or share it. Customer contact details are not proof of ownership of the real phone number; this is a test-only guest customer. (`POST /api/v1/auth/guest-session` remains for older app builds.)
4. Use an already enrolled test worker on the Worker Android app (with valid worker credentials and service/pincode eligibility). Guest sessions do **not** replace worker authentication.
5. Verify in order: booking ID -> assigned request on worker -> accept -> ON_THE_WAY -> first real GPS accepted -> subsequent Redis latest GPS -> authorized booking-specific STOMP MESSAGE -> blue road route and ETA -> ARRIVED -> customer PIN -> IN_PROGRESS -> COMPLETED.
6. Preserve screenshots, timestamps, booking ID and privacy-redacted backend logs. If no phones are attached, label the device steps **NOT VERIFIED**, not PASS.

## C. Troubleshooting and expected error classification

- `503 GUEST_BOOKING_DISABLED`: staging is not configured for guest booking; never switch on the production profile.
- `503 GUEST_UNAVAILABLE`: Redis/rate limiter unavailable; fix the test infrastructure.
- `429`: hourly limits (5 bookings per mobile number, 20 per client address, 60 slot holds per client address; older builds: 20 guest sessions per address). Do not bypass them.
- `401` or `403` after booking: the app must send that booking's own credential. It opens no other booking, and it is lost if app data is cleared.
- No worker offer: inspect online Redis presence, selected sub-services, pincode, distance, active/scheduled conflicts and assignment logs.
- No map movement: verify authenticated Tracking API POST, Redis persistence, STOMP booking topic subscription and genuine GPS freshness.
- Straight line / no ETA: inspect Google Routes API key/config and route response in the environment; automated stub tests do not prove real provider readiness.

**Release rule:** never infer real-device production readiness from mock GPS, static tests, CI green, a WebSocket 101 response, or simulated routes.
