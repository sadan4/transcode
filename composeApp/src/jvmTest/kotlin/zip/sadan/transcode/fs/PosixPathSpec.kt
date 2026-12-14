package zip.sadan.transcode.fs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class PosixPathSpec :
    FunSpec({
        test("parent") {
            PosixPath.parent("/a/b") shouldBe "/a"
            PosixPath.parent("/a") shouldBe "/"
            PosixPath.parent("/") shouldBe "/"
        }
        test("join") {
            PosixPath.join("/", "x") shouldBe "/x"
            PosixPath.join("/m", "x") shouldBe "/m/x"
        }
        test("relativize") {
            PosixPath.relativize("/m/orig", "/m/orig/extras/x.mkv") shouldBe "extras/x.mkv"
            PosixPath.relativize("/", "/x/y") shouldBe "x/y"
        }
        test("extension") {
            PosixPath.extension("a.B.MKV") shouldBe "mkv"
            PosixPath.extension("noext") shouldBe ""
            PosixPath.extension("/d.ir/noext") shouldBe ""
        }
        test("expandHome replaces a leading ~ or ~/ only") {
            PosixPath.expandHome("~", "/home/u") shouldBe "/home/u"
            PosixPath.expandHome("~/av1", "/home/u") shouldBe "/home/u/av1"
            PosixPath.expandHome("~/av1", "/") shouldBe "/av1"
            PosixPath.expandHome("~bob/av1", "/home/u") shouldBe "~bob/av1"
            PosixPath.expandHome("/m/~/x", "/home/u") shouldBe "/m/~/x"
            PosixPath.expandHome("av1", "/home/u") shouldBe "av1"
        }
        test("name") {
            PosixPath.name("/m/a b.mkv") shouldBe "a b.mkv"
        }
    })
