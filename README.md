<p align="center">

<br />

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./docs/assets/streamarr-lockup-on-dark.svg">
  <img src="./docs/assets/streamarr-lockup-on-light.svg" width="425" alt="Streamarr logo">
</picture>

<br />
<br />
<br />

<a href="LICENSE">
<img alt="GPL 3.0 License" src="https://img.shields.io/badge/license-GPL--3.0-orange.svg"/>
</a>

<a href="https://github.com/streamarr/streamarr-server/commit/0d33b22cf3dbb7efef179d48c1d9163698a5062e">
<img alt="Streamarr since 2022" src="https://img.shields.io/badge/since-2022-blue"/>
</a>

<a href="https://sonarcloud.io/summary/new_code?id=streamarr_streamarr-transcode-worker">
<img alt="Code Coverage" src="https://sonarcloud.io/api/project_badges/measure?project=streamarr_streamarr-transcode-worker&metric=coverage"/>
</a>

<a href="https://sonarcloud.io/summary/new_code?id=streamarr_streamarr-transcode-worker">
<img alt="Security Rating" src="https://sonarcloud.io/api/project_badges/measure?project=streamarr_streamarr-transcode-worker&metric=security_rating"/>
</a>

</p>

# Streamarr Transcode Worker

Streamarr Transcode Worker handles media processing for [Streamarr](https://github.com/streamarr/streamarr-server). It inspects video files, remuxes compatible streams, and transcodes video for HLS playback. The server assigns the work and serves the resulting video to your devices.

**Status: Active development.**

## Getting Started

To run Streamarr with a worker, see the server's [Distributed Transcoding](https://github.com/streamarr/streamarr-server/blob/main/docs/distributed-transcoding.adoc) guide. It covers Docker Compose, Kubernetes, shared media storage, and hardware transcoding.

To build and run the worker from source, see [Developer Setup](docs/dev-setup.md).

## Capacity

Each worker grants the server a separate capacity for each kind of work, as [ADR 0074](https://github.com/streamarr/streamarr-adr/blob/main/adr/0074-workers-grant-probe-capacities-and-playback-probes-go-first.adoc) decides. The server never sends work beyond a granted capacity.

| Capacity | Work | Value |
| --- | --- | --- |
| Playback slots | Job attempts that encode the video | `TRANSCODE_WORKER_SLOTS`, 1 by default |
| Playback probe capacity | Probes that a playback request waits for | 2 |
| Background probe capacity | Other probes, such as a library scan's | Adapts from 1 to the cores available to the JVM, starting at 4. `TRANSCODE_WORKER_PROBE_CAPACITY` fixes it instead |
| Keyframe packet scan capacity | Keyframe packet scans and bitrate scan chunks | 0 while any job attempt runs, and 1 once no job attempt has run for 30 s |
| Subtitle extraction capacity | Subtitle extraction attempts | `TRANSCODE_WORKER_SUBTITLE_EXTRACTION_CAPACITY`, 1 by default |

A bitrate scan chunk lists the packets of a run of keyframe intervals with ffprobe and reports each video and audio stream's bytes and packets in each interval ([ADR 0054](https://github.com/streamarr/streamarr-adr/blob/main/adr/0054-workers-measure-each-stream-bitrate-and-a-copy-advertises-its-measured-peak.adoc)). The worker advertises the stream measurement version whose chunks it runs, and the server sends chunks only to a worker that lists the server's version.

Probes never take a playback slot, and job attempts never take a probe capacity. A job attempt that copies the video, with or without an audio encode, takes no playback slot either. The worker runs as many copies as its heap holds at up to 256 MiB of FFmpeg's output each, after the encodes' memory and a 512 MiB reserve, and refuses a copy beyond them with `JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED`, so the server can start it on another worker. A worker whose heap holds no copy refuses every copy that way. The worker refuses an encode beyond the slots with `JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED`. A left variant can [make room](#pauses-and-room) before a refusal. The JVM sizes its heap from the container's memory limit, so a worker with more memory runs more copies. A playback probe can also use a free unit of the background probe capacity, so it never waits behind a scan.

The background probe capacity grows by 1 when a probe ends while at least half of it is in use. A brake halves it when a job attempt starts, and when a job attempt produces below 2.10× real time over 15 s. A brake also halves it when the server cancels a background or playback probe at the server's probe timeout, so a busy disk lowers it while nothing plays; only a probe that started after the latest brake applies that brake, and a probe that ends at the timeout never grows the capacity. A brake for a slow job attempt or a timed-out probe waits until 15 s have passed since the previous brake. After a brake, the capacity does not grow for 30 s. A probe that started before a brake that a timed-out probe applied, and then times out too, shows congestion, because the two timed out together. From the capacity at that moment upward, the capacity then grows by 1 only once every probe that ran at its previous growth has ended, and never while a background or playback probe has run for a quarter of the probe timeout, which the worker reads from the age of that timed-out probe. The congestion clears when the capacity grows back to its maximum. Each media segment's production time leaves out the time the worker waited for an earlier upload, so the brake measures the encoder.

`TRANSCODE_WORKER_SLOTS` decides how many encodes the worker runs. `TRANSCODE_WORKER_PROBE_CAPACITY` only fixes the background probe capacity and turns the adaptation off. Leave it unset unless the host's disks cannot take as many probes as its cores.

Background probes, keyframe packet scans and bitrate scan chunks run at nice 19, and playback probes at the worker's own priority. While probes run, the worker logs a summary each minute, with each capacity and the brakes since the previous summary. [Developer Setup](docs/dev-setup.md#configuration) lists every setting.

## Pauses and Room

Several server instances can share a worker. Each one sends viewer status for its job attempts: what a job attempt is for, whether a seek waits for it, and where its viewer is. The worker then chooses for all of them together, as [ADR 0137](https://github.com/streamarr/streamarr-adr/blob/main/adr/0137-the-worker-decides-which-job-attempts-pause-from-what-the-server-says-about-each-viewer.adoc) decides. A job attempt's lead is the media that it stored itself, without a gap, after its viewer's position.

| What the worker does | When | Until |
| --- | --- | --- |
| Pauses a job attempt for a seek | A seek of any viewer waits, and the lead outlasts the longest pause, the longest media segment ahead and a margin of 3 s | The seek has its first media segment, the lead no longer suffices, or 3 s have passed |
| Holds a job attempt back | The lead is longer than 60 s | The lead has fallen to 30 s |
| Stops a left variant to make room | The worker is full, and the preemption policy of a start allows it | |

A job attempt whose viewer's position is unknown never pauses. After a pause for a seek, a job attempt runs for at least as long as it paused and stores a media segment before it can pause for a seek again. [Developer Setup](docs/dev-setup.md#configuration) lists the settings.

A left variant makes room only for the same kind of work: an encode for an encode, and a copy for a copy. The left variant of the start's own stream session goes first. Another stream session keeps its left variant until the variant that its player asks for runs. The start then waits until the left variant's FFmpeg has exited, for at most 5 s. The worker tells the server instance that started the left variant why it stopped. When no left variant can make room, the worker refuses the start at once.

A server instance that sends no viewer status lists the job attempts to pause instead. The worker obeys these lists for that instance's own job attempts and never chooses one of them itself.

## Probe Reports

The worker ends a probe attempt that succeeded, that failed or that found no free unit with one `ReportProbeAttempt` call that carries the attempt's probe report ([ADR 0062](https://github.com/streamarr/streamarr-adr/blob/main/adr/0062-a-worker-sends-each-probe-report-in-a-call-of-its-own.adoc)). The worker session carries no part of a probe report.

A probe attempt that the server canceled has no probe report. The worker answers every cancel command with one `ProbeAttemptEndedWithoutReport` event on the worker session, and after the command arrives it opens no report call for the attempt. When the probe still runs, the worker stops the probe and sends the event once the probe has ended. When the attempt's report waits for a report call, the worker discards the report and sends the event. When the attempt's report call is open, the worker ends the call and sends the event. When the worker has no probe, no waiting report and no open report call for the attempt, it sends the event at once. The probe's unit is free before the event leaves. The worker sends no event for a worker session that has ended.

The server states how many report calls it accepts from the worker at once when it accepts the worker session. The worker keeps no more report calls open and makes its other probe reports wait. Of the waiting reports, those of playback probes go first, then the others, and first in, first out within each of the two. Of its report calls, the worker keeps 2, the playback probe capacity, for the reports of playback probes: the other reports hold at most the server's limit less 2 report calls at once, and 1 report call at a limit of 1 or 2. The report of a playback probe takes any free report call up to the limit. A limit of 0 states no limit, and the worker then keeps no report call.

The server states four limits on a probe report as well, and the worker checks each report against them before it opens the report call. When the chosen video stream holds more keyframes than the keyframe limit, the report states the keyframes as unavailable for that reason and holds neither keyframe positions nor a measurement, so the server encodes the file's video. When a measurement holds more keyframe intervals than the interval limit, added up over the measured streams, a probe or a keyframe packet scan leaves the measurement out and keeps the keyframe positions, and a bitrate scan chunk fails with `PROBE_FAILURE_RESULT_TOO_LARGE`. A probe report that is then still longer than the length limit, or whose result is then longer than the result length limit, fails its probe attempt with the same failure. A limit of 0 states no limit.

The upload deadline, `TRANSCODE_WORKER_UPLOAD_DEADLINE`, bounds a report call as it bounds a segment upload. The worker opens each call with that gRPC deadline, which covers the whole call, from its opening to the server's answer, and the server sees it. The worker sends a message only when gRPC's flow control lets the call take it, and a call that the server stops reading ends at the deadline.

The worker never sends a probe report twice. A report call ends without the server's answer when the server refuses the call, when the transport fails, when the upload deadline passes, or when the answer names another length than the report's. The worker then logs the failure with the probe attempt, discards the report and sends one `ProbeAttemptEndedWithoutReport` event for the attempt, so the server no longer counts the probe. The worker session stays open, and the server runs the probe again. A report call that the server answered sends no event.

## Subtitle Extraction

A subtitle extraction attempt is one request from the server to extract the subtitle tracks of one media file. The server starts an attempt with a `StartSubtitleExtractionCommand` on the worker session. The worker states subtitle extraction version 1 and its subtitle extraction capacity when it registers. The server starts an attempt only on a worker that states the server's version. The server also starts an attempt only while the worker has a free unit of its subtitle extraction capacity.

The worker extracts SubRip, Advanced SubStation Alpha (ASS), SubStation Alpha (SSA), Web Video Text Tracks (WebVTT) and MP4 timed text (`mov_text`) tracks. The worker converts each of these tracks to a WebVTT document. The worker also keeps the original document of each SubRip, ASS or SSA track. A SubRip cue or an ASS or SSA line that is not UTF-8 is converted from the Windows code page of the track's language. A track without a language, or with a language that has no code page of its own, is converted from windows-1252. When the attempt holds an ASS or SSA track, the worker also extracts the font attachments of the media file, whatever happens to that track. A track in an image format, such as PGS or DVD subtitles, fails with `SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC`.

The worker sends the whole attempt in one `ReportSubtitleExtractionAttempt` call ([ADR 0113](https://github.com/streamarr/streamarr-adr/blob/main/adr/0113-a-worker-reports-each-subtitle-extraction-attempt-in-one-call-of-its-own.adoc)). The call carries each document, each font and the attempt's result. The result holds one result for each track, or one failure when the worker judged none of the tracks. The result of an extracted track gives the track's cue count and the track's lost lines by reason. A lost line is one cue of the source track that does not appear in the WebVTT document.

The server states limits on a report when it accepts the worker session. A document that is longer than its limit fails its track with `SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE`. A font that is longer than its limit fails with `SUBTITLE_FONT_FAILURE_TOO_LARGE`. The other tracks and fonts of the attempt are still reported. An attempt that names more tracks than the server's track limit fails with `SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST`.

An attempt that starts while every unit of the capacity runs an extraction fails with `SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY`. The worker sends that failure in a report call of its own. The attempt's unit becomes free when the extraction ends, before the report call opens. A subtitle extraction never takes a playback slot or a probe capacity.

The worker answers a `CancelSubtitleExtractionCommand` with one `SubtitleExtractionAttemptEndedWithoutReport` event on the worker session. The worker never answers a cancel command with a report call. When the extraction still runs, the worker stops the extraction and then sends the event. When the attempt's report call is open, the worker ends the report call and then sends the event. When the worker no longer runs the attempt, the worker sends the event at once.

The upload deadline, `TRANSCODE_WORKER_UPLOAD_DEADLINE`, bounds a subtitle report call as it bounds a probe report call. A report call ends without the server's answer when the server refuses the call, when the transport fails, when the upload deadline passes, or when the answer names another length than the report's. The worker then sends one `SubtitleExtractionAttemptEndedWithoutReport` event. The worker never opens a second report call for an attempt. The worker sends no report and no event for a worker session that has ended.

The `streamarr.worker.subtitle_lost_lines` counter counts the lost lines of the extracted tracks. Its `reason` tag is `not_utf8`, `ass_drawing` or `other`. The worker also logs one warning for each track that lost lines.

## Encoders

At startup the worker gives each codec family one encoder backend and reports it when it registers. Every job of that codec family runs that backend. The worker tries each hardware encoder that FFmpeg lists with a one-frame test encode. A hardware encoder becomes usable only if it passes that encode and the worker knows how to force the job's codec profile, tier and level on it. The software encoder (libx264, libx265 or libsvtav1) becomes usable if it passes the same encode.

When a codec family has several usable encoders, the worker always picks them in this order:

1. A hardware encoder that [ADR 0037](https://github.com/streamarr/streamarr-adr/blob/main/adr/0037-worker-delivers-fmp4-segments-from-ffmpeg-stdout.adoc) lists as keyframe-verified
2. Any other hardware encoder
3. The software encoder

Among equally verified hardware encoders, the API decides: NVENC, QSV, AMF, VideoToolbox, then VAAPI. A host therefore always resolves a codec family to the same backend, and a variant's replacement attempts keep the backend of its first job attempt.

The worker also reports the outputs beyond 8-bit SDR that each encoder writes: 10-bit video, PQ, HLG, and Dolby Vision profile 5 or 10.0 reshaped into PQ. libx265, SVT-AV1 and hevc_nvenc run a one-frame test encode of each output at startup, and the worker reports an output only when that encode writes it. A host whose GPU encodes HEVC Main 10 therefore encodes HDR video on hevc_nvenc. The filters run on the CPU, and hevc_nvenc takes their frames. h264_nvenc encodes 8-bit SDR only, and the worker reports no such output for any other hardware encoder.

A Dolby Vision profile 5 source that hevc_nvenc encodes to PQ is the one job that decodes in hardware. NVDEC decodes the source, and the GPU scales it and reshapes it with its RPUs (`scale_cuda` and `tonemap_cuda`), so the frames stay on the GPU until hevc_nvenc. The GPU chain declares every frame BT.2020 PQ before `tonemap_cuda`, because a profile 5 stream declares no transfer, and some streams declare the IPT-C2 matrix, which `tonemap_cuda` cannot read without an RPU. A picture that reaches `tonemap_cuda` without its RPU, such as one whose RPU FFmpeg cannot read, therefore comes out unreshaped, and the job keeps every picture. `tonemap_cuda` computes the conversion for each pixel. On a GPU with few multiprocessors from before Ampere, `tonemap_cuda` would otherwise look the conversion up in a 3D table, and that table's colours are further from the exact value than ADR 0013 allows. A one-frame test encode of that chain runs at startup, after the CPU reshape's own test encode passed. When it fails, the job decodes and reshapes on the CPU, as every other job does. The GPU picture is not bit-equal to the CPU picture. These jobs also keep the CPU filters:

- an interlaced source, whose deinterlacer takes frames from system memory
- a profile 10.0 source, which is AV1
- any job on the software encoder

NVDEC refuses a picture outside the sizes it decodes, such as one smaller than 144x144. FFmpeg then decodes in software, the GPU filters fail the job attempt, and the worker reports a hardware encoder failure for that job alone and keeps offering hevc_nvenc. The server places that job on the software encoder, as it does when the driver refuses an encode session. A GPU whose memory cannot hold the job's frames sends that job the same way. When the GPU chain fails for any other NVENC or CUDA error, also a CUDA error that stops NVDEC from starting, the worker stops offering hevc_nvenc until every test encode passes again ([ADR 0044](https://github.com/streamarr/streamarr-adr/blob/main/adr/0044-encoder-headroom-and-the-preset-scale.adoc)), and the stream continues on libx265 with the CPU reshape.

## Architecture

The worker runs as a separate Java service. It connects to the server over gRPC, reads files from a shared media library, reads FFmpeg's fragmented MP4 output from a pipe, and uploads each HLS media segment back to the server. Workers can run alongside the server or on other machines.

The server owns the worker protocol; this repository consumes its published Java SDK. See the [Architecture Decision Records](https://github.com/streamarr/streamarr-adr) for the design rationale.

## Contributing

See [Developer Setup](docs/dev-setup.md#contributing) for testing, formatting, and commit conventions. [Image Validation](docs/image-validation.md) covers testing the container locally, and [Releases](docs/releases.md) explains how versions and images are published.

## Attribution

Worker images include FFmpeg and ffprobe built by [Streamarr's fork](https://github.com/streamarr/streamarr-ffmpeg) of the pinned FFmpeg build. See [Third-Party Notices](THIRD_PARTY_NOTICES.md) for licenses, attribution, and corresponding source information.
