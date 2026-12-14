package zip.sadan.transcode.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class FuzzyMatchSpec :
    FunSpec({
        test("an empty query matches the first name") {
            FuzzyMatch.best("", listOf("b", "a")) shouldBe "b"
        }

        test("a same-case prefix beats a prefix in another case") {
            FuzzyMatch.best("Ex", listOf("extras", "Exports")) shouldBe "Exports"
            FuzzyMatch.best("ex", listOf("Extras", "complex")) shouldBe "Extras"
        }

        test("a prefix beats a substring, and an earlier substring beats a later one") {
            FuzzyMatch.best("ova", listOf("Nova", "ovals")) shouldBe "ovals"
            FuzzyMatch.best("ova", listOf("my nova", "Nova")) shouldBe "Nova"
        }

        test("a substring beats a scattered match") {
            FuzzyMatch.best("tv", listOf("t_v", "My TV")) shouldBe "My TV"
        }

        test("letters in order with gaps match, the tightest span first") {
            FuzzyMatch.best("tvs", listOf("the very big show", "TV Shows")) shouldBe "TV Shows"
            FuzzyMatch.best("mvs", listOf("music videos", "movies")) shouldBe "movies"
        }

        test("ties keep the given order") {
            FuzzyMatch.best("a", listOf("xa", "ya")) shouldBe "xa"
        }

        test("nothing matches when a letter is missing or out of order") {
            FuzzyMatch.best("sv", listOf("TV Shows")) shouldBe null
            FuzzyMatch.best("xyz", listOf("abc")) shouldBe null
        }
    })
