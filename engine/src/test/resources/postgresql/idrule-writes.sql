-- The PostgreSQL side of the write corpus of the id rule (idrule-writes.tsv, fork issues #38 and #240), run once on top of the
-- tables that SmallSchemaSql writes for the idrule fixture: what makes them behave like the table view of ArcadeDB when they are
-- written.
--  * a record id column is never given a value of its own (SQLSTATE 428C9, as for a GENERATED ALWAYS column), and a new row
--    gets one from a sequence. A trigger does it, so that the plain text column keeps the type the view shows. The record id is
--    rid in account, post and memo, id and the hidden rid in topic, follows and interested, and id in badge. The columns id of
--    account, post, memo and twin and the columns rid of badge and twin are the user's data and have no guard.
CREATE SEQUENCE write_rid_seq;

CREATE FUNCTION write_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  col text;
  new_id text;
BEGIN
  IF TG_OP = 'INSERT' THEN
    new_id := '#9:' || nextval('write_rid_seq');
  END IF;
  FOREACH col IN ARRAY TG_ARGV LOOP
    IF TG_OP = 'INSERT' THEN
      IF to_jsonb(NEW) ->> col IS NOT NULL THEN
        RAISE EXCEPTION 'cannot insert a non-DEFAULT value into column "%"', col USING ERRCODE = '428C9';
      END IF;
      NEW := jsonb_populate_record(NEW, jsonb_build_object(col, new_id));
    ELSIF (to_jsonb(NEW) ->> col) IS DISTINCT FROM (to_jsonb(OLD) ->> col) THEN
      RAISE EXCEPTION 'column "%" can only be updated to DEFAULT', col USING ERRCODE = '428C9';
    END IF;
  END LOOP;
  RETURN NEW;
END
$$;

CREATE TRIGGER account_write_guard BEFORE INSERT OR UPDATE ON account FOR EACH ROW EXECUTE FUNCTION write_guard('rid');
CREATE TRIGGER post_write_guard BEFORE INSERT OR UPDATE ON post FOR EACH ROW EXECUTE FUNCTION write_guard('rid');
CREATE TRIGGER memo_write_guard BEFORE INSERT OR UPDATE ON memo FOR EACH ROW EXECUTE FUNCTION write_guard('rid');
CREATE TRIGGER topic_write_guard BEFORE INSERT OR UPDATE ON topic FOR EACH ROW EXECUTE FUNCTION write_guard('id', 'rid');
CREATE TRIGGER follows_write_guard BEFORE INSERT OR UPDATE ON follows FOR EACH ROW EXECUTE FUNCTION write_guard('id', 'rid');
CREATE TRIGGER interested_write_guard BEFORE INSERT OR UPDATE ON interested FOR EACH ROW EXECUTE FUNCTION write_guard('id', 'rid');
CREATE TRIGGER badge_write_guard BEFORE INSERT OR UPDATE ON badge FOR EACH ROW EXECUTE FUNCTION write_guard('id');
