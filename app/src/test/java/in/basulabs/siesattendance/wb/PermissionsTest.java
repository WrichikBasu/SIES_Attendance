package in.basulabs.siesattendance.wb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import in.basulabs.siesattendance.backend.AccountKind;
import in.basulabs.siesattendance.backend.CourseType;
import in.basulabs.siesattendance.backend.Department;
import in.basulabs.siesattendance.backend.EntityBatchDesc;
import in.basulabs.siesattendance.backend.EntityCourse;
import in.basulabs.siesattendance.backend.EntityProfessor;
import in.basulabs.siesattendance.backend.Year;
import in.basulabs.siesattendance.frontend.util.Permissions;

/**
 * A student account marks registers and changes nothing else.
 *
 * <h3>Why the screens are checked by reading the source</h3>
 * The rule is one function and the hard part is remembering to ask it. There are three editors
 * and five controls that lead to them today, and nothing in the type system says the sixth will
 * ask — which is exactly how a fourth route into taking attendance appeared without a sign-in
 * check. So the controls are swept here, the same way {@code SignInGuardTest} sweeps the gate and
 * {@code RepositorySeamTest} keeps fragments off the database.
 */
public class PermissionsTest {

	private static final String FRONTEND =
			"app/src/main/java/in/basulabs/siesattendance/frontend";

	/** Which capability each editor is the editor for. */
	private static final Map<String, String> EDITORS = Map.of(
			"FragmentAddStudent.java", "STUDENTS",
			"FragmentAddProfessor.java", "PROFESSORS",
			"FragmentAddCourse.java", "COURSES",
			"FragmentEditBatch.java", "BATCHES");

	/** The capabilities that are the roll, and so follow the server's mayKeepARoll answer. */
	private static final List<Permissions.Capability> ROSTER = List.of(
			Permissions.Capability.STUDENTS, Permissions.Capability.COURSES);

	@Test
	public void aStudentChangesNoneOfTheCollegesRecords() {

		for (Permissions.Capability what : Permissions.Capability.values()) {

			// Both ways: a student holds no role that keeps a roll, so the kind decides it
			// without needing the server's answer -- which is the half that still works when
			// the server has never been reached.
			assertFalse("a class representative must not be offered " + what,
					Permissions.may(AccountKind.STUDENT, false, what));

			assertFalse("not even if something said they may keep a roll: " + what,
					Permissions.may(AccountKind.STUDENT, true, what));
		}
	}

	@Test
	public void aDepartmentsCourseThisAccountOnlyReadsIsNotOfferedForChange() {

		List<EntityCourse> all = List.of(course(3001, "CS-101"), course(3002, "CS-102"));

		// V53: /me listed a colleague's course, which this professor reads and does not teach.
		assertFalse(Permissions.mayKeepRegistersOf(Set.of(3002L), 3002));
		assertTrue(Permissions.mayKeepRegistersOf(Set.of(3002L), 3001));
		assertEquals(List.of(all.get(0)), Permissions.markableCourses(Set.of(3002L), all));

		// A server that never said, older than V53, sent no course this account may not change.
		assertTrue(Permissions.mayKeepRegistersOf(null, 3002));
		assertEquals(all, Permissions.markableCourses(null, all));
	}

