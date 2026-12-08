#!/usr/bin/env bash
# Records the initialization segments that CodecConfigurationReaderTest and
# InitializationSegmentSplitTest read.
#
# Every FFmpeg run happens inside the pinned worker image, as record-fixtures.sh does. Each
# recording is the worker's pipe recipe run over a short lavfi source, cut after its ftyp and moov
# boxes. The host needs only Docker and Python 3.
#
#   src/test/fmp4-recorder/record-initialization-segments.sh
#   WORKER_IMAGE=streamarr-worker:local src/test/fmp4-recorder/record-initialization-segments.sh
#
# It writes the recordings into src/test/resources/initialization-segments, wherever it is run from.
set -euo pipefail

IMAGE="${WORKER_IMAGE:-streamarr/streamarr-transcode-worker:0.1.0-SNAPSHOT@sha256:9d2d286c4f192e5e359cd7ead44ca05c7d0c720d491c3d5b4a6becfffcd61caa}"
HERE="$(cd "$(dirname "$0")" && pwd)"
SEGMENTS="$(cd "$HERE/../resources/initialization-segments" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

cat > "$WORK/record.sh" <<'CONTAINER'
set -euo pipefail
cd /work
mkdir -p src out

FF=(ffmpeg -hide_banner -nostdin -loglevel error -y)
TIMING=(-map_metadata -1 -map_chapters -1 -copyts -avoid_negative_ts disabled -start_at_zero
  -max_muxing_queue_size 128)
PIPE=(-map 0:v:0 -map 0:a:0 -map -0:s "${TIMING[@]}")
AAC=(-c:a aac -ac 2 -b:a 128k)
OUT=(-threads 1 -f mp4 -movflags cmaf+delay_moov+skip_trailer+frag_keyframe+frag_discont
  -frag_duration 1000000)

# A 1 s source of the given size, rate and pixel format with stereo AAC, as Matroska.
source() {  # NAME SIZE RATE
  "${FF[@]}" -f lavfi -i "testsrc2=size=$2:rate=$3:duration=1" \
    -f lavfi -i "anullsrc=channel_layout=stereo:sample_rate=48000:duration=1" \
    -c:v ffv1 -c:a pcm_s16le "src/$1.mkv"
}

# The pipe recipe over SRC into out/NAME.mp4, with the codec arguments after the --.
record() {  # NAME SRC -- ARGS...
  local name=$1 src=$2; shift 3
  "${FF[@]}" -i "$src" "${PIPE[@]}" "$@" "${OUT[@]}" "out/$name.mp4"
}

source 1080p60 1920x1080 60
source 1080p30 1920x1080 30
source 64x36 64x36 24

record libx264-1080p60 src/1080p60.mkv -- -c:v libx264 -profile:v high -level:v 42 \
  -vf format=yuv420p -b:v 5000000 -maxrate 5000000 -bufsize 10000000 "${AAC[@]}"
record libx264-1080p30 src/1080p30.mkv -- -c:v libx264 -profile:v high -level:v 40 \
  -vf format=yuv420p -b:v 5000000 -maxrate 5000000 -bufsize 10000000 "${AAC[@]}"
record libsvtav1-1080p60 src/1080p60.mkv -- -c:v libsvtav1 -level:v 41 \
  -vf format=yuv420p -crf 35 -maxrate 5000000 -svtav1-params mbr-overshoot-pct=0:lp=1 "${AAC[@]}"
record libsvtav1-1080p30 src/1080p30.mkv -- -c:v libsvtav1 -level:v 40 \
  -vf format=yuv420p -crf 35 -maxrate 5000000 -svtav1-params mbr-overshoot-pct=0:lp=1 "${AAC[@]}"

# 10-bit and 4:4:4 output, which no variant carries, for the bit depth and chroma subsampling.
record libx264-high10 src/64x36.mkv -- -c:v libx264 -vf format=yuv420p10le "${AAC[@]}"
record libx264-high444 src/64x36.mkv -- -c:v libx264 -vf format=yuv444p "${AAC[@]}"
record libsvtav1-10bit src/64x36.mkv -- -c:v libsvtav1 -vf format=yuv420p10le \
  -svtav1-params lp=1 "${AAC[@]}"

