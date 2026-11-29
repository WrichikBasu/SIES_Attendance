-- ════════════════════════════════════════════════════════════════════
-- V68 — A professor keeps to their own courses
-- ════════════════════════════════════════════════════════════════════
--
-- V53 to V56 widened a professor from their own courses to their whole
-- department's: reading every course it offers with its lectures and
-- registers (V53), editing them (V54), adding them (V55) and appointing
-- their CRs (V56). V18 did the same for the audit trail and V27 for the
-- roster import. Asked for now, for a professor who is not a head:
--
--   adding a course           nobody but a head, the office and an
--                             administrator. Not even a course the
--                             professor would coordinate, which V11's
--                             courses_write had always allowed.
--   editing a course          only the ones they coordinate or teach,
--                             as before V54: the details, who teaches it,
--                             which batches sit it, discontinuing it.
--                             Not moving it to another department.
--   removing a course         a head, the office and an administrator.
--                             V11's courses_write let a coordinator delete
--                             their own course; the README already said
--                             they could not, and now they cannot.
--   reading courses, their    only the ones they coordinate or teach (and
--   lectures and registers    whatever else they already reached that is
--                             not a department's teaching: a CR's course,
--                             a course they head).
--   exporting a register      the same courses, since exportable_courses()
--                             has to agree with actor_may_read_course().
--   appointing a CR           only for a course they teach. V56's
--                             DEPARTMENT capacity stays in the trigger, so
--                             appointments already made in it stay valid
--                             and can still be revoked by the course's
--                             instructors, its head and an administrator;
--                             no new one can be made, because no policy
--                             admits the insert.
--   the audit trail           their own actions and the entries about the
--                             courses they teach, as V17 had it. Not a
--                             colleague's actions, nor the department's
--                             courses.
--   the roster import         a head, the office and an administrator.
--                             A professor may still add and correct their
--                             department's students one at a time (V27);
--                             only the CSV is withdrawn.
--
-- A head keeps everything above for the departments they head, through
-- actor_heads() and actor_is_hod_of(), which nothing here touches.
--
-- Batches are not changed: a professor still keeps their department's
-- batches (V31, V33). Linking one to a course now also needs leave to
-- change that course, since which batches sit a course is its roll, and
-- a professor no longer changes a colleague's.
--
-- The access fingerprint changes for everybody, once, so every phone
-- downloads again and the sweep removes the department's courses,
-- lectures and registers a professor no longer reads (V51).


-- ── Reading a course ─────────────────────────────────────────────────

CREATE OR REPLACE FUNCTION actor_may_read_course(for_course bigint) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN actor_has_role('ADMIN')
        OR actor_has_role('OFFICE')
        OR actor_has_role('AUDITOR')
        OR actor_instructs(for_course)
        OR actor_represents(for_course)
        OR EXISTS (
            SELECT 1 FROM courses c
            WHERE c.course_id = for_course
              AND (c.prof_id = current_prof_id()
                OR actor_heads(c.offering_department)));

COMMENT ON FUNCTION actor_may_read_course(bigint) IS
    'Whether the current actor may see a course at all: staff, its instructors and coordinator, its CRs and the head of its offering department (V68: no longer every professor of that department). exportable_courses() asked one course at a time; the two have to agree or an export narrows to a course the policies then hide.';

DROP POLICY courses_department_read ON courses;

CREATE OR REPLACE FUNCTION exportable_courses(session_year integer) RETURNS SETOF bigint
    LANGUAGE sql STABLE
    BEGIN ATOMIC
        SELECT c.course_id
        FROM courses c
        WHERE actor_has_role('ADMIN')
           OR actor_has_role('OFFICE')
           OR actor_has_role('AUDITOR')
           OR actor_instructs(c.course_id)
           OR actor_is_hod_of(c.offering_department, session_year)
           OR actor_is_cr_of(c.course_id, session_year);
    END;

COMMENT ON FUNCTION exportable_courses(integer) IS
    'The courses the current actor may export in a session: everything for an admin, office or auditor; a professor''s own; a head''s department; a CR''s granted courses (V68: no longer a professor''s department). The export endpoint intersects the requested course list with this.';


-- ── Its lectures and registers ───────────────────────────────────────

DROP POLICY lectures_department_read ON lectures;
DROP POLICY attendance_department_read ON attendance;


-- ── The students on them ─────────────────────────────────────────────

CREATE OR REPLACE FUNCTION actor_reads_a_mark_of(for_student bigint) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN EXISTS (
        SELECT 1
        FROM attendance a
        JOIN lectures l ON l.lecture_id = a.lecture_id
        JOIN courses  c ON c.course_id  = l.course_id
        WHERE a.student_id = for_student
          AND (actor_instructs(l.course_id)
            OR actor_is_hod_of(c.offering_department,
                               session_year_of(l.start_at, l.start_zone))
            OR actor_is_cr_of(l.course_id,
                              session_year_of(l.start_at, l.start_zone))));

