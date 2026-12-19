-- These small invalidations are dispatched independently of external push/payment I/O.
-- They contain routing ids, never chat text, coordinates, OTPs or photo URLs.
CREATE INDEX ix_outbox_realtime ON outbox_event (created_at, id)
    WHERE type = 'REALTIME' AND processed_at IS NULL AND NOT dead;

-- An attachment changes both participant views and the presence flag on open feed cards.
CREATE FUNCTION bump_attachment_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE delivery_request SET version = version + 1, updated_at = now() WHERE id = NEW.request_id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER attachment_revision AFTER INSERT ON request_attachment
    FOR EACH ROW EXECUTE FUNCTION bump_attachment_version();

-- All lifecycle paths (including timers, payments, reassignments and admin actions)
-- share this transaction boundary. A former agent gets only an invalidation.
CREATE FUNCTION enqueue_order_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.version = NEW.version AND OLD.status = NEW.status
            AND OLD.agent_id IS NOT DISTINCT FROM NEW.agent_id THEN
        RETURN NEW;
    END IF;
    INSERT INTO outbox_event (id, aggregate_type, aggregate_id, type, payload)
    VALUES (gen_random_uuid(), 'request', NEW.id, 'REALTIME', jsonb_strip_nulls(jsonb_build_object(
        'kind', 'order.updated', 'id', NEW.id, 'version', NEW.version,
        'requesterId', NEW.requester_id, 'agentId', NEW.agent_id,
        'formerAgentId', CASE WHEN OLD.agent_id IS DISTINCT FROM NEW.agent_id THEN OLD.agent_id END,
        'feedCollege', CASE WHEN NEW.status = 'OPEN' OR OLD.status = 'OPEN' THEN NEW.college_id END
    )));
    RETURN NEW;
END;
$$;
CREATE TRIGGER order_change AFTER INSERT OR UPDATE OF version, status, agent_id ON delivery_request
    FOR EACH ROW EXECUTE FUNCTION enqueue_order_change();

-- The dispatcher writes this row once, even if it has to retry the same FCM push.
-- Postgres emits NOTIFY only when the transaction commits and the inbox is readable.
CREATE FUNCTION notify_inbox_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('uniearn_events', json_build_object('kind', 'notification.new', 'userId', NEW.user_id)::text);
    RETURN NEW;
END;
$$;
CREATE TRIGGER inbox_change AFTER INSERT ON user_notification
    FOR EACH ROW EXECUTE FUNCTION notify_inbox_change();

-- Stop a foreground stream immediately if access is withdrawn during a session.
CREATE FUNCTION notify_access_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('uniearn_events', json_build_object('kind', 'access.revoked', 'userId', NEW.id)::text);
    RETURN NEW;
END;
$$;
CREATE TRIGGER stream_access AFTER UPDATE OF status ON app_user
    FOR EACH ROW WHEN (NEW.status <> 'ACTIVE') EXECUTE FUNCTION notify_access_change();
