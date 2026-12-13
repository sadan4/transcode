# Preset builder + codec guidance

## Context
Presets today are a name plus raw ffmpeg args (`Preset.kt`), edited as a shell-quoted text field in Settings. There are also SVT preset/CRF helper fields, which work only when the args contain `-c:v libsvtav1` (`ui/PresetForm.kt`, `ui/SettingsScreen.kt` `PresetsSection`/`SvtFields`). Users need to know ffmpeg flags and codec trade-offs to make a good preset. Goal: build presets from a form, explain each codec's pros and cons, and tell the user what to expect when converting their real files from one codec to another.

User decisions:
- **Builder plus an escape hatch.** Presets store structured builder fields, and the args are generated from them. An "Extra args" field is appended after the generated args. "Custom" mode is today's raw text field. Old presets load as Custom.
- **Guidance in both places.** Settings shows per-codec pros/cons and generic "from X" notes. The Transcode dialog shows notes based on the probed source codecs of the selected files.

## Approach (data model)
One sensible way: keep `Preset(name, args)` and add an optional `builder: PresetBuilder? = null`.
- `args` stays the materialised list that `EncodeScripts.ffmpegArgv`, `requiredEncoders()` and the job store use. Jobs, the scheduler, eligibility checks and persisted jobs are unchanged.
- If `builder != null`, every edit regenerates `args = builder.toArgs()`. If it is null, the preset is Custom and `args` is edited raw.
- Old settings.json and jobs.json decode unchanged: the new field has a default, and `ignoreUnknownKeys` is already set.
- Rejected: a sealed/polymorphic preset type. It breaks existing JSON and every `preset.args` call site for no gain.

`Preset.DEFAULT` stays raw `-map 0 -c:a copy -c:s copy -c:v libsvtav1`, because the original spec requires it to match the script exactly. "Add preset" creates a builder preset.

## Builder model (new `zip.sadan.transcode.preset` package)
`PresetBuilder` (@Serializable):
- `video: VideoCodec` = COPY | AV1_SVT (`libsvtav1`) | HEVC_X265 (`libx265`) | H264_X264 (`libx264`) | VP9 (`libvpx-vp9`)
- `quality: Int?`: CRF. Ranges are 0–63 for SVT and VP9, 0–51 for x264 and x265. Null means encoder default.
- `speed: String?`: SVT `-preset 0..13`; x264/x265 `ultrafast..veryslow`; VP9 `-cpu-used 0..5` (with `-deadline good`). Null means default.
- `tenBit: Boolean`: `-pix_fmt yuv420p10le`
- `filmGrain: Int?`: SVT only, `-svtav1-params film-grain=N` (0–50)
- `maxHeight: Int?`: `-vf scale=-2:'min(H,ih)'` (never upscales)
- `audio: AudioCodec` = COPY | OPUS | AAC | AC3, plus `audioBitrateK: Int?` and `stereoDownmix: Boolean` (`-ac 2`)
- `subtitles: SubtitleMode` = COPY | DROP
- `extraArgs: List<String>`: appended last

`toArgs()` emits, in order:
1. Maps: `-map 0:V` (capital V skips cover-art and attached-picture streams, which the video encoder would otherwise choke on), `-map 0:a?`, then `-map 0:s?` and `-map 0:t?` (fonts for ASS subs) if subs are copied.
2. `-c:v <enc>` followed by quality, speed, pix_fmt, grain and scale flags. VP9 adds `-b:v 0` for CRF mode.
3. `-c:a <copy|libopus|aac|ac3>`, then `-b:a`, then `-ac 2`.
4. `-c:s copy` or `-sn`.
5. The extra args.

`validate()` returns per-field errors (CRF out of range for the codec, film grain on a non-SVT codec, and so on). Switching codec resets `quality` and `speed` to that codec's suggested defaults: SVT crf 30 / preset 6, x265 crf 22 / medium, x264 crf 20 / slow, VP9 crf 32 / cpu-used 2.

## Codec knowledge (`preset/CodecGuide.kt`, pure data, unit-tested)
- **Per video codec:** summary, pros, cons, quality hint by CRF band ("≈ visually lossless", "good", "small/soft"), speed hint, and suggested defaults. The content, in short:
  - AV1/SVT: smallest files (≈30–50% below H.264 at similar quality), royalty-free, film-grain synthesis. Cons: slow at low presets, and older TVs/phones lack hardware decode.
  - HEVC/x265: ≈25–40% below H.264, good HDR10 support, wide TV support. Cons: patent licensing and patchy browser support.
  - H.264/x264: plays everywhere, fast. Cons: biggest files, and 10-bit/HDR is poorly supported by players.
  - VP9: royalty-free, good in browsers. Cons: slow encoder, mostly superseded by AV1.
  - Copy: no quality loss, instant. Cons: no size change.