COMMENT ON FUNCTION actor_reads_a_mark_of(bigint) IS
    'Whether the actor may read any attendance row for this student: attendance_instructor, attendance_hod and attendance_delegate_select asked about one student. What keeps a mark from reaching a device without the student it is for.';

CREATE OR REPLACE FUNCTION actor_reaches_enrolment(
        e_student      bigint,
        e_year         study_year,
        e_stream       degree_stream,
        e_major        department,
        e_minor        department,
        e_oe           department,
        session_year   integer) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN actor_is_hod_of(e_major, session_year)
        OR EXISTS (
            SELECT 1 FROM courses c
            WHERE (actor_instructs(c.course_id)
                OR actor_is_cr_of(c.course_id, session_year)
                OR actor_is_hod_of(c.offering_department, session_year))
              AND course_admits(c.course_id, session_year, e_student, e_year, e_stream,
                                e_major, e_minor, e_oe));

COMMENT ON FUNCTION actor_reaches_enrolment(bigint, study_year, degree_stream, department, department, department, integer) IS
    'Whether the current actor reaches a student_year row: the head of its major department in that session, or anyone who instructs, represents or heads the offering department of a course the row is on the roll of, as course_admits() decides it.';


-- ── The batches its lectures name ────────────────────────────────────

CREATE OR REPLACE FUNCTION actor_may_see_batch_of(for_batch bigint, batch_dept department)
    RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN current_account_id() IS NOT NULL
       AND CASE
           WHEN current_student_id() IS NOT NULL THEN
               EXISTS (SELECT 1 FROM course_batch_map cb
                       WHERE cb.batch_id = for_batch
                         AND actor_represents(cb.course_id))
               OR EXISTS (SELECT 1 FROM lectures l
                          WHERE l.batch_id = for_batch
                            AND actor_is_cr_of(l.course_id,
                                               session_year_of(l.start_at, l.start_zone)))
           WHEN current_prof_id() IS NOT NULL
                AND NOT (actor_has_role('ADMIN') OR actor_has_role('OFFICE')
                         OR actor_has_role('AUDITOR')) THEN
               batch_dept = actor_prof_department()
               OR actor_heads(batch_dept)
               OR EXISTS (SELECT 1 FROM course_batch_map cb
                          WHERE cb.batch_id = for_batch
                            AND actor_may_read_course(cb.course_id))
               OR EXISTS (SELECT 1 FROM lectures l
                          JOIN courses c ON c.course_id = l.course_id
                          WHERE l.batch_id = for_batch
                            AND (actor_instructs(l.course_id)
                                 OR actor_is_hod_of(c.offering_department,
                                                    session_year_of(l.start_at, l.start_zone))))
           ELSE true
       END;


-- ── Changing a course ────────────────────────────────────────────────

CREATE OR REPLACE FUNCTION actor_may_write_course(for_course bigint) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN actor_has_role('ADMIN')
        OR actor_has_role('OFFICE')
        OR actor_instructs(for_course)
        OR EXISTS (
            SELECT 1 FROM courses c
            WHERE c.course_id = for_course
              AND (c.prof_id = current_prof_id()
                OR actor_heads(c.offering_department)));

COMMENT ON FUNCTION actor_may_write_course(bigint) IS
    'Whether the current actor may change a course and what hangs off it: staff, its instructors and coordinator, and the head of its offering department (V68: no longer every professor of that department). Not the auditor and not a CR. Not the registers, which the lecture and attendance policies decide.';

DROP POLICY courses_department_update ON courses;
DROP POLICY courses_department_insert ON courses;

-- V11's single FOR ALL policy, split so that adding and removing a
-- course can be narrower than changing one.
DROP POLICY courses_write ON courses;

-- Whether a course of that key exists, whoever may read it. SECURITY
-- DEFINER because a policy on courses cannot read courses through its own
-- policies. As V54 had it, and for the same reason: a push writes every
-- row as INSERT ... ON CONFLICT DO UPDATE, PostgreSQL holds the proposed
-- row to the INSERT policies even when it ends as an update, and so an
-- instructor's edit has to pass an INSERT policy that a new course does
-- not.
CREATE FUNCTION course_exists(for_course bigint) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN EXISTS (SELECT 1 FROM courses c WHERE c.course_id = for_course);

COMMENT ON FUNCTION course_exists(bigint) IS
    'Whether a course of that key exists. What lets courses_insert admit the INSERT half of an upsert by which an instructor edits their course, and not one by which they add a course (V68).';

