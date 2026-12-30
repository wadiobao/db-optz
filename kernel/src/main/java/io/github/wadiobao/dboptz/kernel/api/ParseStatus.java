package io.github.wadiobao.dboptz.kernel.api;

/**
 * Outcome of parsing a database command or query text.
 *
 * <p>Anything other than {@link #OK} means that no structural information is available. Security
 * policies should treat every status other than {@link #OK} as unknown and fail closed.
 *
 * @since 0.1.0
 */
public enum ParseStatus {

    /** The command was parsed completely and every unit in it was recognised. */
    OK,

    /** The command could not be parsed (empty, unsupported syntax, or partial parse). */
    FAILED,

    /** Parsing exceeded the configured time limit and was abandoned. */
    TIMEOUT,

    /** The command exceeded the configured maximum length and was not parsed. */
    TOO_LONG,

    /** The command exceeded configured structural complexity budgets (e.g. nesting depth or node count). */
    TOO_COMPLEX
}