	@Test
	public void aProfessorEditsTheCoursesTheyTeachAndNoOthers() {

		EntityCourse ours = course(3001, "CS-101");
		ours.offeringDepartment = Department.COMPUTER_SCIENCE;
		EntityCourse colleagues = course(3002, "CS-102");
		colleagues.offeringDepartment = Department.COMPUTER_SCIENCE;
		Set<Long> teaches = Set.of(3001L);

		// V68: without keeping courses at large, by teaching the course; a colleague's course
		// in the same department is not theirs.
		assertTrue(Permissions.mayEditCourse(AccountKind.PROFESSOR, false, Set.of(),
				teaches, ours));
		assertFalse(Permissions.mayEditCourse(AccountKind.PROFESSOR, false, Set.of(),
				teaches, colleagues));

		// A server that never said leaves it to the server, which sends only their own.
		assertTrue(Permissions.mayEditCourse(AccountKind.PROFESSOR, false, Set.of(),
				null, colleagues));
		assertFalse("never a student",
				Permissions.mayEditCourse(AccountKind.STUDENT, false, Set.of(), null, ours));

		// A head keeps courses, and still not an IKS course, which is an administrator's.
		assertTrue(Permissions.mayEditCourse(AccountKind.PROFESSOR, true, Set.of("HOD"),
				Set.of(), colleagues));
		ours.courseType = CourseType.IKS;
		assertFalse(Permissions.mayEditCourse(AccountKind.PROFESSOR, true, Set.of("HOD"),
				teaches, ours));
	}

	@Test
	public void aCourseIsRunByItsCoordinatorAndNotByItsCoInstructors() {

		EntityCourse course = course(3001, "CS-101");

		// V69: the coordinator, and whoever keeps courses at large.
		assertTrue(Permissions.mayRunCourse(false, Set.of(3001L), course));
		assertFalse("a co-instructor", Permissions.mayRunCourse(false, Set.of(), course));
		assertTrue("a head", Permissions.mayRunCourse(true, Set.of(), course));

		// A server that never said leaves it to the server.
		assertTrue(Permissions.mayRunCourse(false, null, course));
	}

	@Test
	public void onlyWhoeverKeepsCoursesIsOfferedAddingOne() {

		// V68: a head, the office or an administrator; not a professor who is not a head.
		assertTrue(Permissions.mayAddCourse(true));
		assertFalse(Permissions.mayAddCourse(false));
	}

	@Test
	public void anIksOrVecCourseIsAnAdministratorsAlone() {

		Set<String> head = Set.of("HOD");
		Set<String> office = Set.of("OFFICE");
		Set<String> admin = Set.of("ADMIN");

		for (CourseType type : List.of(CourseType.IKS, CourseType.VEC)) {
			assertFalse(type + ": a head", Permissions.mayKeepCourseOfType(
					AccountKind.PROFESSOR, head, type));
			assertFalse(type + ": the office", Permissions.mayKeepCourseOfType(
					AccountKind.STAFF, office, type));
			assertFalse(type + ": roles never recorded", Permissions.mayKeepCourseOfType(
					AccountKind.PROFESSOR, null, type));
			assertTrue(type + ": an administrator", Permissions.mayKeepCourseOfType(
					AccountKind.STAFF, admin, type));
			assertTrue(type + ": a build with no server", Permissions.mayKeepCourseOfType(
					null, null, type));
		}

		// Every other type is left to Capability.COURSES, as it was.
		assertTrue(Permissions.mayKeepCourseOfType(AccountKind.PROFESSOR, head,
				CourseType.MAJOR));
		assertTrue(Permissions.mayKeepCourseOfType(AccountKind.PROFESSOR, head, null));
	}

	@Test
	public void aStudentSeesOnlyTheCoursesTheyRepresent() {

		List<EntityCourse> all = List.of(course(3001, "CS-101"), course(3002, "CS-102"),
				course(3003, "CS-103"));

		assertEquals(List.of("CS-101", "CS-103"), codes(Permissions.visibleCourses(
						AccountKind.STUDENT, Set.of(3001L, 3003L), all)));

		assertEquals("every appointment ended is no course at all, not every course",
				List.of(), codes(Permissions.visibleCourses(AccountKind.STUDENT, Set.of(), all)));

		assertEquals("and so is a student whose appointments were never recorded",
				List.of(), codes(Permissions.visibleCourses(AccountKind.STUDENT, null, all)));

		assertEquals("a professor is not narrowed by appointments, which are a student's",
				3, Permissions.visibleCourses(AccountKind.PROFESSOR, Set.of(3001L), all).size());

		assertEquals("nor is an install that never recorded who signed in",
				3, Permissions.visibleCourses(null, null, all).size());
	}

