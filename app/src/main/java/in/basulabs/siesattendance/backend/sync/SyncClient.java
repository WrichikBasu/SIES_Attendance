package in.basulabs.siesattendance.backend.sync;

import android.content.Context;
import android.content.pm.PackageManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.SSLException;


/**
 * The phone's side of the wire: two calls, over HTTPS, with the token.
 * <p>
 * {@link HttpURLConnection} and nothing else. The alternative is a networking library, and this
 * app would use one feature of it: there are two endpoints, both are JSON over POST and GET, and
 * neither needs interceptors, connection pooling worth tuning, or a serialiser — the body is
 * {@link SyncJson}'s either way. A dependency that brought all that for two methods would be
 * paid for on every build and every security advisory.
 *
 * <h3>Where the pinning is</h3>
 * Not here. Certificate pinning is declared in {@code res/xml/network_security_config.xml} and
 * applied by the platform, which is the only arrangement that cannot be got wrong by a code path
 * that forgot to use the right socket factory. See that file for the pins and for what to do
 * when the certificate is replaced.
 *
 * <h3>Three kinds of failure, and they are not the same</h3>
 * <ul>
 *     <li>{@link Unavailable} — no signal, a timeout, a 5xx. The device keeps its queue and
 *     tries later. This is the ordinary case and must never lose anything.</li>
 *     <li>{@link Unauthenticated} — a 401. The token is no good: the user signs in again, and
 *     the queue waits for them. Retrying would just spend the battery.</li>
 *     <li>{@link Refused} — any other 4xx. The request itself is wrong, so sending it again
 *     cannot help; it is a bug or a client too old for the server, and the only useful thing is
 *     to say so.</li>
 * </ul>
 */
public final class SyncClient {

	/** The server could not be reached, or could not answer. Try again later. */
	public static final class Unavailable extends IOException {

		private static final long serialVersionUID = 1L;

		/** The HTTP status when the server answered with an error, or 0 when nothing answered. */
		private final int status;

		public Unavailable(@NonNull String message, @Nullable Throwable cause) {
			this(message, cause, 0);
		}

		public Unavailable(@NonNull String message, @Nullable Throwable cause, int status) {
			super(message, cause);
			this.status = status;
		}

		/**
		 * The status the server answered with, or 0 when it did not answer at all.
		 * <p>
		 * The two are told apart because they are different problems for different people: no
		 * answer is the phone's signal, and a 5xx is the server's, which no amount of walking
		 * towards a window will fix.
		 */
		public int status() {
			return status;
		}
	}

	/** The token is not valid. Nothing will work until somebody signs in. */
	public static final class Unauthenticated extends IOException {

		private static final long serialVersionUID = 1L;

		public Unauthenticated(@NonNull String message) {
			super(message);
		}
	}

	/** The server understood and refused. Sending it again will not help. */
	public static final class Refused extends IOException {

		private static final long serialVersionUID = 1L;

		private final int status;

		@Nullable
		private final String code;

		public Refused(int status, @NonNull String message) {
			this(status, null, message);
		}

		public Refused(int status, @Nullable String code, @NonNull String message) {
			super(message);
			this.status = status;
			this.code = code;
		}

		/**
		 * Whether the server refused because the account's password has to be changed first,
		 * which nothing but changing it will fix.
		 */
		public boolean passwordMustChange() {
			return "password_rotation_required".equals(code);
		}

		public int status() {
			return status;
		}
	}

	/** Long enough for a slow campus connection, short enough not to hold a worker open. */
	private static final int CONNECT_TIMEOUT_MS = 15_000;

	private static final int READ_TIMEOUT_MS = 30_000;

	@NonNull
	private final Context context;

	@NonNull
	private final String baseUrl;

	public SyncClient(@NonNull Context context) {
		this.context = context.getApplicationContext();
		this.baseUrl = ServerAddress.current(context);
	}

	/** Whether this phone has somewhere to sync to at all. */
	public boolean isConfigured() {
		return !baseUrl.isEmpty();
	}

	/** Whether anybody is signed in, which is to say whether there is a token to send. */
	public boolean isSignedIn() {
		return DeviceIdentity.hasToken(context);
	}

