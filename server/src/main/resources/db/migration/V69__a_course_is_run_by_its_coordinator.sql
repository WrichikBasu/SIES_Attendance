-- ════════════════════════════════════════════════════════════════════
-- V69 — A course is run by its coordinator; four probes closed
-- ════════════════════════════════════════════════════════════════════
--
-- AccessRulesReadingProbeTest found these, each by stating the rule that
-- would be right and failing against the one there was. Numbers are the
-- review's.
--
--   R23  A co-instructor edits the course they teach (V68), and no more
--        than that. Who coordinates it, and removing its instructors or
--        the batches that sit it, are for whoever runs the course: its
--        coordinator, the head of its offering department, the office and
--        an administrator. A co-instructor may still change its details
--        and add an instructor or a batch.
--
--        And a head keeps their department's students in batches of their
--        own department. V20's batch_student_map_head was FOR ALL, written
--        so that a head removing a student could take them out of every
--        batch first; as FOR ALL it also let the head put their student
--        into any batch at all, Chemistry's included. It is now for
--        reading and removing only. Adding a member stays with the batch's
--        keepers (V31) and its courses' coordinator (V42).
--
--   R24  A device revoked stays revoked. device_registration_own_revoke
--        lets an account write its own registrations, which is how it
--        revokes one, and so it could clear a revocation just as well,
--        including an administrator's. Undoing one is an administrator's.
--
--   R27  A lecture is filed against a batch its course takes. Nothing tied
--        lectures.batch_id to course_batch_map, so a CS-101 lecture could
--        name FY CHEM, and its register then listed a batch that nobody
--        had linked. Checked when a lecture is added or its course or
--        batch changes; a lecture already on record whose batch was
--        unlinked afterwards keeps it, so the history still reads, and a
--        backup import is history too.


-- ── R23: who runs a course ───────────────────────────────────────────

CREATE FUNCTION actor_runs_course(for_course bigint) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN actor_has_role('ADMIN')
        OR actor_has_role('OFFICE')
        OR EXISTS (
            SELECT 1 FROM courses c
            WHERE c.course_id = for_course
              AND (c.prof_id = current_prof_id()
                OR actor_heads(c.offering_department)));

COMMENT ON FUNCTION actor_runs_course(bigint) IS
    'Whether the current actor runs a course, and not merely teaches it: its coordinator, the head of its offering department, the office or an administrator (V69). What changing its coordinator and removing its instructors or batch links ask.';

-- The coordinator. A trigger rather than a policy, because a policy
-- cannot compare the new row with the old one. Only for an actor: the
-- importer and the owner's maintenance announce none.
CREATE FUNCTION courses_coordinator_is_changed_by_who_runs_it() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path = pg_catalog, public AS $fn$
BEGIN
    IF NEW.prof_id IS DISTINCT FROM OLD.prof_id
       AND current_account_id() IS NOT NULL
       AND NOT (actor_has_role('ADMIN') OR actor_has_role('OFFICE')
                OR OLD.prof_id = current_prof_id()
                OR actor_heads(OLD.offering_department)) THEN
        RAISE EXCEPTION 'Only the coordinator of course %, the head of its department, the office or an administrator may change who coordinates it',
            NEW.course_code
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    RETURN NEW;
END $fn$;

COMMENT ON FUNCTION courses_coordinator_is_changed_by_who_runs_it() IS
    'Refuses changing a course''s coordinator unless the actor is its coordinator, the head of its offering department, the office or an administrator (V69).';

CREATE TRIGGER courses_coordinator_is_changed_by_who_runs_it
    BEFORE UPDATE OF prof_id ON courses
    FOR EACH ROW EXECUTE FUNCTION courses_coordinator_is_changed_by_who_runs_it();

-- Who teaches it: anybody who may change the course adds an instructor;
-- whoever runs it removes one. V11's FOR ALL policy is split by verb. Its
-- read half is course_instructor_own and course_instructor_read already.
DROP POLICY course_instructor_write ON course_instructor;

CREATE POLICY course_instructor_insert ON course_instructor
    FOR INSERT
    WITH CHECK (actor_may_write_course(course_id));

CREATE POLICY course_instructor_update ON course_instructor
    FOR UPDATE
    USING      (actor_runs_course(course_id))
    WITH CHECK (actor_runs_course(course_id));

CREATE POLICY course_instructor_delete ON course_instructor
    FOR DELETE
    USING (actor_runs_course(course_id));

-- Which batches sit it: linking as V68 left it, unlinking for whoever runs
-- the course. V68's policies and V52's for an OE, AEC, IKS or VEC course.
DROP POLICY course_batch_map_update ON course_batch_map;
DROP POLICY course_batch_map_delete ON course_batch_map;
DROP POLICY course_batch_map_course_keeper_update ON course_batch_map;
DROP POLICY course_batch_map_course_keeper_delete ON course_batch_map;

