package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange

/** An error of [code] over the whole of [at]: what most of the ported checks report. */
internal fun error(at: KtElement, message: String, code: String): Diagnostic {
    val r = at.textRange
    return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, message, code)
}