	@Test
	public void theRollIsOfferedOnTheCoursesTheServerSaysAreYoursToAppointFor() {

		assertTrue(Permissions.mayAppointFor(AccountKind.PROFESSOR, Set.of(3001L), 3001L));
		assertFalse(Permissions.mayAppointFor(AccountKind.PROFESSOR, Set.of(3001L), 3002L));
		assertTrue(Permissions.mayAppointFor(AccountKind.STAFF, Set.of(3002L), 3002L));

		assertFalse("never a student, whatever was recorded",
				Permissions.mayAppointFor(AccountKind.STUDENT, Set.of(3001L), 3001L));

		assertFalse("and nobody before the server has said: an appointment is made there",
				Permissions.mayAppointFor(AccountKind.PROFESSOR, null, 3001L));
	}

	@Test
	public void aStudentSeesOnlyTheBatchesOfTheirCourses() {

		List<EntityBatchDesc> all = List.of(batch(5001, "B1"), batch(5002, "B2"),
				batch(5003, "Club"));

		assertEquals(List.of("B1", "B2"), names(Permissions.visibleBatches(
				AccountKind.STUDENT, Set.of(5001L, 5002L), all)));

		assertEquals("no appointment recorded is no batch, not every batch",
				List.of(), names(Permissions.visibleBatches(AccountKind.STUDENT, null, all)));

		assertEquals("a professor sees every batch",
				3, Permissions.visibleBatches(AccountKind.PROFESSOR, Set.of(), all).size());
	}

	private static EntityBatchDesc batch(long id, String name) {
		EntityBatchDesc batch = new EntityBatchDesc(name, 2026, null, null);
		batch.batchID = id;
		return batch;
	}

	private static List<String> names(List<EntityBatchDesc> batches) {
		return batches.stream().map(batch -> batch.batchName).toList();
	}

	@Test
	public void everyCourseListTheScreensAreGivenIsNarrowed() throws IOException {

		// The same sweep as the editors': the rule is one function and the hard part is a
		// seventh course list that forgets to ask it. Every read of the course lists in the
		// view model has to pass through visible().
		String source = withoutComments(read(
				"app/src/main/java/in/basulabs/siesattendance/frontend/viewmodel/"
						+ "AttendanceViewModel.java"));

		Matcher read = Pattern.compile(
				"repository\\.(coursesSync|activeCoursesSync|observeCourses|observeCourseCount)"
						+ "\\(\\)").matcher(source);

		int seen = 0;

		while (read.find()) {
			seen++;

			String before = source.substring(Math.max(0, read.start() - 40), read.start());

			assertTrue("AttendanceViewModel reads " + read.group(1) + " without narrowing it "
							+ "to the courses this account is shown: ..." + before + read.group(),
					before.contains("visible(") || before.contains("Transformations.map("));
		}

		assertTrue("the sweep found nothing, so it is no longer looking at the right file",
				seen >= 4);
	}

	private static EntityCourse course(long id, String code) {

		EntityCourse course = new EntityCourse(code, "Topic", in.basulabs.siesattendance.backend
				.Stream.BSc_unaided, Department.COMPUTER_SCIENCE, Year.FY, 1, CourseType.MAJOR,
				null);
		course.courseID = id;
		return course;
	}

	private static List<String> codes(List<EntityCourse> courses) {
		return courses.stream().map(course -> course.courseCode).toList();
	}

