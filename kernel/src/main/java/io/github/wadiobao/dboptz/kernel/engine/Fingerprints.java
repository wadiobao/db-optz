package io.github.wadiobao.dboptz.kernel.engine;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Produces a short, literal-free SHA-256 fingerprint safe for logs, SIEM records, and metrics.
 *
 * <p>Reuses a {@link ThreadLocal} SHA-256 {@link MessageDigest} instance per thread to avoid
 * repeated JCA provider lookup overhead on the hot path.
 */
public final class Fingerprints {

    private static final HexFormat HEX = HexFormat.of();
    private static final ThreadLocal<MessageDigest> SHA256 = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    });

    private Fingerprints() {
    }

    /** Computes a 12-character lowercase hex prefix of the SHA-256 hash of {@code text}. */
    public static String hash(String text) {
        MessageDigest md = SHA256.get();
        md.reset();
        byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
        return HEX.formatHex(digest, 0, 6);
    }
}
