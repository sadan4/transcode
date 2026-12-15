package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class WinQuoteSpec :
    FunSpec({
        context("quote follows CommandLineToArgvW rules") {
            val cases =
                listOf(
                    "plain" to "plain",
                    "" to "\"\"",
                    "a b" to "\"a b\"",
                    "tab\there" to "\"tab\there\"",
                    "a\"b" to "\"a\\\"b\"",
                    "a\\b" to "a\\b",
                    "a\\\"b" to "\"a\\\\\\\"b\"",
                    "a b\\" to "\"a b\\\\\"",
                    "a b\\\\" to "\"a b\\\\\\\\\"",
                    "C:/x y/out.mkv" to "\"C:/x y/out.mkv\"",
                    "ünï" to "ünï",
                )
            cases.forEach { [arg, quoted] ->
                test("<$arg>") { WinQuote.quote(arg) shouldBe quoted }
            }
        }

        test("join separates with single spaces") {
            WinQuote.join(listOf("-i", "a b", "")) shouldBe "-i \"a b\" \"\""
        }
    })
