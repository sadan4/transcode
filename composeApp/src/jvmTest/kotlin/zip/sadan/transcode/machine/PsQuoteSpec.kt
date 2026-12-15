package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class PsQuoteSpec :
    FunSpec({
        test("literal wraps in single quotes") { PsQuote.literal("a b") shouldBe "'a b'" }
        test("literal doubles single quotes") { PsQuote.literal("it's") shouldBe "'it''s'" }
        test("literal leaves dollar and backtick alone") {
            PsQuote.literal($$"$x `y") shouldBe $$"'$x `y'"
        }
        test("array of literals") {
            PsQuote.array(listOf("a", "b'c")) shouldBe "@('a', 'b''c')"
            PsQuote.array(emptyList()) shouldBe "@()"
        }
    })
