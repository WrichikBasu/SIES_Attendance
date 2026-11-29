package in.basulabs.siesattendance.frontend.adapter;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.checkbox.MaterialCheckBox;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import in.basulabs.siesattendance.R;
import in.basulabs.siesattendance.backend.Department;
import in.basulabs.siesattendance.backend.EntityCourse;
import in.basulabs.siesattendance.backend.Year;

/**
 * The course picker on the export screen, grouped by offering department and then by year.
 * <p>
 * Every course in the register is offered, whatever department or stream it belongs to, because
 * a report often crosses both: a year tutor wants one stream's courses regardless of who
 * teaches them, and a head of department wants their own department's across every stream. With
 * a college's worth of courses in one flat list that was a wall of rows, so they are sectioned:
 * a department, the years under it, and the courses under each year. Sections start closed, and
 * each header says how many of its courses are ticked and can tick or clear all of them at once,
 * which is the selection people actually make ("all of Chemistry's SY courses").
 * <p>
 * Selection is held in the caller's set so the fragment can read it without a transfer step,
 * and search filters what is shown without disturbing what is selected. That distinction
 * matters: narrowing the search must not silently drop courses already ticked. While a search
 * is active every section with a match is shown open, since a result hidden inside a closed
 * section is a result nobody sees.
 */
