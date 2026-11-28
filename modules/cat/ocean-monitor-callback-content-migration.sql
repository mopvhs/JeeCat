-- Manual migration for an existing ocean_monitor_event table.
-- Persists the AI callback payload so the diagnosis drawer can show aiContent and rejection reasons.
ALTER TABLE ocean_monitor_event
    ADD COLUMN callback_content MEDIUMTEXT NULL AFTER submit_content;
