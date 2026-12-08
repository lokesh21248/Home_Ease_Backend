-- Rollback V31: Worker Wallet Withdrawal Metadata, Notification/Language Preferences & Support Tickets

DROP TABLE IF EXISTS worker_support_tickets;

ALTER TABLE worker_payout_batches
    DROP COLUMN IF EXISTS requested_by_user_id,
    DROP COLUMN IF EXISTS payout_method,
    DROP COLUMN IF EXISTS bank_ifsc,
    DROP COLUMN IF EXISTS bank_account_no;

ALTER TABLE workers
    DROP COLUMN IF EXISTS sms_updates_enabled,
    DROP COLUMN IF EXISTS sound_alerts_enabled,
    DROP COLUMN IF EXISTS push_notifications_enabled,
    DROP COLUMN IF EXISTS preferred_language;