	/**
	 * Sends a batch and returns what the server made of it.
	 * <p>
	 * The caller deletes the intents the server accepted and keeps the ones it rejected; see
	 * {@link OutboxDrain}.
	 */
	@NonNull
	public SyncJson.PushOutcome push(@NonNull List<SyncIntent> intents) throws IOException {
		return SyncJson.parsePushOutcome(call("POST", "/sync/push", SyncJson.writePush(intents)));
	}

	/**
	 * Fetches one page of changes.
	 *
	 * @param watermark where the last pull got to, or {@code ""} for a first pull — which
	 *                  answers with a snapshot rather than a replay
	 */
	@NonNull
	public SyncJson.PullPage pull(@NonNull String watermark, int limit) throws IOException {

		String query = "/sync/pull?limit=" + limit;

		if (!watermark.isEmpty()) {
			query += "&since=" + urlEncode(watermark);
		}

		return SyncJson.parsePull(call("GET", query, null));
	}

	/**
	 * One page of the keys this account may read in a table, for a sweep.
	 *
	 * @param after the last key of the previous page, or empty for the first
	 */
	@NonNull
	public SyncJson.KeyPage keys(@NonNull String table, @NonNull List<Long> after, int limit)
			throws IOException {

		StringBuilder query = new StringBuilder("/sync/keys?table=")
				.append(urlEncode(table))
				.append("&limit=").append(limit);

		if (!after.isEmpty()) {
			query.append("&after=");

			for (int at = 0; at < after.size(); at++) {
				query.append(at == 0 ? "" : ",").append(after.get(at));
			}
		}

		return SyncJson.parseKeys(call("GET", query.toString(), null));
	}

	/**
	 * Ends this session on the server.
	 * <p>
	 * Worth doing rather than only forgetting the token locally: a session is a row, and a
	 * forgotten token stays live for its full fortnight. Signing out of a phone that is being
	 * handed to somebody else should mean the token on it stops working, not that this app has
	 * stopped using it.
	 * <p>
	 * Best effort. A sign-out with no signal still forgets the token here, because refusing to
	 * let somebody out of a session is not a security property; the session then expires on its
	 * own.
	 */
	public void logout() throws IOException {
		call("POST", "/auth/logout", "{}");
	}

	/**
	 * Changes the password of the account this session belongs to.
	 *
	 * <p>Both arrays are wiped before this returns, however it returns. They have to become
	 * Strings on the way into the body — that is what a JSON document is — so what the wiping
	 * buys is that the app itself keeps no copy afterwards, not that the characters were never
	 * in the heap. The server's own {@code changePassword} says the same thing about its side.
	 *
	 * <p>This is the one call that still works when the account is under {@code must_rotate}:
	 * the token filter admits {@code /auth/password} and {@code /auth/logout} and refuses
	 * everything else, so a phone whose first sign-in came with a password somebody else chose
	 * can do exactly two things, and this is the useful one.
	 *
	 * @return how many other sign-ins the change put an end to. The server keeps this session
	 *         and revokes the rest, so a stolen phone's token stops working when the password
	 *         is changed from another one — worth saying out loud on the screen
	 * @throws Refused         if the current password is wrong, the new one is too weak, or it
	 *                         is the same as the old one. The message is the server's own
	 *                         sentence and is meant to be shown
	 * @throws Unauthenticated if this session is no longer valid at all
	 */
	public int changePassword(@NonNull char[] current, @NonNull char[] next)
			throws IOException {

		try {
			String body = "{\"currentPassword\":" + quote(current)
					+ ",\"newPassword\":" + quote(next) + "}";

			String answer = call("POST", "/auth/password", body);

			return SyncJson.numberIn(answer, "otherSessionsRevoked");

		} finally {
			Arrays.fill(current, '\0');
			Arrays.fill(next, '\0');
		}
	}