# Interlaced output, which the produced-output check refuses, and its deinterlaced counterpart. The
# source weaves the fields of a 1080p60 picture into 1080i30, top field first. libx264 codes fields
# only when told to, so its interlaced recording asks for field coding; libx265 and libsvtav1 encode
# the woven frames as frames, and FFmpeg's mp4 muxer then writes a fiel box that counts two fields.
"${FF[@]}" -i src/1080p60.mkv -vf tinterlace=mode=interleave_top,setfield=tff -c:v ffv1 \
  -c:a copy src/1080i30.mkv
record libx264-1080i-field-coded src/1080i30.mkv -- -c:v libx264 -profile:v high -level:v 40 \
  -flags +ildct+ilme -x264opts tff=1 -vf format=yuv420p -b:v 5000000 "${AAC[@]}"
record libx265-1080i-woven src/1080i30.mkv -- -c:v libx265 -profile:v main -tag:v hvc1 \
  -x265-params level-idc=40:high-tier=0:pools=none:log-level=error -vf format=yuv420p \
  -b:v 5000000 "${AAC[@]}"
record libx265-1080i-deinterlaced src/1080i30.mkv -- -c:v libx265 -profile:v main -tag:v hvc1 \
  -x265-params level-idc=41:high-tier=0:pools=none:log-level=error \
  -vf bwdif=mode=send_field:parity=tff:deint=all,format=yuv420p -r 60 -b:v 5000000 "${AAC[@]}"
record libsvtav1-1080i-woven src/1080i30.mkv -- -c:v libsvtav1 -level:v 40 \
  -vf format=yuv420p -crf 35 -maxrate 5000000 -svtav1-params mbr-overshoot-pct=0:lp=1 "${AAC[@]}"

# HEVC copies without the worker's tag rule, so that the reader meets both sample entries: an MP4
# source keeps its hvc1 sample entry, and a Matroska source becomes hev1.
X265=(-c:v libx265 -profile:v main -x265-params level-idc=40:high-tier=0:pools=none:log-level=error
  -vf format=yuv420p -b:v 5000000)
"${FF[@]}" -i src/1080p30.mkv "${X265[@]}" -tag:v hvc1 "${AAC[@]}" src/hevc.mp4
"${FF[@]}" -i src/1080p30.mkv "${X265[@]}" "${AAC[@]}" src/hevc.mkv
record copy-hvc1 src/hevc.mp4 -- -c:v copy -c:a copy -b:a 0
record copy-hev1 src/hevc.mkv -- -c:v copy -c:a copy -b:a 0

# A rendition job's one output holds the video and several audio tracks, and the producer splits
# its initialization segment into one for each track. Each track-* recording is what FFmpeg writes
# for that track alone, which the split must reproduce. The source lasts 3 s, so every output writes
# its moov at its first fragment, before the FLAC encoder's last packet completes its STREAMINFO.
"${FF[@]}" -f lavfi -i "testsrc2=size=64x36:rate=24:duration=3" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=3" \
  -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=3" \
  -f lavfi -i "sine=frequency=880:sample_rate=44100:duration=3" \
  -filter_complex "[1]aformat=channel_layouts=stereo[a];[2]aformat=channel_layouts=5.1(side)[b];[3]aformat=channel_layouts=stereo[c]" \
  -map 0 -map "[a]" -map "[b]" -map "[c]" -c:v ffv1 -c:a pcm_s24le src/tracks.mkv
"${FF[@]}" -i src/tracks.mkv -map 0:1 -c:a truehd -strict experimental src/truehd.mkv

# The inputs and codec arguments into out/NAME.mp4, with the timing and output of the pipe recipe.
tracks() {  # NAME -- ARGS...
  local name=$1; shift 2
  "${FF[@]}" "$@" "${TIMING[@]}" "${OUT[@]}" "out/$name.mp4"
}

X264=(-c:v libx264 -vf format=yuv420p)
SVTAV1=(-c:v libsvtav1 -vf format=yuv420p -svtav1-params lp=1)
DOLBY_VISION=(-c:v copy -tag:v dvh1)

# FFmpeg's CLI gives the first audio track the default disposition, so only it is enabled.
tracks renditions-libx264-aac-ac3-flac -- -i src/tracks.mkv -map 0:0 -map 0:1 -map 0:2 -map 0:3 \
  "${X264[@]}" -c:a:0 aac -b:a:0 128k -c:a:1 ac3 -b:a:1 448k -c:a:2 flac
