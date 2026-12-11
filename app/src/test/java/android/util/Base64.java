package android.util;

/**
 * Pure-JVM test shim for {@code android.util.Base64} delegating to {@link java.util.Base64},
 * allowing {@code CryptoManager.ratchetDecrypt} to run in pure-JVM unit tests without modifying
 * production code or enabling {@code isReturnDefaultValues}.
 */
public final class Base64 {
	public static final int DEFAULT = 0;
	public static final int NO_PADDING = 1;
	public static final int NO_WRAP = 2;
	public static final int CRLF = 4;
	public static final int URL_SAFE = 8;
	public static final int NO_CLOSE = 16;

	private Base64() {}

	public static String encodeToString(byte[] input, int flags) {
		java.util.Base64.Encoder encoder = ((flags & URL_SAFE) != 0)
			? java.util.Base64.getUrlEncoder()
			: java.util.Base64.getEncoder();
		if ((flags & NO_PADDING) != 0) {
			encoder = encoder.withoutPadding();
		}
		if ((flags & NO_WRAP) != 0) {
			return encoder.encodeToString(input);
		}
		String lineSep = ((flags & CRLF) != 0) ? "\r\n" : "\n";
		byte[] mime = java.util.Base64.getMimeEncoder(76, lineSep.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
			.encode(input);
		return new String(mime, java.nio.charset.StandardCharsets.US_ASCII);
	}

	public static byte[] encode(byte[] input, int flags) {
		return encodeToString(input, flags).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
	}

	public static byte[] decode(String str, int flags) {
		java.util.Base64.Decoder decoder = ((flags & URL_SAFE) != 0)
			? java.util.Base64.getUrlDecoder()
			: java.util.Base64.getDecoder();
		return decoder.decode(str);
	}

	public static byte[] decode(byte[] input, int flags) {
		return decode(new String(input, java.nio.charset.StandardCharsets.US_ASCII), flags);
	}
}