	/**
	 * What {@code /me} says this account may do, as the phone uses it.
	 *
	 * @param mayKeepARoll whether to offer the roster screens: add a student, correct one,
	 *                     remove one
	 * @param represents   the courses this account is a class representative of right now,
	 *                     or null when the server did not say
	 * @param roles        the roles this account holds right now ({@code ADMIN},
	 *                     {@code OFFICE}, ...), or null when the server did not say
	 * @param importDepartments the departments this account may import students into, or
	 *                     null when the server did not say. {@link #ANY_DEPARTMENT} alone for
	 *                     the office and an administrator, who may import into any
	 * @param batchDepartments the departments whose batches this account keeps, or null when
	 *                     the server did not say. {@link #ANY_DEPARTMENT} alone for an
	 *                     administrator, who keeps every department's
	 * @param appoints     the courses this account may appoint a class representative for, or
	 *                     null when the server did not say
	 * @param readsOnly    the courses this account reads because its department offers them
	 *                     and may not change (V53), or null when the server did not say. Empty
	 *                     from a server at V68 or later
	 * @param teaches      the courses this account coordinates or teaches (V68), which are the
	 *                     ones a professor who is not a head may edit, or null when the server
	 *                     did not say
	 * @param coordinates  the courses this account coordinates (V69), whose coordinator,
	 *                     instructors and batch links a professor who is not a head may also
	 *                     change and remove, or null when the server did not say
	 */
	public record Me(boolean mayKeepARoll, @Nullable List<Long> represents,
	                 @Nullable List<String> roles, @Nullable List<String> importDepartments,
	                 @Nullable List<String> batchDepartments, @Nullable List<Long> appoints,
	                 @Nullable List<Long> coordinatedBatches, @Nullable List<Long> readsOnly,
	                 @Nullable List<Long> teaches, @Nullable List<Long> coordinates) {
	}

	/**
	 * What {@link Me#importDepartments} and {@link Me#batchDepartments} hold for an account
	 * that may act in any department.
	 */
	public static final String ANY_DEPARTMENT = "*";

	/**
	 * Asks the server what this account may do.
	 * <p>
	 * At sign-in and again on every sync. The roll answer changes between terms; the courses a
	 * class representative holds change whenever somebody appoints one or ends an appointment,
	 * and a phone that only asked at sign-in would go on offering a course for weeks after the
	 * appointment ended. The screens consult what was remembered; see {@code Permissions}.
	 *
	 * @param fallback what to answer for the roll when the server does not say. Leaving the
	 *                 app as it was is the right failure: the server refuses what is not this
	 *                 account's anyway, and now says so
	 */
	@NonNull
	public Me me(boolean fallback) throws IOException {

		String body = call("GET", "/me", null);

		List<String> departments = SyncJson.flagAt(body, "imports", "anyDepartment", false)
				? List.of(ANY_DEPARTMENT)
				: SyncJson.textListAt(body, "imports", "departments");

		List<String> batchDepartments = SyncJson.flagAt(body, "batches", "anyDepartment", false)
				? List.of(ANY_DEPARTMENT)
				: SyncJson.textListAt(body, "batches", "departments");

		// Null from a server older than V42, which says nothing about them.
		List<String> coordinated = SyncJson.textListAt(body, "batches", "coordinates");
		List<Long> coordinatedBatches = null;

		if (coordinated != null) {
			coordinatedBatches = new ArrayList<>();
			for (String id : coordinated) {
				coordinatedBatches.add(Long.parseLong(id.trim()));
			}
		}

		return new Me(SyncJson.flagIn(body, "mayKeepARoll", fallback),
				SyncJson.courseIdsIn(body, "represents"),
				SyncJson.textsIn(body, "roles", "role"), departments, batchDepartments,
				SyncJson.courseIdsIn(body, "appoints"), coordinatedBatches,
				// Null from a server older than V53, whose professors read no course they
				// may not change.
				SyncJson.courseIdsIn(body, "readsOnly"),
				// Null from a server older than V68.
				SyncJson.courseIdsIn(body, "teaches"),
				// Null from a server older than V69.
				SyncJson.courseIdsIn(body, "coordinates"));
	}

	/**
	 * A course's roll for one session, with who represents it already.
	 * <p>
	 * Asked of the server rather than read from this phone's tables: the roll a representative
	 * is checked against is the server's, and whether a student has an account is something
	 * the phone is never told.
	 *
	 * @throws Refused when this account may not appoint anybody on that course
	 */
	@NonNull
	public List<SyncJson.OnTheRoll> roll(long courseId, int academicYear) throws IOException {
		return SyncJson.parseRoll(call("GET", "/courses/" + courseId + "/roll?academicYear="
				+ academicYear, null));
	}

	/**
	 * Every batch of a session, for linking to an OE, AEC, IKS or VEC course.
	 * <p>
	 * Asked of the server because this phone holds only its own department's batches (V32),
	 * and those courses take anybody's (V52).
	 */
	@NonNull
	public List<SyncJson.Linkable> linkableBatches(int academicYear) throws IOException {
		return SyncJson.parseLinkable(call("GET", "/batches/linkable?academicYear="
				+ academicYear, null));
	}