# Two default audio tracks make FFmpeg give every track an alternate group of its own.
tracks renditions-libsvtav1-opus-eac3-alac -- -i src/tracks.mkv -map 0:0 -map 0:1 -map 0:2 \
  -map 0:3 "${SVTAV1[@]}" -c:a:0 libopus -b:a:0 160k -vbr:a:0 constrained -c:a:1 eac3 \
  -b:a:1 640k -c:a:2 alac -disposition:a:0 default -disposition:a:1 default -disposition:a:2 0
# A Dolby Vision copy keeps its dvcC record only when the compliance is unofficial or lower, and a
# TrueHD copy needs experimental.
tracks renditions-dolby-vision-truehd-aac -- -i dolby-vision-5-dvh1.mp4 -i src/truehd.mkv \
  -i src/tracks.mkv -map 0:v:0 -map 1:a:0 -map 2:1 "${DOLBY_VISION[@]}" -c:a:0 copy -b:a:0 0 \
  -c:a:1 aac -b:a:1 128k -strict experimental

# A copy that strips Dolby Vision runs at normal compliance, so FFmpeg drops the dvcC record but
# still lists dby1 for the stream's Dolby Vision configuration. The AC-3 track earns dby1 as well,
# and the AAC track does not.
STRIPPED_DOLBY_VISION=(-c:v copy -tag:v hvc1)
tracks renditions-stripped-dolby-vision-ac3-aac -- -i dolby-vision-5-dvh1.mp4 -i src/tracks.mkv \
  -map 0:v:0 -map 1:2 -map 1:1 "${STRIPPED_DOLBY_VISION[@]}" -c:a:0 ac3 -b:a:0 448k -c:a:1 aac \
  -b:a:1 128k

tracks track-libx264 -- -i src/tracks.mkv -map 0:0 "${X264[@]}"
tracks track-libsvtav1 -- -i src/tracks.mkv -map 0:0 "${SVTAV1[@]}"
tracks track-dolby-vision -- -i dolby-vision-5-dvh1.mp4 -map 0:v:0 "${DOLBY_VISION[@]}" \
  -strict experimental
tracks track-stripped-dolby-vision -- -i dolby-vision-5-dvh1.mp4 -map 0:v:0 \
  "${STRIPPED_DOLBY_VISION[@]}"
tracks track-aac -- -i src/tracks.mkv -map 0:1 -c:a aac -b:a 128k
tracks track-ac3 -- -i src/tracks.mkv -map 0:2 -c:a ac3 -b:a 448k
tracks track-flac -- -i src/tracks.mkv -map 0:3 -c:a flac
tracks track-opus -- -i src/tracks.mkv -map 0:1 -c:a libopus -b:a 160k -vbr constrained
tracks track-eac3 -- -i src/tracks.mkv -map 0:2 -c:a eac3 -b:a 640k
tracks track-alac -- -i src/tracks.mkv -map 0:3 -c:a alac
tracks track-truehd -- -i src/truehd.mkv -map 0:a:0 -c:a copy -b:a 0 -strict experimental
CONTAINER

# The Dolby Vision source of the rendition recordings, which FFmpeg's test sources cannot generate.
cp "$HERE/../resources/sample-entries/dolby-vision-5-dvh1.mp4" "$WORK/"

# The buildpack launcher prints JVM memory lines on its own stdout, so FFmpeg writes only to files.
docker run --rm --user "$(id -u):$(id -g)" --entrypoint /cnb/lifecycle/launcher \
  -v "$WORK":/work "$IMAGE" bash /work/record.sh > "$WORK/launcher.log" 2>&1 \
  || { cat "$WORK/launcher.log"; exit 1; }

# Keeps each recording's ftyp and moov, the initialization segment, and drops its fragments.
python3 -I - "$WORK/out" "$SEGMENTS" <<'PYTHON'
import pathlib, struct, sys

source, target = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
for recording in sorted(source.glob("*.mp4")):
    data = recording.read_bytes()
    offset = 0
    for expected in (b"ftyp", b"moov"):
        size, box = struct.unpack(">I4s", data[offset:offset + 8])
        if box != expected:
            sys.exit(f"{recording.name}: {box!r} where {expected!r} belongs")
        offset += size
    (target / recording.name).write_bytes(data[:offset])
    print(f"{recording.name}: {offset} bytes")
PYTHON
