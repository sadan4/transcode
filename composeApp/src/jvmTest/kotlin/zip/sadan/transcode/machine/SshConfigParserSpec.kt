package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SshConfigParserSpec :
    FunSpec({
        test("lists concrete host aliases in first-seen order") {
            val text =
                """
                Host sadanvps
                  HostName 1.2.3.4
                host 10.0.0.97 nas
                Host *.example *
                Host !bad good
                Match host foo
                  User x
                """
                    .trimIndent()
            SshConfigParser.hosts(text) shouldBe listOf("sadanvps", "10.0.0.97", "nas", "good")
        }

        test("ignores comments, deduplicates, and skips question-mark patterns") {
            val text =
                """
                # Host commented
                Host a b # trailing
                Host a c?
                Host=d
                """
                    .trimIndent()
            SshConfigParser.hosts(text) shouldBe listOf("a", "b", "d")
        }
    })