	/**
	 * Makes that student the course's class representative for the session.
	 *
	 * @throws Refused when this account may not, or the student is not on the roll
	 */
	public void appoint(long courseId, long studentId, int academicYear) throws IOException {
		call("POST", "/courses/" + courseId + "/representatives",
				representative(studentId, academicYear));
	}

	/**
	 * Ends that student's appointment as the course's class representative for the session.
	 *
	 * @throws Refused when this account may not, or there is no appointment to end
	 */
	public void endAppointment(long courseId, long studentId, int academicYear)
			throws IOException {
		call("POST", "/courses/" + courseId + "/representatives/revoke",
				representative(studentId, academicYear));
	}

	/** The body both of those send: a key travels as digits in a string. */
	@NonNull
	private static String representative(long studentId, int academicYear) {
		return "{\"studentId\":\"" + studentId + "\",\"academicYear\":" + academicYear + "}";
	}

	/** One password as a JSON string, escaped the little that a password can need. */
	@NonNull
	private static String quote(@NonNull char[] password) {

		StringBuilder out = new StringBuilder("\"");

		for (char c : password) {

			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				case '\t' -> out.append("\\t");
				default -> {
					if (c < 0x20) {
						out.append(String.format("\\u%04x", (int) c));
					} else {
						out.append(c);
					}
				}
			}
		}

