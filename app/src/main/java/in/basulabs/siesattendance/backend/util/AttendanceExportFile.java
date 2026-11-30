package in.basulabs.siesattendance.backend.util;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import in.basulabs.siesattendance.backend.MainDatabase;
import in.basulabs.siesattendance.backend.pojo.ExportRow;

/**
 * The phone's half of the attendance register export: the rows from its own database, and the
 * file the user chose. The workbook itself is {@link AttendanceExporter}'s, which the web
 * console's export uses as well.
 */
public final class AttendanceExportFile {

	private AttendanceExportFile() {
	}

	/**
	 * Writes the workbook for one academic year to {@code destination}. Blocks; call off the
	 * main thread.
	 *
	 * @see AttendanceExporter#build
	 */
	@NonNull
	public static AttendanceExporter.Summary export(@NonNull Context context,
	                                                @NonNull Uri destination, int academicYear,
	                                                int thresholdPercent,
	                                                @NonNull List<CourseGroup> groups,
	                                                @NonNull ExportFilter filter)
			throws IOException {

		List<ExportRow> rows = MainDatabase.getInstance(context).daoAttendance()
				.getExportRowsSync(ExportQueryBuilder.build(academicYear, filter));

		List<AttendanceExporter.Figures> figures = new ArrayList<>(rows.size());

		for (ExportRow row : rows) {
			figures.add(new AttendanceExporter.Figures(row.studentID, row.rollNo,
					row.studentName, row.courseID, row.courseCode, row.held, row.attended));
		}

		// Built before the file is opened, so a failure leaves what was there untouched.
		AttendanceExporter.Workbook workbook = AttendanceExporter.build(figures, academicYear,
				thresholdPercent, groups, filter);

		try (OutputStream out = context.getContentResolver()
				.openOutputStream(destination, "wt")) {

			if (out == null) {
				throw new IOException("Could not open the chosen file.");
			}
			workbook.writeTo(out);
		}

		return workbook.summary;
	}
}
