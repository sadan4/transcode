package zip.sadan.transcode.machine

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.printableAscii
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll

class ShellQuoteSpec :
    FunSpec({
        test("quote wraps in single quotes") {
            ShellQuote.quote("abc") shouldBe "'abc'"
        }
        test("quote of empty string") {
            ShellQuote.quote("") shouldBe "''"
        }
        test("quote escapes single quote") {
            ShellQuote.quote("it's") shouldBe "'it'\\''s'"
        }
        test("join quotes and joins with spaces") {
            ShellQuote.join(listOf("ls", "a b")) shouldBe "'ls' 'a b'"
        }
        test("joinForDisplay quotes only when needed") {
            ShellQuote.joinForDisplay(listOf("-c:v", "libsvtav1")) shouldBe "-c:v libsvtav1"
            ShellQuote.joinForDisplay(listOf("")) shouldBe "''"
        }
        test("joinForDisplay round-trips through split") {
            val xs =
                listOf("a b", "it's", $$"$HOME", "", "\"q\"", "plain", "-vf", "back\\slash", "`x`")
            ShellQuote.split(ShellQuote.joinForDisplay(xs)) shouldBe xs
        }
        test("split on whitespace") {
            ShellQuote.split("-map 0 -c:v libsvtav1") shouldBe
                listOf("-map", "0", "-c:v", "libsvtav1")
        }
        test("split handles quotes and backslash escapes") {
            ShellQuote.split("-metadata title=\"a b\" 'c d' e\\ f") shouldBe
                listOf("-metadata", "title=a b", "c d", "e f")
        }
        test("split handles escapes inside double quotes") {
            ShellQuote.split("\"a\\\"b\\\\c\"") shouldBe listOf("a\"b\\c")
        }
        test("split of blank line is empty") {
            ShellQuote.split("   ") shouldBe emptyList()
        }
        test("split keeps explicit empty argument") {
            ShellQuote.split("''") shouldBe listOf("")
        }
        test("split throws on unterminated quote") {
            shouldThrow<IllegalArgumentException> { ShellQuote.split("'oops") }
            shouldThrow<IllegalArgumentException> { ShellQuote.split("\"oops") }
        }

        test("quoted strings survive real sh and split round-trips") {
            val arb =
                Arb.choice(
                    Arb.string(0..40, Codepoint.printableAscii()),
                    Arb.of($$"it's a $test \"x\" `y`", "-rf", "ünï cødé", "line\nbreak"),
                )
            checkAll(arb) { s ->
                val p =
                    ProcessBuilder("sh", "-c", "printf %s " + ShellQuote.quote(s))
                        .redirectErrorStream(false)
                        .start()
                val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
                p.waitFor()
                out shouldBe s
                if ('\n' !in s) {
                    ShellQuote.split(ShellQuote.join(listOf(s))) shouldBe listOf(s)
                }
            }
        }
    })