-- A new course: a head of its offering department, the office or an
-- administrator. A course's instructors pass only for one that exists.
CREATE POLICY courses_insert ON courses
    FOR INSERT
    WITH CHECK (actor_has_role('ADMIN') OR actor_has_role('OFFICE')
             OR actor_heads(offering_department)
             OR ((prof_id = current_prof_id() OR actor_instructs(course_id))
                 AND course_exists(course_id)));

CREATE POLICY courses_update ON courses
    FOR UPDATE
    USING      (actor_has_role('ADMIN') OR actor_has_role('OFFICE')
             OR prof_id = current_prof_id()
             OR actor_instructs(course_id)
             OR actor_heads(offering_department))
    WITH CHECK (actor_has_role('ADMIN') OR actor_has_role('OFFICE')
             OR prof_id = current_prof_id()
             OR actor_instructs(course_id)
             OR actor_heads(offering_department));

CREATE POLICY courses_delete ON courses
    FOR DELETE
    USING (actor_has_role('ADMIN') OR actor_has_role('OFFICE')
        OR actor_heads(offering_department));

-- Moving a course to another department is not an instructor's to do. The
-- policies cannot compare the new row with the old one, so a trigger
-- does: an instructor who is not a head, the office or an administrator
-- keeps the course where it is. A head is held to the departments they
-- head by courses_update itself. Only for an actor: the importer and the
-- owner's own maintenance announce none.
CREATE FUNCTION courses_department_stays() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path = pg_catalog, public AS $fn$
BEGIN
    IF NEW.offering_department IS DISTINCT FROM OLD.offering_department
       AND current_account_id() IS NOT NULL
       AND NOT (actor_has_role('ADMIN') OR actor_has_role('OFFICE')
                OR actor_heads(OLD.offering_department)) THEN
        RAISE EXCEPTION 'Only a head of department, the office or an administrator may move course % to another department',
            NEW.course_code
            USING ERRCODE = 'insufficient_privilege';
    END IF;

    RETURN NEW;
END $fn$;

COMMENT ON FUNCTION courses_department_stays() IS
    'Refuses moving a course to another department unless the actor is an administrator, the office or the head of the department it is leaving (V68).';

CREATE TRIGGER courses_department_stays
    BEFORE UPDATE OF offering_department ON courses
    FOR EACH ROW EXECUTE FUNCTION courses_department_stays();

-- Linking a batch to a course: its keeper, as V31 had it, and now only to
-- a course they may change. V52's policies for an OE, AEC, IKS or VEC
-- course already ask actor_may_write_course() and are left as they are.
DROP POLICY course_batch_map_insert ON course_batch_map;
DROP POLICY course_batch_map_update ON course_batch_map;
DROP POLICY course_batch_map_delete ON course_batch_map;

CREATE POLICY course_batch_map_insert ON course_batch_map
    FOR INSERT
    WITH CHECK (actor_may_keep_batch(batch_id) AND actor_may_write_course(course_id));

CREATE POLICY course_batch_map_update ON course_batch_map
    FOR UPDATE
    USING      (actor_may_keep_batch(batch_id) AND actor_may_write_course(course_id))
    WITH CHECK (actor_may_keep_batch(batch_id) AND actor_may_write_course(course_id));

CREATE POLICY course_batch_map_delete ON course_batch_map
    FOR DELETE
    USING (actor_may_keep_batch(batch_id) AND actor_may_write_course(course_id));


-- ── Class representatives ────────────────────────────────────────────

DROP POLICY attendance_delegate_department_select ON attendance_delegate;
DROP POLICY attendance_delegate_department_grant ON attendance_delegate;
DROP POLICY attendance_delegate_department_revoke ON attendance_delegate;


-- ── Nothing asks it now ──────────────────────────────────────────────
--
-- Without CASCADE, so anything still depending on it stops the migration
-- rather than vanishing with it.

DROP FUNCTION actor_reads_department_of(department);


-- ── The audit trail ──────────────────────────────────────────────────
--
-- As V18 left them, without the branches that let a professor read their
-- department's entries. A head still reads the departments they head.

CREATE OR REPLACE FUNCTION audit_lecture_is_mine(entry_key jsonb) RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN EXISTS (
        SELECT 1
        FROM lectures l
        JOIN courses c ON c.course_id = l.course_id
        WHERE l.lecture_id = (entry_key ->> 'lecture_id')::bigint
          AND (actor_instructs(l.course_id)
               OR actor_heads(c.offering_department)));

