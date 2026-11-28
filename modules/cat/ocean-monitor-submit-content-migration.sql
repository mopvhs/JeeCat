-- Manual migration for an existing ocean_monitor_event table.
-- Persists the payload submitted to the AI queue so the diagnosis drawer can show the exact content.
ALTER TABLE ocean_monitor_event
    ADD COLUMN submit_content MEDIUMTEXT NULL AFTER diff_snapshot;
