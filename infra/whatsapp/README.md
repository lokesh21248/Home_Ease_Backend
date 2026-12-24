# HomeEase admin WhatsApp OTP trial

This module is intentionally **admin-only, disabled by default and isolated from login, booking PINs, and tracking**. It delivers a six-digit real test message through a dedicated Baileys sender and verifies it using existing Core Redis. A successful verification never issues a JWT or changes a user account. For production authentication, design the official Meta template-based flow separately.

The client uses the flat `number` + `text` request contract verified against Evolution API release 2.3.8. The example pins that published image tag; review security updates and verify newer versions against the contract before changing it. The upstream README says v2.4+ requires activation; this is not a license bypass. If upgrading, complete official activation through the manager, and check provider security and API compatibility first. Pairing in this module supports Baileys only, not Meta Cloud API. Baileys can be suspended; use a dedicated authorized test number, not the company's primary number.

## Deploy the optional gateway on the EC2 host

1. Keep the gateway separate from the existing HomeEase production Compose project. Confirm the host has memory and disk capacity for a Node service, PostgreSQL and Redis. Do not expose Evolution API to the public Internet.
2. Store a **private** file outside the repository, such as `/etc/homeease/whatsapp-gateway.env`, with mode 0600 and three different random hex strings generated with `openssl rand -hex 32`:

   ```dotenv
   EVOLUTION_API_KEY=<random-hex>
   EVOLUTION_DB_PASSWORD=<different-random-hex>
   EVOLUTION_REDIS_PASSWORD=<different-random-hex>
   ```

   Hex avoids URL escaping issues in the Compose database/Redis connection strings. Never commit actual values. If running a newer activated release, set its approved key according to Evolution's licensing documentation and validate compatibility before updating the image.
3. For Core running under systemd on the same host, start the gateway in its own project:

   ```bash
   docker compose --env-file /etc/homeease/whatsapp-gateway.env -p homeease-whatsapp -f infra/whatsapp/compose.yml config --quiet
   docker compose --env-file /etc/homeease/whatsapp-gateway.env -p homeease-whatsapp -f infra/whatsapp/compose.yml up -d
   ```

   For Core running under Docker, identify its network with `docker inspect homeease-backend --format '{{json .NetworkSettings.Networks}}'` (adjust actual container name). Add `HOME_EASE_CORE_NETWORK=<actual-network>` to the private gateway env file and run the same commands with an additional `-f infra/whatsapp/compose.core-network.yml`. The external network must exist before starting the isolated gateway project.

   The two backing stores have separate credentials and persistent volumes, and no public ports. The API is bound to loopback port 8085 and optionally reachable by Core on the existing Docker network. Do not open port 8085 on the AWS security group or add public Nginx routes. A manager UI, if needed for activation, should be reached privately over an SSH tunnel, following the provider's guide.
4. Verify the gateway is running (`docker compose ... ps`), review resource consumption, and check the provider version. Do not paste raw provider logs containing message content or credentials.

## Enable the Core module

Add these values to the existing **Core** environment file only (the repo root private .env for Docker, or the EnvironmentFile of homeease-core.service for systemd). This is not the admin browser's Vite env:

```dotenv
EVOLUTION_TEST_ENABLED=true
EVOLUTION_API_URL=http://127.0.0.1:8085
EVOLUTION_API_KEY=<same-gateway-api-key>
EVOLUTION_INSTANCE_NAME=homeease-otp-test
EVOLUTION_OTP_HMAC_SECRET=<new-independent-32-byte-random-hex>
EVOLUTION_TEST_ALLOWED_PHONES=<authorized-Indian-test-mobile-number-with-91-prefix>
```

For Docker Core use `EVOLUTION_API_URL=http://homeease-evolution-api:8080` with the network overlay. Keep the API URL private and never point at an untrusted provider. Multiple **authorized** numbers can be added comma-separated. Configure the server values first; there is no browser-based secret editor or arbitrary URL input. The feature is fail-closed if config is incomplete.

After the existing backend CI and frontend build pass, deploy the two pull requests using the normal HomeEase deployment workflow (do not change customer or worker auth). Restart/recreate Core as appropriate to load env variables. For immediate rollback set `EVOLUTION_TEST_ENABLED=false` and restart Core; the existing login and booking flows are untouched. Stop the gateway separately if needed, without deleting volumes.

## Admin testing

- Sign in with a valid signed ADMIN JWT (legacy raw UUID authentication is rejected).
- Open **HomeEase Admin → WhatsApp OTP**.
- Refresh status, create/connect sender, scan the QR with the dedicated WhatsApp account's Linked devices menu, and refresh until Connected.
- Enter a different allowlisted, consenting Indian recipient number. Send the test. The gateway acknowledgement is reported as **Submitted**, not confirmed delivery.
- Read the code from the actual receiving device and enter it. Confirm Verified, then try replay, wrong code, expiry, and cooldown. Test disconnect and restore service. Check logs for masked identifiers and confirm no OTP/secret leakage. Do not pass live tests on the basis of a mocked response.
- Admin endpoints: `GET /api/v1/admin/whatsapp-otp/status`, `POST /connect`, `POST /send`, `POST /verify` relative to that path. All are restricted to signed admins.
- The Redis challenge is HMAC protected, bound to admin and recipient, expires in five minutes, and is atomically consumed or locked after five incorrect attempts. Resending is limited per recipient (60 seconds) and per admin (20/day) plus globally (40/day). Rate-limit failures are fail-closed.
- No automatic provider retries (delivery may have happened if a request times out). An actual receipt must be manually verified. Admin event history is session-local; backend logs record masked audit outcomes. The separate gateway necessarily receives the message body; storage is minimized, but its logging/retention must be independently checked before sending actual user OTPs.
