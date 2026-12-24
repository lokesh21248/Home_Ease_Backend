# Admin-only synthetic Hyperswitch UPI smoke test

This is not an online booking payment integration. It does not persist a Payment, reserve a slot, dispatch a worker, credit earnings, debit a wallet or send a real bank payout.

## Staging configuration (not enabled by default)

Use a separate staging deployment, a dedicated sandbox merchant and test-only processor credentials. Never set these variables in the production EC2 environment. Activate the Spring profile `payment-sandbox` alongside the existing staging profile (not prod or production). Configure the following in the staging secret manager:

- `HOMEEASE_PAYMENT_SANDBOX_ENABLED=true`
- `HOMEEASE_PAYMENT_SANDBOX_API_KEY`: Hyperswitch sandbox API key
- `HOMEEASE_PAYMENT_SANDBOX_MERCHANT_ID`: sandbox merchant ID
- `HOMEEASE_PAYMENT_SANDBOX_PROFILE_ID`: dedicated sandbox business profile ID; configure only a UPI Intent test connector.

All endpoints require ADMIN authentication. Without both the profile and enabled flag, controller is absent. Transport hardcodes the hosted sandbox URL and rejects redirects.

## Test sequence
Choose a fresh synthetic UUID. Use that same UUID for every request and retry. Never use a real booking ID. 
- POST /api/v1/admin/payment-sandbox/fixtures/{fixtureId} creates a fixed INR 10 payment intent with UPI Intent allowed.
- Open the returned checkoutUrl only if present. The allowlist deliberately rejects alternative/custom hosted domains; verify the actual provider path before widening the allowlist.
- GET /api/v1/admin/payment-sandbox/fixtures/{fixtureId} retrieves current provider evidence. Only a matching merchant, profile, payment ID, currency, amount, captured amount, method and status can return capturedVerified=true.
- POST /api/v1/admin/payment-sandbox/fixtures/{fixtureId}/refund requests one full synthetic refund after verified capture, using a deterministic provider refund ID. If a request times out or is rejected as a duplicate, retrieve refund status rather than generating a new ID.
- GET /api/v1/admin/payment-sandbox/fixtures/{fixtureId}/refund retrieves the refund; pending is not success.

Use only synthetic test payment methods provided by the sandbox connector. Do not enter real card, bank or UPI account information. The amount shown is synthetic, not a real debit.

## Release blockers
Actual merchant API compatibility, payment link routing to Android, webhook event inbox persistence and deduplication, booking/payment state transitions, cancellation/slot expiry, reconciliation, user-level authorization and production payout controls are not implemented here. No live payments, funds or payout calls were made. If the provider returns a different schema or missing amount/profile/method, the verification fails closed.

## Tests
The standalone SandboxPaymentEvidenceCheck ran with 26 passing assertions under Java 21 source/target 17, without network access. SandboxPaymentAdminControllerTest exercises mocked provider create, retrieve and refund behavior in Maven CI. Full CI is required before review.

Official API examples: https://api-reference.hyperswitch.io/v1/payments/payments--create ; https://api-reference.hyperswitch.io/v1/payments/payments--retrieve ; https://api-reference.hyperswitch.io/v1/refunds/refunds--create .