		return out.append('"').toString();
	}

	// ── Before pointing the phone at a server ────────────────────────────

	/** What answered at an address, asked before the phone is pointed at it. */
	public enum Probe {

		/** This server's API, at this path. */
		SIES,

		/** No host by that name. */
		NO_SUCH_HOST,

		/** The name resolved, and nothing answered in time, or the connection was refused. */
		NO_ANSWER,

		/** It answered over TLS with a certificate this build would not accept. */
		CERTIFICATE,

		/** Something answered, and it is not this server's API: another site, or a wrong path. */
		NOT_SIES
	}

	/** Where the probe asks. Any path under the API would do; this one has no side effects. */
	private static final String PROBE_PATH = "/sync/pull";

	/** Shorter than a sync's: somebody is looking at a dialog while this runs. */
	private static final int PROBE_TIMEOUT_MS = 8_000;

	/**
	 * Asks whether this server's API is at an address, without a session. Blocks; call it off
	 * the main thread.
	 * <p>
	 * There is no open endpoint to ask, so this asks a closed one and reads the refusal. A
	 * request with no token is turned away by the server's token filter before it looks anything
	 * up — no database, no rate limit — with a 401 whose body is
	 * {@code {"code": "unauthenticated", …}}. A 401 with that code is this server; anything else
	 * that answered is not. A health check would say less: any site at all answers 200 at its
	 * root, and a wrong path behind the right host is exactly the mistake to catch here.
	 *
	 * @param address an address {@link ServerAddress#normalise} has been through
	 */
	@NonNull
	public static Probe probe(@NonNull String address) {

		HttpURLConnection connection = null;

		try {
			connection = (HttpURLConnection) new URL(address + PROBE_PATH).openConnection();
			connection.setRequestMethod("GET");
			connection.setConnectTimeout(PROBE_TIMEOUT_MS);
			connection.setReadTimeout(PROBE_TIMEOUT_MS);
			connection.setRequestProperty("Accept", "application/json");

			// A redirect is an answer about somewhere else, and the phone will not follow one
			// when it syncs either.
			connection.setInstanceFollowRedirects(false);

			if (connection.getResponseCode() != HttpURLConnection.HTTP_UNAUTHORIZED) {
				return Probe.NOT_SIES;
			}

			return "unauthenticated".equals(SyncJson.codeIn(read(connection.getErrorStream())))
					? Probe.SIES
					: Probe.NOT_SIES;

		} catch (UnknownHostException e) {
			return Probe.NO_SUCH_HOST;

		} catch (SSLException e) {
			// A pin that does not match lands here too, which is the right sentence for it.
			return Probe.CERTIFICATE;

		} catch (IOException e) {
			return Probe.NO_ANSWER;

		} finally {
			if (connection != null) {
				connection.disconnect();
			}
		}
	}

	// ── The one request method ───────────────────────────────────────────

	@NonNull
	private String call(@NonNull String method, @NonNull String path, @Nullable String body)
			throws IOException {

		String token = DeviceIdentity.token(context);

		if (token == null) {
			throw new Unauthenticated("this device has no session");
		}

		HttpURLConnection connection;

		try {
			connection = (HttpURLConnection) new URL(baseUrl + path).openConnection();

		} catch (IOException e) {
			throw new Unavailable("could not open a connection", e);
		}

		try {
			connection.setRequestMethod(method);
			connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
			connection.setReadTimeout(READ_TIMEOUT_MS);
			connection.setRequestProperty("Authorization", "Bearer " + token);
			connection.setRequestProperty("Accept", "application/json");
			connection.setRequestProperty("X-Device-Install",
					DeviceIdentity.installId(context).toString());
			connection.setRequestProperty("X-App-Version", appVersion());

			if (body != null) {
				connection.setDoOutput(true);
				connection.setFixedLengthStreamingMode(
						body.getBytes(StandardCharsets.UTF_8).length);
				connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");

				try (OutputStream out = connection.getOutputStream()) {
					out.write(body.getBytes(StandardCharsets.UTF_8));

				} catch (IOException e) {
					// Where a push actually connects. openConnection() above does not open
					// anything -- for a request with a body, the socket is made here, and for
					// one without, at getResponseCode() below. So this is the line that throws
					// when the phone has no signal and the sync is a push, and until it was
					// wrapped the ConnectException went out of here as a plain IOException: the
					// worker saw something it did not recognise, told the professor "Could not
					// sync" instead of "Waiting for a connection", and logged a stack trace for
					// the most ordinary event there is.
					throw new Unavailable("could not send the request", e);
				}
			}

			int status;

			try {
				status = connection.getResponseCode();
			} catch (IOException e) {
				throw new Unavailable("no answer from the server", e);
			}

			if (status == HttpURLConnection.HTTP_UNAUTHORIZED) {
				throw new Unauthenticated("the server did not accept this session");
			}

			if (status >= 500) {
				throw new Unavailable("the server answered " + status, null, status);
			}

			if (status >= 400) {
				// The body carries a code and a message meant for a person; the message is the
				// most useful thing there is to report, and it is the server's own words. The
				// raw body is the fallback rather than the first choice, because this string
				// ends up on a screen -- see DeviceIdentity.recordSyncError -- and a
				// professor should not be shown JSON.
				String error = read(connection.getErrorStream());
				String sentence = SyncJson.messageIn(error);

				throw new Refused(status, SyncJson.codeIn(error),
						sentence == null ? error : sentence);
			}

			return read(connection.getInputStream());

		} finally {
			connection.disconnect();
		}
	}

	@NonNull
	private static String read(@Nullable InputStream stream) throws IOException {

		if (stream == null) {
			return "";
		}

		try (InputStream in = stream) {

			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			int count;

			while ((count = in.read(buffer)) != -1) {
				out.write(buffer, 0, count);
			}

			// Not toString(Charset), which arrived in Android 13 and is not there on the
			// Android 8 this app still runs on: decoded from the bytes instead.
			return new String(out.toByteArray(), StandardCharsets.UTF_8);
		}
	}

	/**
	 * A query parameter, encoded as UTF-8.
	 * <p>
	 * By the charset's name, not {@code URLEncoder.encode(String, Charset)}: that overload
	 * arrived in Android 13, and on the Android 8 to 12 phones this app supports the call threw
	 * {@code NoSuchMethodError} the first time a pull carried a watermark -- that is, on every
	 * pull after the first.
	 */
	@NonNull
	static String urlEncode(@NonNull String value) {
		try {
			return java.net.URLEncoder.encode(value, "UTF-8");
		} catch (java.io.UnsupportedEncodingException impossible) {
			// Every Java platform has UTF-8.
			throw new IllegalStateException(impossible);
		}
	}

	/**
	 * This build, for the audit entries the server writes.
	 * <p>
	 * From the package rather than from a constant, so it cannot be a version this build is not.
	 */
	@NonNull
	private String appVersion() {

		try {
			return "sies-attendance/" + context.getPackageManager()
					.getPackageInfo(context.getPackageName(), 0).versionName;

		} catch (PackageManager.NameNotFoundException e) {
			return "sies-attendance/unknown";
		}
	}
}