public class AdapterExportCourses extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

	private static final int TYPE_DEPARTMENT = 0;

	private static final int TYPE_YEAR = 1;

	private static final int TYPE_COURSE = 2;

	/** One row on screen: a department header, a year header or a course. */
	private static final class Row {

		final int type;

		/** The section a header opens, or the year section a course sits in. */
		@NonNull
		final String key;

		@Nullable
		final Department department;

		@Nullable
		final Year year;

		@Nullable
		final EntityCourse course;

		/** For a header, the courses of its section that the search leaves. */
		@NonNull
		final List<EntityCourse> courses;

		Row(int type, @NonNull String key, @Nullable Department department, @Nullable Year year,
		    @Nullable EntityCourse course, @NonNull List<EntityCourse> courses) {
			this.type = type;
			this.key = key;
			this.department = department;
			this.year = year;
			this.course = course;
			this.courses = courses;
		}
	}

	/** Every course offered, regardless of the current search. */
	@NonNull
	private final List<EntityCourse> all = new ArrayList<>();

	/** What the search currently leaves, in section order. */
	@NonNull
	private final List<EntityCourse> visible = new ArrayList<>();

	/** The rows on screen, rebuilt from {@link #visible} and {@link #open}. */
	@NonNull
	private final List<Row> rows = new ArrayList<>();

	/** The sections the user has opened, by key. Ignored while a search is active. */
	@NonNull
	private final Set<String> open = new HashSet<>();

	/**
	 * The caller's set, mutated in place. Deliberately not a copy: the fragment reads it back
	 * directly, and a selection that survives a search has to outlive {@link #visible}.
	 */
	@NonNull
	private final Set<Long> selected;

	/** Fired after any change to {@link #selected}, so the fragment can update its count. */
	@NonNull
	private final Runnable onSelectionChanged;

	@NonNull
	private String needle = "";

	public AdapterExportCourses(@NonNull Set<Long> selected,
	                            @NonNull Runnable onSelectionChanged) {
		this.selected = selected;
		this.onSelectionChanged = onSelectionChanged;
	}

	/**
	 * Replaces the course list and clears any active search. A register with a single
	 * department opens it, since a section with nothing beside it only adds a tap.
	 */
	public void submit(@NonNull List<EntityCourse> courses) {

		all.clear();
		all.addAll(courses);
		all.sort(SECTION_ORDER);
		needle = "";

		open.clear();
		Set<String> departments = new HashSet<>();
		for (EntityCourse course : all) {
			departments.add(departmentKey(course.offeringDepartment));
		}
		if (departments.size() == 1) {
			open.addAll(departments);
		}

		rebuild();
	}

	/** Matches code, topic, department, stream and year, so any of them can be searched for. */
	public void filter(@NonNull String queryText) {
		needle = queryText.trim().toLowerCase(Locale.getDefault());
		rebuild();
	}

	/** Everything about a course that search should match, lowercased and run together. */
	@NonNull
	private static String haystack(@NonNull EntityCourse course) {
		return (course.courseCode + " " + course.courseTopic + " "
				+ course.offeringDepartment + " " + course.stream + " "
				+ course.year + " " + course.courseType).toLowerCase(Locale.getDefault());
	}

	/**
	 * Ticks or clears everything the search leaves, open sections or closed, which is what
	 * makes search plus select-all useful.
	 */
	public void setAllVisible(boolean chosen) {
		choose(visible, chosen);
	}

	/** How many courses the search currently leaves, which is what the select-all label reports. */
	public int visibleCount() {
		return visible.size();
	}

	private void choose(@NonNull List<EntityCourse> courses, boolean chosen) {

		for (EntityCourse course : courses) {
			if (chosen) {
				selected.add(course.courseID);
			} else {
				selected.remove(course.courseID);
			}
		}
		notifyDataSetChanged();
		onSelectionChanged.run();
	}

	// ── Sections ─────────────────────────────────────────────────────────

	/** Department in its declared order, then year, then course code; unset values last. */
	private static final Comparator<EntityCourse> SECTION_ORDER = Comparator
			.comparing((EntityCourse course) -> course.offeringDepartment,
					Comparator.nullsLast(Comparator.naturalOrder()))
			.thenComparing(course -> course.year, Comparator.nullsLast(Comparator.naturalOrder()))
			.thenComparing(course -> course.courseCode == null ? "" : course.courseCode);

	@NonNull
	private static String departmentKey(@Nullable Department department) {
		return department == null ? "-" : department.name();
	}

	@NonNull
	private static String yearKey(@Nullable Department department, @Nullable Year year) {
		return departmentKey(department) + "/" + (year == null ? "-" : year.name());
	}

	/** Lays the visible courses out under their headers, honouring which sections are open. */
	private void rebuild() {

		visible.clear();
		for (EntityCourse course : all) {
			if (needle.isEmpty() || haystack(course).contains(needle)) {
				visible.add(course);
			}
		}

		// Department, then year, in the sorted order the courses already have.
		Map<String, Map<String, List<EntityCourse>>> sections = new LinkedHashMap<>();
		for (EntityCourse course : visible) {
			sections.computeIfAbsent(departmentKey(course.offeringDepartment),
							key -> new LinkedHashMap<>())
					.computeIfAbsent(yearKey(course.offeringDepartment, course.year),
							key -> new ArrayList<>())
					.add(course);
		}

		boolean searching = !needle.isEmpty();
		rows.clear();

		for (Map.Entry<String, Map<String, List<EntityCourse>>> department
				: sections.entrySet()) {

			List<EntityCourse> inDepartment = new ArrayList<>();
			for (List<EntityCourse> inYear : department.getValue().values()) {
				inDepartment.addAll(inYear);
			}

			Department which = inDepartment.get(0).offeringDepartment;
			rows.add(new Row(TYPE_DEPARTMENT, department.getKey(), which, null, null,
					inDepartment));

			if (!searching && !open.contains(department.getKey())) {
				continue;
			}

			for (Map.Entry<String, List<EntityCourse>> year : department.getValue().entrySet()) {

				List<EntityCourse> inYear = year.getValue();
				rows.add(new Row(TYPE_YEAR, year.getKey(), which, inYear.get(0).year, null,
						inYear));

				if (!searching && !open.contains(year.getKey())) {
					continue;
				}

				for (EntityCourse course : inYear) {
					rows.add(new Row(TYPE_COURSE, year.getKey(), which, course.year, course,
							List.of()));
				}
			}
		}

		notifyDataSetChanged();
	}

	private void toggleOpen(@NonNull String key) {

		// While searching every section is shown open, so there is nothing to close.
		if (!needle.isEmpty()) {
			return;
		}

		if (!open.remove(key)) {
			open.add(key);
		}
		rebuild();
	}

	// ── Rows ─────────────────────────────────────────────────────────────

	@Override
	public int getItemViewType(int position) {
		return rows.get(position).type;
	}

	@NonNull
	@Override
	public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {

		LayoutInflater inflater = LayoutInflater.from(parent.getContext());

		if (viewType == TYPE_COURSE) {
			return new CourseHolder(inflater.inflate(R.layout.item_export_course, parent, false));
		}
		return new SectionHolder(inflater.inflate(R.layout.item_export_section, parent, false),
				viewType == TYPE_YEAR);
	}

	@Override
	public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {

		Row row = rows.get(position);

		if (holder instanceof CourseHolder course) {
			course.bind(row);
		} else {
			((SectionHolder) holder).bind(row);
		}
	}

	@Override
	public int getItemCount() {
		return rows.size();
	}

	private static int dp(@NonNull Context context, int value) {
		return Math.round(value * context.getResources().getDisplayMetrics().density);
	}

	/** A department or a year: opens and closes its section, and ticks or clears all of it. */
	class SectionHolder extends RecyclerView.ViewHolder {

		private final ImageView chevron;

		private final TextView title;

		private final TextView count;

		private final MaterialCheckBox checkBox;

		SectionHolder(@NonNull View itemView, boolean isYear) {
			super(itemView);

			chevron = itemView.findViewById(R.id.ivSectionChevron);
			title = itemView.findViewById(R.id.tvSectionTitle);
			count = itemView.findViewById(R.id.tvSectionCount);
			checkBox = itemView.findViewById(R.id.cbSection);

			// A year sits under its department, a step in.
			itemView.setPaddingRelative(dp(itemView.getContext(), isYear ? 24 : 0),
					itemView.getPaddingTop(), itemView.getPaddingEnd(),
					itemView.getPaddingBottom());
			title.setTextAppearance(isYear
					? com.google.android.material.R.style.TextAppearance_Material3_TitleSmall
					: com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);

			itemView.setOnClickListener(v -> {
				int position = getBindingAdapterPosition();
				if (position != RecyclerView.NO_POSITION) {
					toggleOpen(rows.get(position).key);
				}
			});

			// The box, unlike the row, is the selection: every course of the section the search
			// leaves, ticked unless all of them already are.
			checkBox.setOnClickListener(v -> {
				int position = getBindingAdapterPosition();
				if (position == RecyclerView.NO_POSITION) {
					return;
				}
				List<EntityCourse> courses = rows.get(position).courses;
				choose(courses, chosenIn(courses) < courses.size());
			});
		}

		void bind(@NonNull Row row) {

			Context context = itemView.getContext();

			if (row.type == TYPE_DEPARTMENT) {
				title.setText(row.department == null
						? context.getString(R.string.export_no_department)
						: row.department.toString());
			} else {
				title.setText(row.year == null
						? context.getString(R.string.export_no_year)
						: row.year.toString());
			}

			int chosen = chosenIn(row.courses);
			int total = row.courses.size();

			count.setText(chosen == 0
					? context.getResources().getQuantityString(R.plurals.export_section_courses,
					total, total)
					: context.getString(R.string.export_section_selected, chosen, total));

			checkBox.setCheckedState(chosen == 0 ? MaterialCheckBox.STATE_UNCHECKED
					: chosen == total ? MaterialCheckBox.STATE_CHECKED
					: MaterialCheckBox.STATE_INDETERMINATE);

			boolean isOpen = !needle.isEmpty() || open.contains(row.key);
			chevron.setRotation(isOpen ? 90f : 0f);
			itemView.setContentDescription(context.getString(isOpen
					? R.string.cd_section_collapse : R.string.cd_section_expand, title.getText()));
		}

		private int chosenIn(@NonNull List<EntityCourse> courses) {
			int chosen = 0;
			for (EntityCourse course : courses) {
				if (selected.contains(course.courseID)) {
					chosen++;
				}
			}
			return chosen;
		}
	}

	class CourseHolder extends RecyclerView.ViewHolder {

		private final MaterialCheckBox checkBox;

		private final TextView title;

		private final TextView meta;

		CourseHolder(@NonNull View itemView) {
			super(itemView);

			checkBox = itemView.findViewById(R.id.cbCourse);
			title = itemView.findViewById(R.id.tvCourseTitle);
			meta = itemView.findViewById(R.id.tvCourseMeta);

			// Under its year, a step further in than the year itself.
			itemView.setPaddingRelative(dp(itemView.getContext(), 40), itemView.getPaddingTop(),
					itemView.getPaddingEnd(), itemView.getPaddingBottom());

			// The whole row toggles, rather than only the box: a checkbox is a small target
			// in a long list.
			itemView.setOnClickListener(v -> {
				int position = getBindingAdapterPosition();

				if (position == RecyclerView.NO_POSITION) {
					return;
				}

				EntityCourse course = rows.get(position).course;
				if (course == null) {
					return;
				}

				if (!selected.remove(course.courseID)) {
					selected.add(course.courseID);
				}

				// The headers above count what is ticked, so they are redrawn too.
				notifyDataSetChanged();
				onSelectionChanged.run();
			});
		}

		void bind(@NonNull Row row) {

			EntityCourse course = row.course;
			if (course == null) {
				return;
			}

			title.setText(course.courseCode + " – " + course.courseTopic);

			// The department and year are the headers above; the stream and type still say
			// which cohort the course is for.
			meta.setText(course.stream + " · " + course.courseType);
			checkBox.setChecked(selected.contains(course.courseID));
		}
	}
}
