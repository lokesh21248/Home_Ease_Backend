# Admin-only synthetic Hyperswitch UPI smoke test

This is not an online booking payment integration. It persists only sandbox fixture IDs, webhook receipt metadata and provider observations. It does not persist a real Payment, reserve a slot, dispatch a worker, credit earnings, debit a wallet or send a real bank payout.

## Staging configuration (not enabled by default)

Use a separate staging deployment, a dedicated sandbox merchant and test-only processor credentials. Never set these variables in the production EC2 environment. Activate the Spring profile `payment-sandbox` alongside the existing staging profile (not prod or production). Configure the following in the staging secret manager:

- `HOMEEASE_PAYMENT_SANDBOX_ENABLED=true`
- `HOMEEASE_PAYMENT_SANDBOX_API_KEY`: Hyperswitch sandbox API key
- `HOMEEASE_PAYMENT_SANDBOX_MERCHANT_ID`: sandbox merchant ID
- `HOMEEASE_PAYMENT_SANDBOX_PROFILE_ID`: dedicated sandbox business profile ID; configure only a UPI Intent test connector.

All admin endpoints require ADMIN authentication. The optional webhook is separately signature-authenticated. Without both the profile and enabled flag, controller is absent. Transport hardcodes the hosted sandbox URL and rejects redirects.

## Test sequence
After migration V34, choose a fresh synthetic UUID. Existing pre-V34 fixtures are not registered and cannot be retrieved by these endpoints. Use that same UUID for every request and retry. Never use a real booking ID. 
- POST /api/v1/admin/payment-sandbox/fixtures/{fixtureId} creates a fixed INR 10 payment intent with UPI Intent allowed.
- Open the returned checkoutUrl only if present. The allowlist deliberately rejects alternative/custom hosted domains; verify the actual provider path before widening the allowlist.
- GET /api/v1/admin/payment-sandbox/fixtures/{fixtureId} retrieves current provider evidence. Only a matching merchant, profile, payment ID, currency, amount, captured amount, method and status can return capturedVerified=true.
- POST /api/v1/admin/payment-sandbox/fixtures/{fixtureId}/refund requests one full synthetic refund after verified capture, using a deterministic provider refund ID. If a request times out or is rejected as a duplicate, retrieve refund status rather than generating a new ID.
- GET /api/v1/admin/payment-sandbox/fixtures/{fixtureId}/refund retrieves the refund; pending is not success.

Use only synthetic test payment methods provided by the sandbox connector. Do not enter real card, bank or UPI account information. The amount shown is synthetic, not a real debit.

## Optional webhook and reconciliation (Phase 3)

In the same **isolated staging** deployment, configure:
- `HOMEEASE_PAYMENT_SANDBOX_WEBHOOK_ENABLED=true` (default off and requires base sandbox flag)
- `HOMEEASE_PAYMENT_SANDBOX_WEBHOOK_HASH_KEY`: at least 32 bytes; separate sandbox profile's payment_response_hash_key, not the API key.
- Configure the sandbox profile webhook URL to the staging host's HTTPS `/api/v1/payments/webhooks/hyperswitch-sandbox`. Do not route production traffic to it.

The receiver validates the exact request bytes with HMAC-SHA512 before parsing, bounds the request to 64 KiB, requires the configured merchant/profile and registered synthetic fixture identity, and validates refund identity. It stores event ID, type, fixture reference, receipt time and SHA-256 of the bytes, not the raw body or customer data. A duplicate ID with identical hash receives 204; changed bytes for an existing ID receive 409 and need operator review. Database failures return 503 for retry. Non-fixture signed events are ignored; a synthetic fixture with no registration returns 404. A missing/mismatched profile is deliberately rejected, so confirm the actual provider schema in staging.

Signed events are only wake-up signals. They cannot change bookings or credit wallets. Reconciliation requires an ADMIN to:
- POST /api/v1/admin/payment-sandbox/fixtures/{fixtureId}/reconcile — fresh payment retrieve and evidence validation, append the observation.
- POST /api/v1/admin/payment-sandbox/fixtures/{fixtureId}/refund/reconcile — fresh payment + refund retrieval, append verified refund observation.
- GET /api/v1/admin/payment-sandbox/fixtures/{fixtureId}/history — latest 100 receipts and 100 append-only observations for the same fixture and configured scope.

Observations are historical, not an authoritative current payment status. Never infer final settlement from the latest receipt or an earlier observation; fetch current provider evidence. There is no automated worker or real booking ledger update. Use synthetic data only. Review retention/deletion of staging fixture audit rows after QA.

Official webhook contract: https://github.com/juspay/hyperswitch-docs/blob/main/integration-guide/webhooks.md

## Release blockers
Actual merchant API compatibility, payment link routing to Android, real booking/payment state transitions, cancellation/slot expiry, automated provider reconciliation, user-level authorization and production payout controls are not implemented here. The existing legacy completion code marks payment SUCCESS when a job completes; it must be separated from verified online capture before enabling an online payment method. Legacy Razorpay webhook updates likewise require separate amount/currency, event idempotency and monotonic-state audit. Do not attach synthetic sandbox evidence to real booking or financial records. No live payments, funds or payout calls were made. If the provider returns a different schema or missing amount/profile/method, the verification fails closed.

## Tests
The standalone SandboxPaymentEvidenceCheck ran with 26 passing assertions under Java 21 source/target 17, without network access. SandboxPaymentAdminControllerTest exercises mocked provider create, retrieve and refund behavior in Maven CI. Full CI is required before review.

Official API examples: https://api-reference.hyperswitch.io/v1/payments/payments--create ; https://api-reference.hyperswitch.io/v1/payments/payments--retrieve ; https://api-reference.hyperswitch.io/v1/refunds/refunds--create .

## Phase 4: payment release lock and offline lifecycle regression

Until a real merchant sandbox and physical-device verification are completed, the
booking creation services (instant, scheduled and cart checkout) accept COD only.
Guest checkout remains COD only. The separate admin synthetic fixture remains
available only with its existing sandbox profile/flags. The legacy Razorpay
webhook aliases are denied by Spring Security; only the exact sandbox callback
POST is publicly reachable, and that handler still requires a valid signature.

Worker withdrawals and admin batch payout submissions fail with HTTP 503 before
any ledger debit, payout batch creation or synthetic success. Wallet history and
COD flows remain available. Prior payout rows are not changed or certified by
this lock: reconcile historical INITIATED/SUCCESS rows against actual bank
evidence separately. Do not lift the lock via configuration; a reviewed change
with verified payment and payout providers is required.

A combined regression runs against embedded PostgreSQL V34 with a mocked
provider: fixed INR 10 fixture creation, pending status, blocked premature refund,
invalid and duplicate signed callbacks, fresh capture reconciliation, pending
refund and successful refund reconciliation. This is offline integration
coverage, not proof of provider sandbox or Android checkout compatibility.

The live sandbox release gate requires dedicated test credentials configured
outside Git, an isolated staging application/database and access to Android
devices. Run the documented smoke test there, including real provider callbacks,
and compare admin receipt and observation history. Do not use production
credentials, merge for deployment, or enable real payments or withdrawals as a
result of offline CI alone.