CREATE OR REPLACE FUNCTION audit_row_is_mine(entry_table text, entry_key jsonb)
    RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN
        entry_table IS NOT NULL
        AND entry_key IS NOT NULL
        AND CASE entry_table
            WHEN 'attendance' THEN audit_lecture_is_mine(entry_key)
            WHEN 'lectures'   THEN audit_lecture_is_mine(entry_key)
            WHEN 'courses' THEN EXISTS (
                SELECT 1 FROM courses c
                WHERE c.course_id = (entry_key ->> 'course_id')::bigint
                  AND (actor_instructs(c.course_id)
                       OR actor_heads(c.offering_department)))
            ELSE false
        END;

CREATE OR REPLACE FUNCTION audit_entry_visible(entry_actor bigint, entry_delegate bigint,
                                               entry_table text DEFAULT NULL,
                                               entry_key jsonb DEFAULT NULL)
    RETURNS boolean
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN
        actor_has_role('AUDITOR') OR actor_has_role('ADMIN')
        OR (entry_actor IS NOT NULL AND entry_actor = current_account_id())
        OR (entry_delegate IS NOT NULL AND actor_instructs(entry_delegate))
        OR (entry_actor IS NOT NULL
            AND account_department(entry_actor) IS NOT NULL
            AND actor_heads(account_department(entry_actor)))
        OR audit_row_is_mine(entry_table, entry_key);


-- ── The roster import ────────────────────────────────────────────────
--
-- Whether to offer the CSV at all, and what POST /roster asks before
-- reading a line. actor_may_enrol_in() still admits a professor's own
-- department, because a single student added from the phone is checked
-- by the policies and not by this; but a professor who is not a head is
-- now refused the import before any row is.

CREATE OR REPLACE FUNCTION actor_may_import_roster() RETURNS boolean
    LANGUAGE sql STABLE
    SET search_path = pg_catalog, public
    RETURN actor_may_manage_roster() OR actor_heads_anything();

COMMENT ON FUNCTION actor_may_import_roster() IS
    'Whether to accept a roster CSV from the actor at all: the office, an administrator or a head of department (V68: no longer every professor). Which rows they may write is still decided one by one.';


-- ── The phone ────────────────────────────────────────────────────────
--
-- As V53 left it, with the constant changed. Every digest changes once, so
-- every phone downloads everything again and sweeps what it may no longer
-- read.

CREATE OR REPLACE FUNCTION actor_access_fingerprint() RETURNS text
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = pg_catalog, public
    RETURN md5(concat_ws('|',
        'V68',

        current_account_id(),
        current_prof_id(),
        current_student_id(),

        (SELECT string_agg(concat_ws(':', ur.role, ur.department, ur.academic_year), ','
                           ORDER BY ur.role, ur.department, ur.academic_year)
         FROM user_role ur
         WHERE ur.account_id = current_account_id()
           AND ur.revoked_at IS NULL),

        (SELECT concat_ws(':', p.department, designation_is_heads(p.designation))
         FROM professors p
         WHERE p.prof_id = current_prof_id()),

        (SELECT string_agg(ci.course_id::text, ',' ORDER BY ci.course_id)
         FROM course_instructor ci
         WHERE ci.prof_id = current_prof_id()),

        (SELECT string_agg(c.course_id::text, ',' ORDER BY c.course_id)
         FROM courses c
         WHERE c.prof_id = current_prof_id()),

        (SELECT string_agg(concat_ws(':', d.course_id, d.academic_year), ','
                           ORDER BY d.course_id, d.academic_year)
         FROM attendance_delegate d
         WHERE d.student_id = current_student_id()
           AND d.revoked_at IS NULL
           AND (d.expires_at IS NULL OR d.expires_at > now())),

        (SELECT string_agg(concat_ws(':', cb.course_id, cb.batch_id), ','
                           ORDER BY cb.course_id, cb.batch_id)
         FROM course_batch_map cb
         WHERE current_prof_id() IS NOT NULL
           AND (EXISTS (SELECT 1 FROM courses c
                        WHERE c.course_id = cb.course_id
                          AND c.prof_id = current_prof_id())
                OR EXISTS (SELECT 1 FROM course_instructor ci
                           WHERE ci.course_id = cb.course_id
                             AND ci.prof_id = current_prof_id())))));

COMMENT ON FUNCTION actor_access_fingerprint() IS
    'A digest of what decides the current actor''s own access: the rules'' version (V68), account, roles, department, designation, courses coordinated and taught, the batches linked to those courses (V52), live CR grants. Sent with every pull; a phone that sees it change downloads everything again and removes what it may no longer read (V51).';


DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sies_app') THEN
        GRANT EXECUTE ON FUNCTION course_exists(bigint) TO sies_app;
    END IF;

    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sies_auditor') THEN
        GRANT EXECUTE ON FUNCTION course_exists(bigint) TO sies_auditor;
    END IF;
END $$;
