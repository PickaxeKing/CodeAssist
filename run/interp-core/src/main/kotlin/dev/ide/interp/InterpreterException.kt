package dev.ide.interp

/** Thrown when the interpreter meets a construct it cannot execute — the honest boundary, never a guess.
 *  Open for [InterpreterSecurityException] (a hook refusal), which boundary handling treats identically. */
open class InterpreterException(message: String) : RuntimeException(message)

/** A RECOVERABLE cannot-load boundary: a value depends on a library class/facade that isn't available to the
 *  interpreter (a Compose icon's `…Kt` facade, an unresolved dependency). Under partial rendering the statement
 *  that hit it is skipped rather than failing the whole preview — one unloadable icon leaves the rest of the UI
 *  intact. A hard [InterpreterException] still aborts (a genuine interpretation gap, not a missing dependency). */
class InterpreterBoundaryException(message: String) : InterpreterException(message)
