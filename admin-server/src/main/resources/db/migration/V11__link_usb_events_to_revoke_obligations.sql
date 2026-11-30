ALTER TABLE usb_events
    ADD COLUMN revoke_obligation_id UUID UNIQUE REFERENCES policy_revoke_obligations(id);
