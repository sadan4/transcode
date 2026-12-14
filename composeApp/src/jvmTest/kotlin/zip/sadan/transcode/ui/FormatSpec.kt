package zip.sadan.transcode.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class FormatSpec :
    FunSpec({
        test("formatBytes") {
            formatBytes(4509715660) shouldBe "4.2 GiB"
            formatBytes(512) shouldBe "512 B"
            formatBytes(1536) shouldBe "1.5 KiB"
        }
        test("formatDuration") {
            formatDuration(7293.0) shouldBe "2:01:33"
            formatDuration(59.4) shouldBe "0:00:59"
        }
    })