	@Test
	public void batchesAreAProfessorsOrAnAdministratorsAndNobodyElses() {

		Permissions.Capability batches = Permissions.Capability.BATCHES;

		assertTrue("any professor, whether or not they keep the roll",
				Permissions.may(AccountKind.PROFESSOR, false, batches));
		assertTrue(Permissions.may(AccountKind.PROFESSOR, true, batches));

		assertTrue("an administrator, since V31",
				Permissions.may(AccountKind.STAFF, true, Set.of("ADMIN"), batches));

		assertFalse("not a class representative",
				Permissions.may(AccountKind.STUDENT, true, batches));
		assertFalse("and not the office, who keeps the roll but not batches",
				Permissions.may(AccountKind.STAFF, true, Set.of("OFFICE"), batches));
	}

	@Test
	public void aProfessorBrowsesTheirOwnDepartmentsBatches() {

		EntityBatchDesc cs = batch(5001, "CS A");
		cs.department = Department.COMPUTER_SCIENCE;
		EntityBatchDesc chem = batch(5002, "CH A");
		chem.department = Department.CHEMISTRY;
		EntityBatchDesc nobody = batch(5003, "Unplaced");

		List<EntityBatchDesc> all = List.of(cs, chem, nobody);

		assertEquals(List.of("CS A"), names(Permissions.browsedBatches(
				AccountKind.PROFESSOR, Set.of("COMPUTER_SCIENCE"), Set.of(), all)));
		assertEquals("an administrator browses them all", List.of("CS A", "CH A", "Unplaced"),
				names(Permissions.browsedBatches(AccountKind.STAFF, Set.of("*"), null, all)));
		assertEquals("and so does an install that never asked", 3,
				Permissions.browsedBatches(AccountKind.PROFESSOR, null, null, all).size());
	}

	@Test
	public void aCoordinatorEditsTheBatchesTheServerListedAndNoOthers() {

		EntityBatchDesc own = batch(5001, "CS A");
		own.department = Department.COMPUTER_SCIENCE;
		EntityBatchDesc vec = batch(5002, "VEC B1");
		vec.department = Department.COMMERCE;
		EntityBatchDesc other = batch(5003, "COM A");
		other.department = Department.COMMERCE;

		Set<String> cs = Set.of("COMPUTER_SCIENCE");

		assertTrue(Permissions.mayEditBatch(AccountKind.PROFESSOR, cs, Set.of(5002L), own));
		assertTrue("a batch of a course they coordinate",
				Permissions.mayEditBatch(AccountKind.PROFESSOR, cs, Set.of(5002L), vec));
		assertFalse("and not the rest of that department's",
				Permissions.mayEditBatch(AccountKind.PROFESSOR, cs, Set.of(5002L), other));
		assertFalse("nor when /me never said",
				Permissions.mayEditBatch(AccountKind.PROFESSOR, cs, null, vec));
		assertFalse("never a student",
				Permissions.mayEditBatch(AccountKind.STUDENT, Set.of(), Set.of(5002L), vec));
		assertFalse("and removing it is still its department's",
				Permissions.mayKeepBatchesOf(AccountKind.PROFESSOR, cs, vec.department));
	}

	@Test
	public void aProfessorAlsoBrowsesTheBatchesOfTheCoursesTheyTeach() {

		EntityBatchDesc cs = batch(5001, "CS A");
		cs.department = Department.COMPUTER_SCIENCE;
		EntityBatchDesc vec = batch(5002, "VEC B1");
		vec.department = Department.COMMERCE;
		EntityBatchDesc other = batch(5003, "COM A");
		other.department = Department.COMMERCE;

		List<EntityBatchDesc> all = List.of(cs, vec, other);

		assertEquals("another department's batch, linked to a course they teach",
				List.of("CS A", "VEC B1"), names(Permissions.browsedBatches(
						AccountKind.PROFESSOR, Set.of("COMPUTER_SCIENCE"), Set.of(5002L), all)));
		assertEquals("and only their own when /me never named their courses", List.of("CS A"),
				names(Permissions.browsedBatches(
						AccountKind.PROFESSOR, Set.of("COMPUTER_SCIENCE"), null, all)));
	}

