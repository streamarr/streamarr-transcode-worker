# Initialization-segment fixtures

Initialization segments (`ftyp` and `moov`) that the worker's pipe recipe wrote with the FFmpeg of
the pinned worker image, `streamarr/streamarr-transcode-worker:0.1.0-SNAPSHOT@sha256:9d2d286c…caa`.
`CodecConfigurationReaderTest`, `InterlacedVideoSignalsTest` and `VideoOutputCheckTest` read the files of the first table and expect the codec strings and fields below.
Each of those files also carries a stereo AAC track, `mp4a.40.2`.

| File | Source and arguments | Video codec string | Picture format |
|---|---|---|---|
| `libx264-1080p60.mp4` | 1920x1080 at 60 fps, `-profile:v high -level:v 42` | `avc1.64002A` | 8-bit 4:2:0 |
| `libx264-1080p30.mp4` | 1920x1080 at 30 fps, `-profile:v high -level:v 40` | `avc1.640028` | 8-bit 4:2:0 |
| `libsvtav1-1080p60.mp4` | 1920x1080 at 60 fps, `-level:v 41` | `av01.0.09M.08` | 8-bit 4:2:0 |
| `libsvtav1-1080p30.mp4` | 1920x1080 at 30 fps, `-level:v 40` | `av01.0.08M.08` | 8-bit 4:2:0 |
| `libx264-high10.mp4` | 64x36, `format=yuv420p10le` | `avc1.6E000A` | 10-bit 4:2:0 |
| `libx264-high444.mp4` | 64x36, `format=yuv444p` | `avc1.F4000A` | 8-bit 4:4:4 |
| `libsvtav1-10bit.mp4` | 64x36, `format=yuv420p10le` | `av01.0.00M.10` | 10-bit 4:2:0 |
| `libx264-1080i-field-coded.mp4` | 1920x1080 woven to 30 interlaced frames, top field first, `-profile:v high -level:v 40 -flags +ildct+ilme` | `avc1.640028` | 8-bit 4:2:0, an SPS that may code fields |
| `libx265-1080i-woven.mp4` | the same interlaced source, `-x265-params level-idc=40` | `hvc1.1.6.L120.90` | 8-bit 4:2:0, a `fiel` box that counts two fields |
| `libx265-1080i-deinterlaced.mp4` | the same interlaced source, `bwdif=mode=send_field:parity=tff:deint=all`, `-r 60`, `-x265-params level-idc=41` | `hvc1.1.6.L123.90` | 8-bit 4:2:0, a `fiel` box that counts one field |
| `libsvtav1-1080i-woven.mp4` | the same interlaced source, `-level:v 40` | `av01.0.08M.08` | 8-bit 4:2:0, a `fiel` box that counts two fields |
| `copy-hvc1.mp4` | stream copy of a libx265 MP4 tagged `hvc1` | `hvc1.1.6.L120.90` | 8-bit 4:2:0 |
| `copy-hev1.mp4` | stream copy of the same libx265 encode from Matroska | `hev1.1.6.L120.90` | 8-bit 4:2:0 |

The sources are 1-second lavfi `testsrc2` pictures with silent audio, and they are not committed.
The two HEVC copies run without the worker's tag rule, so that the reader meets both sample
entries: an MP4 copy keeps the source's `hvc1`, and a Matroska copy becomes `hev1`. The worker
itself writes `hvc1` for both (ADR 0013).

## Rendition jobs

A rendition job's one output holds the video and the audio of every rendition, and the producer
splits its initialization segment into one for each track. `InitializationSegmentSplitTest` splits
each `renditions-*` file and expects each track's initialization segment to equal, byte for byte,
the `track-*` file that FFmpeg writes for that track alone.

| File | Tracks in order | Each track alone |
|---|---|---|
| `renditions-libx264-aac-ac3-flac.mp4` | libx264; AAC stereo at 48 kHz, the only default audio track; AC-3 5.1 at 48 kHz; FLAC stereo at 44.1 kHz | `track-libx264.mp4`, `track-aac.mp4`, `track-ac3.mp4`, `track-flac.mp4` |
| `renditions-libsvtav1-opus-eac3-alac.mp4` | libsvtav1; Opus stereo and E-AC-3 5.1, both default audio tracks; ALAC stereo at 44.1 kHz | `track-libsvtav1.mp4`, `track-opus.mp4`, `track-eac3.mp4`, `track-alac.mp4` |
| `renditions-dolby-vision-truehd-aac.mp4` | a `dvh1` copy of `../sample-entries/dolby-vision-5-dvh1.mp4` with its `dvcC` record; a copy of a TrueHD stereo encode; AAC stereo | `track-dolby-vision.mp4`, `track-truehd.mp4`, `track-aac.mp4` |
| `renditions-stripped-dolby-vision-ac3-aac.mp4` | an `hvc1` copy of the same source at normal compliance, as a copy that strips Dolby Vision runs, so without its `dvcC` record; AC-3 5.1; AAC stereo | `track-stripped-dolby-vision.mp4`, `track-ac3.mp4`, `track-aac.mp4` |

Where FFmpeg writes a fact of the whole output, the files differ. The output's `ftyp` lists `av01`
when any track is AV1, and `dby1` when any track is AC-3, E-AC-3 or TrueHD or carries a Dolby Vision
configuration. The muxer writes that configuration's record only at unofficial compliance or lower,
so the stripped copy lists `dby1` alone too, with no record that shows why. Each track keeps its
own track ID in `tkhd`, `trex` and an `esds` box's ES_ID. FFmpeg enables only the default or first
track of each type. When two audio tracks are default, every track gets an alternate group of its
own.

The source is 3 seconds of lavfi `testsrc2` pictures and sine tones, and it is not committed. It
lasts longer than a fragment, so every output writes its `moov` at its first fragment. A FLAC
output that ends sooner writes the STREAMINFO of the whole encode, with its sample count and MD5.

To record them again, run `src/test/fmp4-recorder/record-initialization-segments.sh` from the
repository root. It needs Docker and Python 3, and `WORKER_IMAGE` names another image to record
with.