CREATE POLICY course_batch_map_update ON course_batch_map
    FOR UPDATE
    USING      (actor_may_keep_batch(batch_id) AND actor_runs_course(course_id))
    WITH CHECK (actor_may_keep_batch(batch_id) AND actor_runs_course(course_id));

CREATE POLICY course_batch_map_delete ON course_batch_map
    FOR DELETE
    USING (actor_may_keep_batch(batch_id) AND actor_runs_course(course_id));

CREATE POLICY course_batch_map_course_keeper_update ON course_batch_map
    FOR UPDATE
    USING      (actor_links_any_batch_to(course_id) AND actor_runs_course(course_id))
    WITH CHECK (actor_links_any_batch_to(course_id) AND actor_runs_course(course_id));

CREATE POLICY course_batch_map_course_keeper_delete ON course_batch_map
    FOR DELETE
    USING (actor_links_any_batch_to(course_id) AND actor_runs_course(course_id));


-- ── R23: a head's students stay in their department's batches ────────

DROP POLICY batch_student_map_head ON batch_student_map;

CREATE POLICY batch_student_map_head_read ON batch_student_map
    FOR SELECT
    USING (actor_heads_student(student_id));

CREATE POLICY batch_student_map_head_remove ON batch_student_map
    FOR DELETE
    USING (actor_heads_student(student_id));


-- ── R24: a revoked device stays revoked ──────────────────────────────

CREATE FUNCTION device_registration_stays_revoked() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path = pg_catalog, public AS $fn$
BEGIN
    IF OLD.revoked_at IS NOT NULL
       AND (NEW.revoked_at IS DISTINCT FROM OLD.revoked_at
            OR NEW.revoked_by IS DISTINCT FROM OLD.revoked_by
            OR NEW.reason IS DISTINCT FROM OLD.reason)
       AND current_account_id() IS NOT NULL
       AND NOT actor_has_role('ADMIN') THEN
        RAISE EXCEPTION 'A revoked device stays revoked; only an administrator may undo a revocation'
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    RETURN NEW;
END $fn$;

COMMENT ON FUNCTION device_registration_stays_revoked() IS
    'Refuses clearing or rewriting a device''s revocation unless the actor is an administrator (V69).';

CREATE TRIGGER device_registration_stays_revoked
    BEFORE UPDATE ON device_registration
    FOR EACH ROW EXECUTE FUNCTION device_registration_stays_revoked();


-- ── R27: a lecture is filed against a batch its course takes ─────────

CREATE FUNCTION lectures_batch_is_the_courses() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path = pg_catalog, public AS $fn$
BEGIN
    IF NEW.batch_id IS NULL THEN
        RETURN NEW;
    END IF;

    -- A backup import is history, recorded as it was: a phone's lecture is
    -- kept under the batch it was taken for even if that batch was never
    -- linked on the phone.
    IF coalesce(current_setting('app.import_run', true), '') <> '' THEN
        RETURN NEW;
    END IF;

    -- Unchanged, so nothing to check: a push rewrites every column, and a
    -- lecture whose batch was unlinked after it was held keeps that batch.
    -- An upsert of a lecture that is already here fires the INSERT trigger
    -- too, so the stored row is asked about in both cases.
    IF EXISTS (SELECT 1 FROM lectures l
               WHERE l.lecture_id = NEW.lecture_id
                 AND l.course_id  = NEW.course_id
                 AND l.batch_id IS NOT DISTINCT FROM NEW.batch_id) THEN
        RETURN NEW;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM course_batch_map cb
                   WHERE cb.course_id = NEW.course_id
                     AND cb.batch_id  = NEW.batch_id) THEN
        RAISE EXCEPTION 'That batch is not linked to the course, so a lecture of the course cannot be taken for it; link the batch to the course first'
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NEW;
END $fn$;

COMMENT ON FUNCTION lectures_batch_is_the_courses() IS
    'Refuses a lecture filed against a batch its course is not linked to, when the lecture is added or its course or batch changes (V69).';

CREATE TRIGGER lectures_batch_is_the_courses
    BEFORE INSERT OR UPDATE OF course_id, batch_id ON lectures
    FOR EACH ROW EXECUTE FUNCTION lectures_batch_is_the_courses();


DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sies_app') THEN
        GRANT EXECUTE ON FUNCTION actor_runs_course(bigint) TO sies_app;
    END IF;

    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sies_auditor') THEN
        GRANT EXECUTE ON FUNCTION actor_runs_course(bigint) TO sies_auditor;
    END IF;
END $$;
