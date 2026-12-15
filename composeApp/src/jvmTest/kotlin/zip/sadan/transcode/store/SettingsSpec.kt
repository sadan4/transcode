package zip.sadan.transcode.store

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.QueueGroup
import zip.sadan.transcode.machine.Machine
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.writeText

class SettingsSpec :
    FunSpec({
        fun tmp() = Files.createTempDirectory("settings-spec")

        test("round trip persists across stores") {
            val file = tmp().resolve("settings.json")
            SettingsStore(file).update { it.copy(autoAccept = true) }
            SettingsStore(file).settings.value.autoAccept shouldBe true
        }
        test("update creates missing parent dirs") {
            val file = tmp().resolve("a/b/settings.json")
            SettingsStore(file).update { it.copy(manualHosts = listOf("h")) }
            SettingsStore(file).settings.value.manualHosts shouldBe listOf("h")
        }
        test("missing file gives defaults") {
            val s = SettingsStore(tmp().resolve("settings.json")).settings.value
            s shouldBe Settings()
            s.presets.first() shouldBe Preset.DEFAULT
        }
        test("corrupt json gives defaults and renames file to .bad") {
            val file = tmp().resolve("settings.json")
            file.writeText("{not json")
            SettingsStore(file).settings.value shouldBe Settings()
            file.exists() shouldBe false
            file.resolveSibling("settings.json.bad").exists() shouldBe true
        }
        test("machine settings with machines round trip") {
            val file = tmp().resolve("settings.json")
            val ms = MachineSettings(Machine.Remote("box"), maxConcurrent = 3)
            SettingsStore(file).update { it.copy(machines = it.machines + ms) }
            SettingsStore(file).settings.value.machineSettings(Machine.Remote("box")) shouldBe ms
        }
        test("maxTransfers defaults to 1 and round trips") {
            MachineSettings(Machine.Local).maxTransfers shouldBe 1
            val file = tmp().resolve("settings.json")
            SettingsStore(file).update {
                it.copy(machines = listOf(MachineSettings(Machine.Local, maxTransfers = 3)))
            }
            SettingsStore(file)
                .settings.value
                .machineSettings(Machine.Local)
                .maxTransfers shouldBe
                3
        }
        test("default worker and startup machine round trip") {
            val file = tmp().resolve("settings.json")
            SettingsStore(file).update {
                it.copy(defaultWorker = Machine.Remote("box"), startupMachine = Machine.Local)
            }
            val s = SettingsStore(file).settings.value
            s.defaultWorker shouldBe Machine.Remote("box")
            s.startupMachine shouldBe Machine.Local
        }
        test("queue order defaults to in progress, review, downloaded, queue and round trips") {
            Settings().queueOrder.take(4) shouldBe
                listOf(
                    QueueGroup.InProgress,
                    QueueGroup.ReadyForReview,
                    QueueGroup.Downloaded,
                    QueueGroup.InQueue,
                )
            val file = tmp().resolve("settings.json")
            val order = listOf(QueueGroup.InQueue, QueueGroup.Done)
            SettingsStore(file).update { it.copy(queueOrder = order) }
            SettingsStore(file).settings.value.queueOrder shouldBe order
        }
        test("unknown machine gets defaults") {
            Settings().machineSettings(Machine.Remote("x")).maxConcurrent shouldBe 1
        }
    })
