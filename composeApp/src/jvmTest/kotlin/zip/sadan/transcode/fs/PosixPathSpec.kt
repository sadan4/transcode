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

        context("Windows drive paths") {
            test("parent stops at the drive root, whose parent is /") {
                PosixPath.parent("C:/a/b") shouldBe "C:/a"
                PosixPath.parent("C:/a") shouldBe "C:/"
                PosixPath.parent("C:/a/") shouldBe "C:/"
                PosixPath.parent("C:/") shouldBe "/"
                PosixPath.parent("c:") shouldBe "/"
            }
            test("join, name, relativize") {
                PosixPath.join("C:/", "x") shouldBe "C:/x"
                PosixPath.name("C:/") shouldBe "C:"
                PosixPath.relativize("C:/", "C:/x/y") shouldBe "x/y"
                PosixPath.expandHome("~/v", "C:/Users/u") shouldBe "C:/Users/u/v"
            }
            test("trimDir drops trailing slashes but keeps a root") {
                PosixPath.trimDir("/a/") shouldBe "/a"
                PosixPath.trimDir("/") shouldBe "/"
                PosixPath.trimDir("") shouldBe "/"
                PosixPath.trimDir("C:/a//") shouldBe "C:/a"
                PosixPath.trimDir("C:/") shouldBe "C:/"
                PosixPath.trimDir("C:") shouldBe "C:/"
            }
        }

        test("isAbsolute accepts / and drive paths only") {
            PosixPath.isAbsolute("/x") shouldBe true
            PosixPath.isAbsolute("C:/x") shouldBe true
            PosixPath.isAbsolute("d:/") shouldBe true
            PosixPath.isAbsolute("C:") shouldBe false
            PosixPath.isAbsolute("C:x") shouldBe false
            PosixPath.isAbsolute("rel/x") shouldBe false
            PosixPath.isAbsolute("~/x") shouldBe false
            PosixPath.isAbsolute("") shouldBe false
        }

        test("normalize turns backslashes into slashes for Windows only") {
            PosixPath.normalize("C:\\Users\\me", windows = true) shouldBe "C:/Users/me"
            PosixPath.normalize("D:", windows = true) shouldBe "D:/"
            PosixPath.normalize("~\\v", windows = true) shouldBe "~/v"
            PosixPath.normalize("a\\b", windows = false) shouldBe "a\\b"
            PosixPath.normalize("D:", windows = false) shouldBe "D:"
        }
    })