	@Test
	public void aBatchIsKeptByItsOwnDepartment() {

		Set<String> cs = Set.of("COMPUTER_SCIENCE");

		assertTrue(Permissions.mayKeepBatchesOf(AccountKind.PROFESSOR, cs,
				Department.COMPUTER_SCIENCE));
		assertFalse("another department's batch is read, not changed",
				Permissions.mayKeepBatchesOf(AccountKind.PROFESSOR, cs, Department.CHEMISTRY));
		assertFalse("and one with no department is an administrator's to place",
				Permissions.mayKeepBatchesOf(AccountKind.PROFESSOR, cs, null));

		Set<String> any = Set.of("*");
		assertTrue(Permissions.mayKeepBatchesOf(AccountKind.STAFF, any, Department.CHEMISTRY));
		assertTrue(Permissions.mayKeepBatchesOf(AccountKind.STAFF, any, null));

		assertEquals("a professor makes batches for their own department alone",
				List.of(Department.COMPUTER_SCIENCE),
				Permissions.batchDepartments(AccountKind.PROFESSOR, cs));

		assertTrue("an install that never asked is permitted, as everywhere",
				Permissions.mayKeepBatchesOf(AccountKind.PROFESSOR, null, Department.CHEMISTRY));
		assertFalse(Permissions.mayKeepBatchesOf(AccountKind.STUDENT, any,
				Department.CHEMISTRY));
	}

	@Test
	public void onlyAnAdministratorAddsASession() {

		Permissions.Capability add = Permissions.Capability.NEW_SESSION;
		Permissions.Capability edit = Permissions.Capability.SESSIONS;

		assertTrue(Permissions.may(AccountKind.STAFF, true, Set.of("ADMIN"), add));
		assertFalse("the office corrects a session and does not open one",
				Permissions.may(AccountKind.STAFF, true, Set.of("OFFICE"), add));
		assertTrue(Permissions.may(AccountKind.STAFF, true, Set.of("OFFICE"), edit));

		assertFalse("a head of department keeps the roll, not the calendar",
				Permissions.may(AccountKind.PROFESSOR, true, Set.of("HOD"), add));
		assertFalse(Permissions.may(AccountKind.PROFESSOR, true, Set.of("HOD"), edit));

		assertFalse("roles never recorded is no role, for an account that is known",
				Permissions.may(AccountKind.STAFF, true, null, add));

		assertTrue("a build with no server has nobody else to set up its calendar",
				Permissions.may(null, true, null, add));
	}

	@Test
	public void headsAndTheOfficeImportStudentsAndOthersDoNot() {

		Permissions.Capability importing = Permissions.Capability.IMPORT_STUDENTS;

		assertFalse("a professor who is not a head (V68)",
				Permissions.may(AccountKind.PROFESSOR, false, importing));
		assertTrue("a head, held to their departments row by row",
				Permissions.may(AccountKind.PROFESSOR, true, importing));
		assertTrue("the office", Permissions.may(AccountKind.STAFF, true, importing));
		assertFalse("staff who keep no roll, such as an auditor",
				Permissions.may(AccountKind.STAFF, false, importing));
		assertFalse("never a student, CR or not",
				Permissions.may(AccountKind.STUDENT, true, importing));
	}

	@Test
	public void registersAreDeletedByProfessorsAndAdministratorsAndNotByAClassRepresentative() {

		Permissions.Capability deleting = Permissions.Capability.DELETE_REGISTERS;

		assertFalse("a class representative: the server grants no delete (V6)",
				Permissions.may(AccountKind.STUDENT, false, Set.of(), deleting));
		assertTrue("a course's instructor",
				Permissions.may(AccountKind.PROFESSOR, false, Set.of(), deleting));
		assertTrue("a head of department",
				Permissions.may(AccountKind.PROFESSOR, true, Set.of("HOD"), deleting));
		assertTrue("an administrator",
				Permissions.may(AccountKind.STAFF, true, Set.of("ADMIN"), deleting));
		assertFalse("the office, which only reads registers",
				Permissions.may(AccountKind.STAFF, true, Set.of("OFFICE"), deleting));
		assertTrue("a build with no server, which has nobody to refuse it",
				Permissions.may(null, true, null, deleting));
	}

