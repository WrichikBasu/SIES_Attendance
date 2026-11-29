package in.basulabs.siesattendance.server.web;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;

import jakarta.servlet.http.HttpServletRequest;

/**
 * A CSV request body, read with a ceiling.
 * <p>
 * The two CSV endpoints used to take the body as a {@code @RequestBody String}, and then
 * checked its length. By then the whole body was already in memory, and a body of a hundred
 * megabytes was the server running out of heap and answering 500 rather than the 413 the check
 * was written to give (R2). This keeps at most one character past the ceiling: a
 * {@code Content-Length} that already says too much is refused without keeping any of it, and a
 * body that does not say is refused as soon as it passes the ceiling. Either way the rest is
 * read and thrown away, so that the client hears the answer.
 */
final class CsvBody {

	/** The most bytes one character can take in UTF-8, for comparing with Content-Length. */
	private static final int MAX_BYTES_PER_CHARACTER = 4;

	/**
	 * How much of a refused body is read and thrown away so the client hears the 413. A
	 * server that answers and closes while the client is still sending is, to most clients, a
	 * connection reset and not an answer; Tomcat swallows only 2 MB by itself. Past this the
	 * connection is closed after all, rather than reading without end.
	 */
	private static final long MAX_DISCARDED_BYTES = 256L << 20;

	private CsvBody() {
	}

	/**
	 * The body as text, in the charset the request declares or UTF-8 when it declares none.
	 *
	 * @param maxCharacters the most characters the body may hold
	 * @param tooLarge      the sentence for a body past that, without the count
	 * @throws ApiException 413 when the body is past the ceiling, 400 when it is empty
	 */
	@NonNull
	static String read(@NonNull HttpServletRequest http, int maxCharacters,
	                   @NonNull String tooLarge) throws IOException {

		long declared = http.getContentLengthLong();

		if (declared > (long) maxCharacters * MAX_BYTES_PER_CHARACTER) {
			discardRest(http.getInputStream());
			throw new ApiException(413, "too_large", tooLarge);
		}

		StringBuilder text = new StringBuilder();
		char[] buffer = new char[1 << 14];

		java.io.InputStream body = http.getInputStream();

		try (Reader reader = new InputStreamReader(body, charsetOf(http))) {

			int read;

			while ((read = reader.read(buffer)) != -1) {

				text.append(buffer, 0, read);

				if (text.length() > maxCharacters) {
					text.setLength(0);
					discardRest(body);
					throw new ApiException(413, "too_large", tooLarge);
				}
			}
		}

		if (text.toString().isBlank()) {
			throw new ApiException(400, "empty_file", "The request body held no CSV.");
		}
		return text.toString();
	}

	/** Reads what is left of the body and keeps none of it; see {@link #MAX_DISCARDED_BYTES}. */
	private static void discardRest(@NonNull java.io.InputStream body) throws IOException {

		byte[] buffer = new byte[1 << 16];
		long discarded = 0;
		int read;

		while (discarded < MAX_DISCARDED_BYTES && (read = body.read(buffer)) != -1) {
			discarded += read;
		}
	}

	@NonNull
	private static Charset charsetOf(@NonNull HttpServletRequest http) {

		String declared = http.getCharacterEncoding();

		if (declared == null || declared.isBlank()) {
			return StandardCharsets.UTF_8;
		}

		try {
			return Charset.forName(declared.trim());

		} catch (IllegalCharsetNameException | UnsupportedCharsetException unknown) {
			throw new ApiException(400, "bad_charset",
					"The request names a character set this server does not know: " + declared);
		}
	}
}