- **Per audio codec:** Opus is the most efficient lossy codec but needs an mkv/webm/mp4 container. AAC is universal. AC3 is for old receivers/TVs. Copy keeps lossless/Atmos tracks.
- **`notes(source: ProbeResult-derived facts, builder, outputExt): List<Note(severity, text)>`** builds the "what to expect" notes:
  - Efficiency rank: legacy (mpeg2/mpeg4/vc1/wmv) < h264 < vp9 ≈ hevc < av1. Moving to a newer codec gives an expected saving range. Moving to an older codec warns that the file will likely be bigger at the same quality and is only worth it for compatibility. The same codec warns about generation loss, saying this is only worth it to shrink at a lower quality.
  - Any re-encode is lossy, and artifacts in low-bitrate sources get amplified.
  - An HDR source (`color_transfer` smpte2084/arib-std-b67) with an 8-bit target or x264 warns that HDR is lost and colours will look washed out. A 10-bit source with an 8-bit target warns about banding.
  - Audio: lossless (truehd/dts-hd/flac/pcm) to lossy shows a big saving and loses Atmos/DTS:X. Lossy to lossy loses a little quality. Downmix loses surround.
  - Container compatibility: the output extension (keep vs forced .mkv) against the codec. For example AV1/HEVC/Opus into .avi/.wmv/.flv/.ts, or copied PGS subs into .mp4, is flagged with "enable force .mkv".
  - A Custom preset gets notes derived from `requiredEncoders()` mapped back to codec, where possible.
- Generic notes for Settings use the same function with each source codec family listed instead of a probe.

## UI
**Settings → preset card (`ui/SettingsScreen.kt`, extracted to new `ui/PresetEditor.kt`):**
- Name, Duplicate and Delete as today. A Builder / Custom segmented toggle. Builder → Custom copies the generated args into the text field. Custom → Builder resets to builder defaults after a confirm, because the raw args are replaced.
- Builder sections:
  - Video: codec dropdown with the pros/cons blurb under it, plus availability chips showing which online machines have the encoder (`machineService.status` → `Capabilities.encoders`). Then a CRF slider with a live hint, a speed dropdown/slider, a 10-bit switch, film grain (SVT only), and max height (none/2160/1080/720).
  - Audio: codec, bitrate, downmix.
  - Subtitles: copy/drop. Extra args are entered through a `CommitField`.
- An expandable "Converting from…" panel lists the generic notes for this target.
- A read-only monospace preview of the generated ffmpeg args.
- Custom mode: today's args field. `SvtFields` and `PresetForm.withSvt/svtValues/hasSvt` are removed, because the builder supersedes them. `parseArgs` and `parseExtensions` stay.

**Transcode dialog (`ui/TranscodeDialog.kt`, `ui/TranscodeForm.kt`):**
- On open, probe up to 8 selected inputs on the source machine (`model.ffprobe.probe(Location(source, path), size)`), cancellable, in a `LaunchedEffect`. Group the results by video, audio and HDR facts.
- Under the Preset picker, a "What to expect" block shows `CodecGuide.notes` for the selected preset and output ext (it reacts to preset changes and the force-mkv toggle). It shows "based on N of M files" and "probing…" while running. Warnings get the error colour. Notes are advisory only, and enqueue is never blocked.

## Hardware encoders
Left out of v1 (my call): VAAPI/QSV need device-init input flags, and the preset args sit after `-i`. They are still possible via Custom mode.

## Files
- New: `preset/PresetBuilder.kt`, `preset/CodecGuide.kt`, `ui/PresetEditor.kt`
- Modified: `Preset.kt` (add `builder`), `ui/SettingsScreen.kt` (use PresetEditor, drop SvtFields), `ui/PresetForm.kt` (drop SVT helpers), `ui/TranscodeDialog.kt`, `ui/TranscodeForm.kt` (probe facts state)
- Spec doc: `docs/superpowers/specs/2026-12-13-preset-builder-design.md` (this design, committed by path)

## Tests (Kotest, TDD)
- `PresetBuilderSpec`: exact argv for each codec, with and without optional fields. Also cover maps when subs are dropped, VP9 `-b:v 0`, scale filter text, extra args last, and validate() ranges per codec.
- `CodecGuideSpec`: h264→av1 saving note, hevc→h264 bigger warning, HDR→x264 warning, 10-bit→8-bit banding, truehd→opus Atmos note, AV1 into .avi container warning, copy gives no transcode notes.
- `PresetSpec`: old JSON `{name,args}` decodes with `builder == null`. A builder preset round-trips. `requiredEncoders()` works on the generated args.
- Update `PresetFormSpec` (remove SVT tests).

## Verification
- `./gradlew :composeApp:jvmTest`
- Run the app (`./gradlew :composeApp:run`), then:
  1. Settings: add a preset and switch codecs, checking that the hints, chips and args preview update. Switch to Custom and back. Restart and check that the presets persist and the old default is still Custom.
  2. Browser: select an H.264 file and an HEVC HDR file, open Transcode, and check the notes for the AV1 and x264 presets and for a .avi output warning with force-mkv off and on.
  3. Enqueue a short file with a builder preset and confirm that ffmpeg receives the generated args (job log/stderr) and that the output plays.
