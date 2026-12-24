# Hyperswitch sandbox foundation (not enabled)

This branch introduces an isolated Java transport and offline checks, not a booking payment rollout. No production keys, endpoint configuration, database migration, provider registration, SDK, or live payout is included. No API controller calls this class.

## Upstream review
- https://github.com/juspay/hyperswitch/blob/main/config/docker_compose.toml lists INR/IN UPI intent filters for PhonePe and Paytm. Razorpay lists UPI collect only in that configuration; https://github.com/juspay/hyperswitch/issues/13309 notes skipped unsupported intent and deprecated collect. Check a pinned release and merchant-specific eligibility before choosing PhonePe or Paytm.
- https://api-reference.hyperswitch.io/introduction specifies the cloud sandbox origin; https://github.com/juspay/hyperswitch-docs/blob/main/about-hyperswitch/sdk-payment-flows.md describes hosted payment links. The request builders need actual sandbox contract testing with merchant-specific configuration.
- https://github.com/juspay/hyperswitch-docs/blob/main/integration-guide/webhooks.md specifies HMAC-SHA512 over raw bytes, hexadecimal X-Webhook-Signature-512, merchant_id and event_id. A valid signature alone is not authorization to credit a booking.
- Open source does not provide UPI acquiring, merchant onboarding or free bank payouts.

## HomeEase audit findings
- Existing PaymentWebhookController accepts requests without signature when its Razorpay secret is unset. It also does not compare the amount and currency and catches processing exceptions before returning OK. Harden with fail-closed verification, locked transactions, terminal state protection and retry semantics before enabling any online checkout.
- BillingEngine sets Payment status SUCCESS when calculating settlement. Keep COD behavior but separate authoritative online capture from service completion and settlement; do not credit a wallet on a redirect or screenshot.
- WorkerWalletAndSupportService already maintains a ledger and withdrawal batch. A request is queued; it is not evidence of completed bank transfer. Existing idempotency lookup must be scoped to worker and amount.
- Customer summary offers UPI, card, net banking and wallet; guest checkout is COD only. Backend PaymentMode does not currently include WALLET. Do not enable another live online option until verified booking gating is implemented.
- Admin Module09Financials supports status override; prevent override from treating an online provider payment as verified. Display provider capture, refund and payout independently.

## Isolated code
HyperswitchSandboxClient only targets https://sandbox.hyperswitch.io, refuses redirects, validates exact paisa amounts within a synthetic cap, uses deterministic synthetic IDs, and implements raw webhook HMAC comparison. It is not a bean and exposes no endpoints. The refund transport is package-private until verified retrieval, ownership, refund idempotency and a durable record exist. Test key placeholders are not credentials.

## Remaining integration gates
1. Obtain sandbox-only merchant API key, hash key, and sandbox PhonePe/Paytm connector credentials via the approved dashboard; store in a staging secret manager only. Route sandbox tests to a separate database with synthetic bookings.
2. Implement a pending-payment booking intent, price/version snapshot, unique payment attempt IDs and atomic DB transitions. Dispatch only after provider-confirmed capture; preserve COD, scheduled slot expiry and guest policy.
3. Implement verified webhook inbox with unique merchant/event ID, authoritative payment retrieval, matching ID/amount/INR/merchant, stale event protection, retryable failure status and event audit. Never return secrets or raw gateway payloads to clients.
4. Expo hosted checkout: open the server-provided allowlisted HTTPS URL using an approved external browser flow. Refresh from backend on foreground or cancellation; no trust in return URL success. Test PhonePe/GPay on Android with connector sandbox support.
5. Refund only against a captured attempt; implement durable idempotency, total refund cap, reconciliation, and ledger reversal rules. Worker balance credits require completed service and verified settlement; payout reserve/release and completion must be based on provider verification.
6. Admin read-only reconciliation of payment attempts and refund/payout status; authorized actions with audit and no arbitrary online status override.
7. Run the full Maven, app and integration suites, then test two physical Android devices. Do not merge or deploy this draft as a complete payment integration.

## Offline verification
Run `mvn -B -Dtest=HyperswitchSandboxClientTest test` from the backend root. The standalone check also runs without Maven/JUnit when compiled with a Java 17+ JDK. Local execution compiled with Java 21 using source/target 17 and passed 17 assertions, no gateway/network calls. Full Maven CI and live sandbox checks remain outstanding.