	@Test
	public void aStudentWithAttendanceIsDeletedEntirelyByAnAdministratorAlone() {

		Permissions.Capability deleting = Permissions.Capability.DELETE_STUDENT_WITH_HISTORY;

		assertTrue("an administrator, whom the server lets delete any mark",
				Permissions.may(AccountKind.STAFF, true, Set.of("ADMIN"), deleting));
		assertFalse("not a head, whose deletion stops at another department's marks (R28)",
				Permissions.may(AccountKind.PROFESSOR, true, Set.of("HOD"), deleting));
		assertFalse("not the office",
				Permissions.may(AccountKind.STAFF, true, Set.of("OFFICE"), deleting));
		assertFalse("never a student",
				Permissions.may(AccountKind.STUDENT, false, Set.of(), deleting));
		assertTrue("a build with no server, which has nobody to refuse it",
				Permissions.may(null, true, null, deleting));
	}

	@Test
	public void theStaffListIsTheOfficesAndNoProfessors() {

		Permissions.Capability professors = Permissions.Capability.PROFESSORS;

		assertFalse("not a head of department, who keeps a roll (V35)",
				Permissions.may(AccountKind.PROFESSOR, true, Set.of("HOD"), professors));
		assertFalse(Permissions.may(AccountKind.PROFESSOR, false, Set.of(), professors));
		assertTrue("the office", Permissions.may(AccountKind.STAFF, true, Set.of("OFFICE"),
				professors));
		assertTrue("an administrator", Permissions.may(AccountKind.STAFF, true,
				Set.of("ADMIN"), professors));
		assertFalse("nor an auditor", Permissions.may(AccountKind.STAFF, false,
				Set.of("AUDITOR"), professors));
	}

	@Test
	public void aProfessorSeesTheirOwnDepartmentsProfessors() {

		EntityProfessor cs = new EntityProfessor("A CS", "a@sies.edu.in",
				Department.COMPUTER_SCIENCE, "Professor");
		EntityProfessor chem = new EntityProfessor("B CH", "b@sies.edu.in",
				Department.CHEMISTRY, "Professor");

		assertEquals(List.of(cs), Permissions.ownDepartmentsProfessors(AccountKind.PROFESSOR,
				Set.of("COMPUTER_SCIENCE"), List.of(cs, chem)));
		assertEquals("the office sees them all", 2, Permissions.ownDepartmentsProfessors(
				AccountKind.STAFF, Set.of(), List.of(cs, chem)).size());
	}

	@Test
	public void whoKeepsTheRollIsTheServersAnswer() {

		for (Permissions.Capability what : ROSTER) {

			// actor_may_keep_a_roll(): the office, an administrator, or the head of a
			// department. A professor who heads one is offered the screens; one who does not
			// is not, because the server would refuse the push and the correction would live
			// on one phone and nowhere else.
			assertTrue("a head of department keeps their department's roll: " + what,
					Permissions.may(AccountKind.PROFESSOR, true, what));

			assertFalse("a professor who heads nothing does not: " + what,
					Permissions.may(AccountKind.PROFESSOR, false, what));

			assertTrue("the office keeps the roll: " + what,
					Permissions.may(AccountKind.STAFF, true, what));
		}
	}

	@Test
	public void anInstallThatHasNeverAskedIsPermitted() {

		// An install that signed in before any of this was recorded, and a build with no
		// server to sign in to at all. Refusing would leave an app that can do nothing, which
		// is the same trade SignInGuard makes for the same reason -- and DeviceIdentity's
		// default for the flag is true for exactly this case.
		for (Permissions.Capability what : Permissions.Capability.values()) {
			assertTrue("an unknown account must not lock the app: " + what,
					Permissions.may(null, true, what));
		}
	}

