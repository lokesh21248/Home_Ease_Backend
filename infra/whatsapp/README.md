# HomeEase production WhatsApp login

The isolated Evolution/Baileys admin OTP trial is retired from the application.
The existing Render Blueprint and optional Compose files are historical trial
infrastructure, not used by production login. Do not deploy them for public login.
Delete or suspend the test resources separately only if no longer needed; never
reuse their API key for the production Meta sender.

## Activate official WhatsApp Cloud API

1. Create a Meta business app with WhatsApp access and register the dedicated
   business sender. Set up a system user token with whatsapp_business_messaging
   permission and access to the sender.
2. Create an approved AUTHENTICATION template with a COPY_CODE button, requested
   security recommendation and five-minute expiry. Choose the approved language.
3. Configure the Core service runtime secrets (not the admin Vite or Expo apps,
   not GitHub source; use the actual deployed Core container environment):

```dotenv
WHATSAPP_AUTH_ENABLED=false
WHATSAPP_AUTH_HMAC_SECRET=<openssl rand -hex 32>
WHATSAPP_META_PHONE_NUMBER_ID=<Meta phone number ID>
WHATSAPP_META_ACCESS_TOKEN=<system user access token>
WHATSAPP_META_GRAPH_VERSION=<supported Meta Graph API version, e.g. vXX.0>
WHATSAPP_META_TEMPLATE_NAME=<approved authentication template name>
WHATSAPP_META_TEMPLATE_LANGUAGE=en
WHATSAPP_AUTH_DAILY_LIMIT=500
```

4. Configure trusted ingress rate limiting on /api/v1/auth/whatsapp/send and
   /api/v1/auth/whatsapp/verify (and the legacy /api/auth alias). Limit request
   frequency per real client IP at the proxy; do not trust arbitrary forwarded
   headers. Ensure no request bodies or authorization headers are logged. Use a
   shared authenticated private Redis instance, no eviction of active challenges.
5. Deploy Core and check the status endpoint; with the flag false it must report
   available=false. Deploy mobile code after Core. Enable only after the template,
   token, sender, Redis connectivity, rate limiting and provider budget are
   verified. Scope the first real device trial to owned numbers, then roll out.

## API

- GET /api/v1/auth/whatsapp/status: { available: boolean } (configuration readiness, not delivery status).
- POST /api/v1/auth/whatsapp/send: { phoneNumber, consent: true }.
  Returns otpId, status SUBMITTED, expiresInSeconds and resendAfterSeconds.
- POST /api/v1/auth/whatsapp/verify: { phoneNumber, otpId, otpCode }.
  Returns the same authenticated JWT envelope as the existing SMS flow.

Codes are six cryptographically random digits, HMAC protected in Redis, expire
after five minutes, have five failed attempts, and are consumed atomically once.
A resend invalidates the previous challenge. Send is limited to one per minute,
five per phone per hour, and a configurable global 24-hour quota. Failures do not
mint JWTs. Provider submission does not prove delivery; do not silently resend
or fall back. Users can choose SMS explicitly. Cost and message delivery are
subject to Meta policies and billing. Never log or store raw OTPs.

## Verification and rollback

CI runs unit and private TLS Redis live tests (mock Meta transport, no real
messages). Before enabling, test fresh and existing customers/workers, new worker
onboarding, SMS fallback, duplicate/replayed/expired OTPs, concurrent requests,
provider errors, Redis outages, and booking/tracking on physical devices.
Set WHATSAPP_AUTH_ENABLED=false and redeploy Core to roll back WhatsApp without
changing SMS or existing booking/tracking sessions. The retired admin test
endpoint must no longer be routed, and remove old trial credentials/overlays
from the server without deleting unrelated infrastructure.
