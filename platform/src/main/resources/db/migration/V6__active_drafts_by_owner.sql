CREATE INDEX active_drafts_by_owner ON assistant_drafts(owner_name,confirmed,expires_at,draft_id);