	/**
	 * Attendance, which is the whole reason a class representative has an account.
	 * <p>
	 * Taking a register, correcting one, editing the lecture it was taken in, duplicating a
	 * slot, clearing or deleting a record, importing marks from a file: a student does all of
	 * it. This is a list of screens that must stay ungated, held here because the easy mistake
	 * when adding a capability is to reach for one screen too many — and the one screen too
	 * many is the one that turns a CR's account back into something that cannot do its job.
	 */
	@Test
	public void aStudentKeepsEveryPartOfAttendance() throws IOException {

		List<String> gated = new ArrayList<>();

		for (String screen : List.of(
				"FragmentTakeAttendance.java",     // calling the roll
				"FragmentAttendance.java",         // one register: edit, duplicate, clear, delete
				"FragmentAttendancePicker.java",   // a day at a time
				"FragmentEditLecture.java",        // the lecture a register belongs to
				"FragmentLectureList.java",        // and the way into a new one
				"FragmentImportAttendance.java")) {

			if (withoutComments(read(FRONTEND + "/" + screen)).contains("Permissions")) {
				gated.add(screen);
			}
		}

		assertTrue("these are attendance, and attendance is what a student account is for: "
						+ gated, gated.isEmpty());
	}

	@Test
	public void everyEditorRefusesOnArrival() throws IOException {

		for (Map.Entry<String, String> editor : EDITORS.entrySet()) {

			String source = withoutComments(read(FRONTEND + "/" + editor.getKey()));

			assertTrue(editor.getKey() + " has to check for itself: it is the one check that "
							+ "cannot be forgotten when somebody adds another way in",
					source.contains("Permissions.Capability." + editor.getValue()));

			assertTrue(editor.getKey() + " has to leave rather than show a form whose save "
							+ "would be refused",
					source.contains("popBackStack"));
		}
	}

	@Test
	public void everyControlThatLeadsToAnEditorAsksFirst() throws IOException {

		List<String> unguarded = new ArrayList<>();

		for (Path file : javaFilesUnder(FRONTEND)) {

			String name = file.getFileName().toString();

			if (EDITORS.containsKey(name)) {
				// The destinations themselves, covered above.
				continue;
			}

			String source = withoutComments(Files.readString(file, StandardCharsets.UTF_8));

			boolean leadsToAnEditor = source.contains("_to_addStudent")
					|| source.contains("_to_addProfessor")
					|| source.contains("_to_addCourse")
					|| source.contains("_to_editStudent")
					|| source.contains("_to_editBatch");

			if (leadsToAnEditor && !source.contains("Permissions.Capability")) {
				unguarded.add(name);
			}
		}

		assertTrue("these offer a way into an editor without asking whether this account may "
						+ "use it; ask viewModel.may(...) first: " + unguarded,
				unguarded.isEmpty());
	}

	// ── Helpers, the same shape as SignInGuardTest's ─────────────────────

	private static String withoutComments(String source) {
		return source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
	}

	private static List<Path> javaFilesUnder(String relative) throws IOException {

		try (Stream<Path> files = Files.walk(repositoryRoot().resolve(relative))) {
			return files.filter(path -> path.toString().endsWith(".java")).sorted().toList();
		}
	}

	private static String read(String relative) throws IOException {
		return Files.readString(repositoryRoot().resolve(relative), StandardCharsets.UTF_8);
	}

	private static Path repositoryRoot() throws IOException {

		File directory = new File("").getAbsoluteFile();

		for (int depth = 0; depth < 5 && directory != null; depth++) {

			if (new File(directory, "app/src/main/java").isDirectory()) {
				return directory.toPath();
			}
			directory = directory.getParentFile();
		}
		throw new IOException("no app module above " + new File("").getAbsolutePath());
	}
}
