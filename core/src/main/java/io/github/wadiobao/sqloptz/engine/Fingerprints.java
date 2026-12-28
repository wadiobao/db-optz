package io.github.wadiobao.sqloptz.engine;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Produces a short identifier for a SQL text that is safe to log.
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

    /**
     * Computes a 12-character hex prefix of the SHA-256 hash of {@code sql}.
     *
     * @param sql input SQL text; never {@code null}
     * @return 12-char lowercase hex fingerprint
     */
    public static String hash(String sql) {
        MessageDigest md = SHA256.get();
        md.reset();
        byte[] digest = md.digest(sql.getBytes(StandardCharsets.UTF_8));
        return HEX.formatHex(digest, 0, 6);
    }
}
