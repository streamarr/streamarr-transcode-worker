#!/usr/bin/env bash
# Records how h264_nvenc and hevc_nvenc handle the worker's FFmpeg recipe, for
# streamarr/streamarr-transcode-worker#56. The real run needs an NVIDIA GPU host: Linux, an NVIDIA
# GPU, its driver and the NVIDIA Container Toolkit. Anywhere else the preflight names the missing
# piece and the script exits with status 3 without recording anything.
#
# For each NVENC encoder and each rung of the default ladder it encodes a synthetic source with the
# worker's own arguments, from the start and as a replacement attempt that seeks, under the floored
# GOP an encoder that is not keyframe-verified gets and under the extended GOP a keyframe-verified
# encoder gets, which the worker passes both NVENC encoders. One more recording leaves a forced
# keyframe time out. Every recording takes p4, the NVENC preset of Automatic's `faster`; at 1080p the
# extended-GOP recordings are repeated at every other NVENC preset of the preset scale (ADR 0044).
# hevc_nvenc also records its extended-GOP encodes in Main 10 at every rung, from 10-bit BT.709, PQ
# and HLG sources that keep their range, and from a Dolby Vision profile 5 source that NVDEC
# decodes and the GPU scales and reshapes into PQ.
# nvenc-recordings.mjs then derives, from the recordings alone:
#   - whether every forced keyframe is a sync sample
#   - whether every forced keyframe is an IDR picture with no leading pictures (a closed GOP)
#   - whether the GOP count restarts at a forced keyframe
#   - the keyframes the encoder adds itself
#   - whether a replacement attempt's initialization segment is byte-identical to the first attempt's
#   - whether each initialization segment passes the codec, profile and level check (worker #25),
#     with the bit depth and, for PQ and HLG, the BT.2020 colour description of its range
#   - whether any sample carries static HDR metadata, which the worker deletes before NVENC
#
#   src/test/fmp4-recorder/record-nvenc.sh                     # record into src/test/resources/nvenc
#   src/test/fmp4-recorder/record-nvenc.sh --print-commands    # print the planned FFmpeg commands; needs no Docker
#   src/test/fmp4-recorder/record-nvenc.sh --help
#
# Safety: every FFmpeg run happens inside the pinned worker image, started through its launcher as
# the worker is, with no network, no capabilities, a read-only root filesystem and only the work
# directory mounted. The source is synthesized there with lavfi; the only media file read from the
# host is this repository's own synthetic Dolby Vision profile 5 fixture, whose RPUs the Dolby
# Vision source carries. Everything the script writes stays inside the results directory: the work
# directory is a subdirectory of it, and it is removed on every exit. The whole run stops at
# --time-limit.
set -euo pipefail

SCRIPT_NAME=${0##*/}
HERE="$(cd "$(dirname "$0")" && pwd)"
REPOSITORY="$(cd "$HERE/../../.." && pwd)"

DEFAULT_IMAGE='streamarr/streamarr-transcode-worker:0.1.0-SNAPSHOT@sha256:c4d2f48e19716152f69365674797903633bc00b5ba64699a49a1b91f892f2b57'
DEFAULT_TIME_LIMIT_S=1200
GPU_RUN_ARGS=(--gpus all -e "NVIDIA_DRIVER_CAPABILITIES=compute,video,utility")
# The analysis runs in this image, which holds the Node release in buildpacks/ffmpeg/.nvmrc, so the
# host needs no Node of its own.
NODE_IMAGE='node:24.20.0@sha256:be23f54a88d34e8824c741b19b91064094f92c1c97b194144bfc8b50d67258e2'

# The job every recording runs: 6 s slots, the worker's default 250 ms fragmentation target, a
# 24000/1001 output frame rate and a 35 s source, which covers 6 slots. Its segment list starts the
# 5 media segments at slots 0, 1, 2, 3 and 5, so segment 3 is a merged segment from 18 s to 30 s:
# the worker forces keyframes only at the listed starts, and the GOP places the one at 24 s.
PERIOD=6
FRAME_RATE=24000/1001
FRAGMENTATION_TARGET_US=250000
SOURCE_SECONDS=35
SLOT_COUNT=6
SEGMENT_START_SLOTS=(0 1 2 3 5)
MEDIA_SEGMENT_COUNT=${#SEGMENT_START_SLOTS[@]}
# A replacement attempt for segment 3 carries the keyframe seek position 12 s, one slot before its
# listed start, and the worker reads from there.
REPLACEMENT_START=3
# The forced keyframe time that the missed-keyframe recording leaves out.
SKIPPED_FORCED_TIME=18
# The NVENC presets of ADR 0044's preset scale. Automatic's `faster` is p4, which every recording
# takes; the other presets are recorded with the extended GOP at PRESET_RUNG.
AUTOMATIC_PRESET=p4
OTHER_PRESETS="p2 p3 p5 p6 p7"
PRESET_RUNG=1080p
# floor(P x fps), the GOP the worker passes an encoder that is not keyframe-verified, and
# ceil(P x fps) + 1, the GOP a keyframe-verified encoder gets (ADR 0037 as amended).
GOP_FLOORED=143
GOP_EXTENDED=145
# The B-frames and lookahead the worker passes both NVENC encoders.
B_FRAMES=3
LOOKAHEAD_FRAMES=20

# The default ladder (QualityLadderService in streamarr-server) for a 1920x1080 source at
# 23.976 fps: rung, height, bitrate, then the level and codec string of an H.264 High and an HEVC
# Main encode, and the codec string of an HEVC Main 10 encode at the HEVC level. The H.264 levels
# are the server's (H264Level). The HEVC levels are the smallest Main tier levels that fit, written
# as libx265 writes them.
LADDER="1080p 1080 5000000 40 avc1.640028 40 hvc1.1.6.L120.90 hvc1.2.4.L120.90
720p 720 3000000 31 avc1.64001F 31 hvc1.1.6.L93.90 hvc1.2.4.L93.90
480p 480 1500000 30 avc1.64001E 30 hvc1.1.6.L90.90 hvc1.2.4.L90.90
360p 360 800000 30 avc1.64001E 21 hvc1.1.6.L63.90 hvc1.2.4.L63.90"
ALL_ENCODERS="h264_nvenc hevc_nvenc"
ALL_RUNGS="1080p 720p 480p 360p"
# The 8-bit BT.709 range of every recording above, and the 10-bit ranges that the encoder below also
# records in Main 10: BT.709, PQ and HLG, each from a source of that range, and PQ from the Dolby
# Vision profile 5 source, which NVDEC decodes and the GPU scales and reshapes.
EIGHT_BIT_RANGE=sdr
DOLBY_VISION_RANGE=dolby-vision
TEN_BIT_RANGES="sdr10 pq hlg $DOLBY_VISION_RANGE"
TEN_BIT_ENCODER=hevc_nvenc
# The repository's synthetic 64x64 Dolby Vision profile 5 fixture, whose RPUs the Dolby Vision
# source carries: FFmpeg's test sources generate no RPU.
DOLBY_VISION_RPU_FIXTURE="$REPOSITORY/src/test/resources/sample-entries/dolby-vision-5-dvh1.mp4"
# The constructed HDR10 static metadata of the PQ source, as x265 takes it: a P3 D65 display of
# 1000 cd/m2 and 0.005 cd/m2, MaxCLL 1000 and MaxFALL 400. The worker deletes it from the frames, so
# no recording may carry it in a sample.
PQ_SOURCE_STATIC_METADATA="master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50):max-cll=1000,400"

usage() {
  cat <<EOF
Usage: $SCRIPT_NAME [flags]

Records h264_nvenc and hevc_nvenc under the worker's FFmpeg recipe on an NVIDIA GPU host and
writes recordings.json and one initialization segment per recording into the results directory.
Commit them to src/test/resources/nvenc; CI then derives every verdict again without FFmpeg.

Needs: Linux, an NVIDIA GPU with its driver, the NVIDIA Container Toolkit and Docker. The analysis
runs in $NODE_IMAGE,
which must hold the Node release in buildpacks/ffmpeg/.nvmrc. Without them the preflight names the
missing piece and exits with status 3.

Flags:
  --results-dir DIR    Where the results go (default src/test/resources/nvenc). Old results there
                       are replaced only after a complete recording.
  --image IMAGE        Worker image (default the pinned image; WORKER_IMAGE also sets it).
  --encoders LIST      h264_nvenc,hevc_nvenc (default both).
  --rungs LIST         1080p,720p,480p,360p (default all).
  --time-limit SECONDS Stop the whole run after this long (default $DEFAULT_TIME_LIMIT_S).
  --print-commands     Print every planned recording's job and FFmpeg command, then exit.
                       Needs no Docker and no GPU.
  -h, --help           Show this help.

Exit status: 0 recorded, 2 usage error, 3 preflight failed (nothing recorded), 4 a recording
failed, 124 time limit reached.
EOF
}

die() {
  printf '%s: error: %s\n' "$SCRIPT_NAME" "$*" >&2
  exit 2
}

node_version_wanted() {
  cat "$REPOSITORY/buildpacks/ffmpeg/.nvmrc"
}

IMAGE="${WORKER_IMAGE:-$DEFAULT_IMAGE}"
RESULTS_DIR="$REPOSITORY/src/test/resources/nvenc"
ENCODERS="$ALL_ENCODERS"
RUNGS="$ALL_RUNGS"
TIME_LIMIT_S=$DEFAULT_TIME_LIMIT_S
PRINT_COMMANDS=0

need_value() {
  if [[ $# -lt 2 || -z "$2" ]]; then
    die "$1 needs a value"
  fi
}

# only_from <allowed> <list>: the comma-separated list as words, each one of the allowed words.
only_from() {
  local word words=""
  for word in ${2//,/ }; do
    case " $1 " in
      *" $word "*) words="${words:+$words }$word" ;;
      *) die "unknown value $word (choose from: $1)" ;;
    esac
  done
  [[ -n "$words" ]] || die "an empty list"
  printf '%s' "$words"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --results-dir) need_value "$@"; RESULTS_DIR=$2; shift ;;
    --image) need_value "$@"; IMAGE=$2; shift ;;
    --encoders) need_value "$@"; ENCODERS=$(only_from "$ALL_ENCODERS" "$2"); shift ;;
    --rungs) need_value "$@"; RUNGS=$(only_from "$ALL_RUNGS" "$2"); shift ;;
    --time-limit)
      need_value "$@"
      [[ "$2" =~ ^[1-9][0-9]*$ ]] || die "--time-limit needs whole seconds, at least 1"
      TIME_LIMIT_S=$2
      shift
      ;;
    --print-commands) PRINT_COMMANDS=1 ;;
    -h | --help) usage; exit 0 ;;
    *) die "unknown flag $1 (see --help)" ;;
  esac
  shift
done

# ---------------------------------------------------------------------------------------------
# The plan: the job and the worker's FFmpeg command of every recording
# ---------------------------------------------------------------------------------------------

# rung_field <rung> <field number>: one field of the rung's LADDER line.
rung_field() {
  printf '%s\n' "$LADDER" | awk -v rung="$1" -v field="$2" '$1 == rung { print $field }'
}

# segment_start <segment>: the listed start of that segment, in seconds.
segment_start() {
  printf '%s' "$((SEGMENT_START_SLOTS[$1] * PERIOD))"
}

# frames_starting_before <seconds>: the frames of FRAME_RATE that start before a whole number of
# seconds, which is the index of the first frame at or after it (OutputFrameRate).
frames_starting_before() {
  local numerator=${FRAME_RATE%/*} denominator=${FRAME_RATE#*/}
  printf '%s' "$((($1 * numerator + denominator - 1) / denominator))"
}

# forced_times <first segment> [skipped time]: the forced keyframe times the worker passes, every
# listed start from the attempt's first segment to the last one, without the skipped time.
forced_times() {
  local segment time times=""
  for ((segment = $1; segment < MEDIA_SEGMENT_COUNT; segment++)); do
    time=$(segment_start "$segment")
    if [[ "$time" != "${2:-}" ]]; then
      times="${times:+$times,}$time"
    fi
  done
  printf '%s' "$times"
}

# The worker's level argument for NVENC: the level by name, such as 4.0.
level_name() {
  printf '%s.%s' "$(($1 / 10))" "$(($1 % 10))"
}

# hdr_transfer <range>: FFmpeg's name of the transfer of a PQ or HLG output, else nothing.
hdr_transfer() {
  case "$1" in
    pq | "$DOLBY_VISION_RANGE") printf 'smpte2084' ;;
    hlg) printf 'arib-std-b67' ;;
  esac
}

# plan_recording <encoder> <rung> <variant> [preset] [range]: sets NAME, META (the job, one
# key=value per line) and COMMAND (the worker's FFmpeg command for that job, with the quiet,
# non-interactive logging that only the recording adds). The variants: first and replacement take
# the floored GOP; extended-first, extended-replacement and extended-missed take the extended GOP,
# as the worker does, and extended-missed also leaves SKIPPED_FORCED_TIME out of the forced keyframe
# times. The preset defaults to AUTOMATIC_PRESET; a recording at another preset names it. The range
# defaults to EIGHT_BIT_RANGE; a recording of a 10-bit range names it, reads the source of that
# range and encodes Main 10. The Dolby Vision range decodes its source with NVDEC and scales and
# reshapes on the GPU, as the worker does once hevc_nvenc passed its GPU reshape test.
plan_recording() {
  local encoder=$1 rung=$2 variant=$3 preset=${4:-$AUTOMATIC_PRESET} range=${5:-$EIGHT_BIT_RANGE}
  local height bitrate level codec_string tag profile tier=() start=0 gop=$GOP_FLOORED recipe=floored
  local skipped="" replaces="" seek=() seek_position="" bit_depth=8 source=/work/source.mp4
  local pixel_format=yuv420p transfer colour=()
  local colour_conversion=bt709:out_range=tv:out_primaries=bt709:out_transfer=bt709 frame_colour=""
  local gpu_decode=() scale_and_format
  local NAME_PREFIX="$encoder-$rung-"
  if [[ $preset != "$AUTOMATIC_PRESET" ]]; then
    NAME_PREFIX="$encoder-$rung-$preset-"
  fi
  if [[ $range != "$EIGHT_BIT_RANGE" ]]; then
    NAME_PREFIX="$encoder-$rung-$range-"
  fi
  height=$(rung_field "$rung" 2)
  bitrate=$(rung_field "$rung" 3)
  case "$encoder" in
    h264_nvenc) level=$(rung_field "$rung" 4); codec_string=$(rung_field "$rung" 5); tag=avc1; profile=high ;;
    hevc_nvenc) level=$(rung_field "$rung" 6); codec_string=$(rung_field "$rung" 7); tag=hvc1; profile=main; tier=(-tier:v main) ;;
  esac
  if [[ $range != "$EIGHT_BIT_RANGE" ]]; then
    codec_string=$(rung_field "$rung" 8); profile=main10; bit_depth=10; pixel_format=p010le
    source=/work/source-$range.mp4
  fi
  transfer=$(hdr_transfer "$range")
  if [[ -n "$transfer" ]]; then
    # A PQ or HLG encode keeps its range in BT.2020, declares it on every frame and, as the worker
    # does before NVENC, deletes the frames' static HDR metadata.
    colour=(-color_primaries bt2020 -color_trc "$transfer" -colorspace bt2020nc -color_range tv)
    colour_conversion=bt2020nc:out_range=tv:out_primaries=bt2020:out_transfer=$transfer
    frame_colour=",setparams=color_primaries=bt2020:color_trc=$transfer:colorspace=bt2020nc:range=tv"
    frame_colour+=",sidedata=mode=delete:type=MASTERING_DISPLAY_METADATA,sidedata=mode=delete:type=CONTENT_LIGHT_LEVEL"
  fi
  case "$variant" in
    extended-*) gop=$GOP_EXTENDED; recipe=extended ;;
  esac
  case "$variant" in
    *replacement) start=$REPLACEMENT_START; replaces="$NAME_PREFIX${variant%replacement}first" ;;
    extended-missed) skipped=$SKIPPED_FORCED_TIME ;;
  esac
  scale_and_format="scale=-2:$height:out_color_matrix=$colour_conversion,format=$pixel_format"
  if [[ $range == "$DOLBY_VISION_RANGE" ]]; then
    gpu_decode=(-hwaccel cuda -hwaccel_output_format cuda)
    scale_and_format="scale_cuda=-2:$height,setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc,tonemap_cuda=t=smpte2084:p=bt2020:m=bt2020:r=tv:tonemap=none:tradeoff=disabled:format=$pixel_format"
  fi
  local video_filter="$scale_and_format$frame_colour,fps=$FRAME_RATE:eof_action=pass"
  if ((start > 0)); then
    # The worker's encoded replacement decodes from its keyframe seek position and trims after fps
    # at the first frame at or after its first segment's start.
    seek_position=$(($(segment_start "$start") - PERIOD))
    seek=(-ss "$seek_position" -noaccurate_seek)
    video_filter+=",trim=start_pts=$(frames_starting_before "$(segment_start "$start")")"
  fi
  local times
  times=$(forced_times "$start" "$skipped")
  NAME="$NAME_PREFIX$variant"
  META="encoder=$encoder
rung=$rung
preset=$preset
range=$range
bitDepth=$bit_depth
recipe=$recipe
height=$height
bitrate=$bitrate
level=$level
tier=${tier[1]:-}
expectedCodecString=$codec_string
startSequenceNumber=$start
seekPosition=$seek_position
mediaSegmentCount=$MEDIA_SEGMENT_COUNT
segmentStartSlots=$(IFS=,; printf '%s' "${SEGMENT_START_SLOTS[*]}")
gopFrames=$gop
forcedKeyframeTimes=$times
skippedForcedTime=$skipped
replaces=$replaces"
  COMMAND=(ffmpeg -hide_banner -nostdin -loglevel error -y ${gpu_decode[@]+"${gpu_decode[@]}"}
    ${seek[@]+"${seek[@]}"} -i "$source"
    -map 0:0 -map -0:s -map_metadata -1 -map_chapters -1 -copyts -avoid_negative_ts disabled
    -start_at_zero -max_muxing_queue_size 128 -max_interleave_delta 10000000
    -c:v "$encoder" -preset "$preset" -tag:v "$tag" -profile:v "$profile" -level:v "$(level_name "$level")" ${tier[@]+"${tier[@]}"}
    ${colour[@]+"${colour[@]}"}
    -vf "$video_filter"
    -b:v "$bitrate" -maxrate "$bitrate" -bufsize "$((bitrate * 2))"
    -r:v:0 "$FRAME_RATE" -forced-idr 1 -force_key_frames:0 "$times" -g:v:0 "$gop" -keyint_min:v:0 "$gop"
    -bf "$B_FRAMES" -rc-lookahead "$LOOKAHEAD_FRAMES"
    -f mp4 -movflags cmaf+delay_moov+skip_trailer+frag_keyframe+frag_discont
    -frag_duration "$FRAGMENTATION_TARGET_US" pipe:1
    -map 0:0 -c copy -copypriorss 1 -map_metadata -1 -map_chapters -1 -f framecrc -flush_packets 1 pipe:2)
}

VARIANTS="first replacement extended-first extended-replacement extended-missed"
EXTENDED_VARIANTS="extended-first extended-replacement extended-missed"

# records_ten_bit: whether the run records the encoder that records the 10-bit ranges.
records_ten_bit() {
  [[ " $ENCODERS " == *" $TEN_BIT_ENCODER "* ]]
}

# for_each_recording <function>: calls the function after plan_recording for every recording.
for_each_recording() {
  local encoder rung variant preset range
  for encoder in $ENCODERS; do
    for rung in $RUNGS; do
      for variant in $VARIANTS; do
        plan_recording "$encoder" "$rung" "$variant"
        "$1"
      done
      if [[ $rung == "$PRESET_RUNG" ]]; then
        for preset in $OTHER_PRESETS; do
          for variant in $EXTENDED_VARIANTS; do
            plan_recording "$encoder" "$rung" "$variant" "$preset"
            "$1"
          done
        done
      fi
      [[ $encoder == "$TEN_BIT_ENCODER" ]] || continue
      for range in $TEN_BIT_RANGES; do
        for variant in $EXTENDED_VARIANTS; do
          plan_recording "$encoder" "$rung" "$variant" "$AUTOMATIC_PRESET" "$range"
          "$1"
        done
      done
    done
  done
}

print_recording() {
  printf '# %s\n%s\n' "$NAME" "$META" | sed '2,$s/^/# /'
  printf '%s\n' "${COMMAND[@]}"
  printf '\n'
}

if ((PRINT_COMMANDS)); then
  for_each_recording print_recording
  exit 0
fi

# ---------------------------------------------------------------------------------------------
# Preflight: names the missing piece and exits with status 3
# ---------------------------------------------------------------------------------------------

skip() {
  printf '%s: skipped, nothing recorded: %s\n' "$SCRIPT_NAME" "$*" >&2
  exit 3
}

# gpu_hint <output>: the piece most likely missing, from a failed GPU container's output.
gpu_hint() {
  case "$1" in
    *"could not select device driver"* | *"unknown or invalid runtime"* | *"nvidia-container-cli"* | *"unresolvable CDI devices"* | *"GPU vendor"*)
      printf 'the NVIDIA Container Toolkit: Docker cannot give a container the GPU (install it, run nvidia-ctk runtime configure --runtime=docker, restart Docker)' ;;
    *"driver not loaded"* | *"couldn't communicate with the NVIDIA driver"* | *"NVIDIA-SMI has failed"*)
      printf 'the host NVIDIA driver: it is not loaded (run nvidia-smi on the host)' ;;
    *"executable file not found"* | *"nvidia-smi: not found"*)
      printf 'the utility driver capability: the toolkit mounted no nvidia-smi' ;;
    *libnvidia-encode* | *"Cannot load nvEncodeAPI"*)
      printf 'the video driver capability: the toolkit mounted no NVENC library (libnvidia-encode)' ;;
    *libcuda* | *"Cannot load cuda"*)
      printf 'the compute driver capability: the toolkit mounted no libcuda' ;;
    *"required nvenc API version"* | *"minimum required Nvidia driver"*)
      printf 'a newer host NVIDIA driver: this FFmpeg needs a newer NVENC API than the driver has' ;;
    *OpenEncodeSessionEx* | *"out of memory"*)
      printf 'a free NVENC session: the GPU refused one, so another process may hold every session the driver allows' ;;
    *"No capable devices"* | *"No NVENC capable devices"*)
      # FFmpeg also says this when the GPU cannot take the B-frames or the lookahead.
      printf 'an NVENC-capable GPU for this codec that takes -bf %s and -rc-lookahead %s' "$B_FRAMES" "$LOOKAHEAD_FRAMES" ;;
    *) printf 'unknown; see the output above' ;;
  esac
}

gpu_failed() {
  printf '%s: %s failed. Last lines of its output:\n' "$SCRIPT_NAME" "$1" >&2
  printf '%s\n' "$2" | tail -n 5 | sed 's/^/    /' >&2
  skip "the likely missing piece is $(gpu_hint "$2")"
}

[[ "$(uname -s)" == Linux ]] || skip "this host runs $(uname -s); the recordings need Linux with an NVIDIA GPU"
command -v docker >/dev/null 2>&1 || skip "Docker is not on PATH"

# ---------------------------------------------------------------------------------------------
# Work directory, time limit and cleanup, in place before the first Docker call
# ---------------------------------------------------------------------------------------------

RUN_ID="nvenc-$(date +%Y%m%d%H%M%S)-$$"
CREATED_RESULTS_DIR=0
if [[ ! -d "$RESULTS_DIR" ]]; then
  CREATED_RESULTS_DIR=1
fi

mkdir -p "$RESULTS_DIR"
# The physical path: find would not look inside a results directory named by a symbolic link.
RESULTS_DIR="$(cd "$RESULTS_DIR" && pwd -P)"
WORK="$RESULTS_DIR/.$RUN_ID"
mkdir "$WORK" "$WORK/out" "$WORK/logs"
CHILD=""
WATCHDOG=""
PUBLISH_STAGE=0

# bounded <seconds> <command...>: runs the command, asks it to stop after that many seconds and
# kills it two seconds later. Commands started by cleanup ignore TERM, so only the kill stops them.
bounded() {
  local seconds=$1 pid guard status
  shift
  "$@" &
  pid=$!
  # The guard polls and ends by itself soon after the command does, so that no guard outlives a
  # run even when cleanup ignores the signals that would stop it. It holds no output, so that a
  # command substitution or a pipe around this script never waits for it.
  (
    running() {
      local ticks=$(($1 * 10))
      while ((ticks > 0)) && kill -0 "$pid" 2>/dev/null; do
        sleep 0.1
        ticks=$((ticks - 1))
      done
      ((ticks == 0))
    }
    if running "$seconds"; then
      kill "$pid" 2>/dev/null
      if running 2; then
        kill -KILL "$pid" 2>/dev/null
      fi
    fi
  ) >/dev/null 2>&1 3>&- &
  guard=$!
  wait "$pid"
  status=$?
  wait "$guard" 2>/dev/null
  return "$status"
}

# result_files <directory> <find action...>: the recordings.json and initialization segments there.
result_files() {
  local directory=$1
  shift
  find "$directory" -maxdepth 1 -type f \( -name '*.init.mp4' -o -name 'recordings.json' \) "$@"
}

cleanup() {
  local status=$? container
  trap '' INT TERM HUP
  set +e
  if [[ -n "$WATCHDOG" ]]; then
    pkill -P "$WATCHDOG" 2>/dev/null
    kill "$WATCHDOG" 2>/dev/null
  fi
  if [[ -n "$CHILD" ]]; then
    kill "$CHILD" 2>/dev/null
  fi
  # --all lists a container in every state, including one the runtime is still creating.
  for container in $(bounded 10 docker ps --all -q --filter "label=streamarr.nvenc-recorder=$RUN_ID" 2>/dev/null); do
    bounded 10 docker rm -f "$container" >/dev/null 2>&1
  done
  # Stage 1 moves the old results aside, stage 2 moves the new ones in. Only in stage 2 has every
  # old result been moved aside, so only then may the results directory be cleared.
  if ((PUBLISH_STAGE == 2)); then
    result_files "$RESULTS_DIR" -delete
  fi
  if ((PUBLISH_STAGE > 0)); then
    result_files "$WORK/previous" -exec mv {} "$RESULTS_DIR/" \;
  fi
  rm -rf "$WORK"
  if ((CREATED_RESULTS_DIR)); then
    rmdir "$RESULTS_DIR" 2>/dev/null
  fi
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 124' TERM
trap 'exit 129' HUP

# The watchdog ends the run at the time limit; each Docker call and long step runs as a background
# child that the shell waits for, so the TERM trap runs at once instead of after the child.
# It writes only its message, to the saved standard error, so that stopping it prints nothing and
# a pipe that reads this script's output never waits for it.
exec 3>&2
(sleep "$TIME_LIMIT_S" && printf '%s: the time limit of %s s is reached\n' "$SCRIPT_NAME" "$TIME_LIMIT_S" >&3 &&
  kill -TERM $$) >/dev/null 2>&1 &
WATCHDOG=$!

run_child() {
  "$@" &
  CHILD=$!
  wait "$CHILD"
  local status=$?
  CHILD=""
  return "$status"
}

# capture <name> <command...>: runs the command as a child, its output in $WORK/<name>.
capture() {
  local name=$1
  shift
  run_child "$@" >"$WORK/$name" 2>&1
}

# Every container: no network, no capabilities, no privilege gain, a read-only root filesystem
# with a small /tmp, the host user's ids so the files it writes stay the user's, and a label so
# that cleanup finds exactly this run's containers. The worker image's containers also get the GPU.
CONTAINER_RUN=(run --rm --network none --cap-drop ALL --security-opt no-new-privileges
  --read-only --tmpfs "/tmp:rw,noexec,nosuid,size=64m" --label "streamarr.nvenc-recorder=$RUN_ID"
  --user "$(id -u):$(id -g)")
DOCKER_RUN=("${CONTAINER_RUN[@]}" "${GPU_RUN_ARGS[@]}")

# ---------------------------------------------------------------------------------------------
# GPU preflight
# ---------------------------------------------------------------------------------------------

capture docker-info docker info || skip "cannot reach the Docker daemon (try a user in the docker group)"
capture image docker image inspect "$IMAGE" || capture image docker pull "$IMAGE" ||
  skip "cannot pull $IMAGE"

if ! capture gpu docker "${DOCKER_RUN[@]}" --entrypoint nvidia-smi "$IMAGE" \
  --query-gpu=driver_version,compute_cap --format=csv,noheader; then
  gpu_failed "nvidia-smi in a container with the GPU" "$(cat "$WORK/gpu")"
fi
GPU_INFO=$(head -n 1 "$WORK/gpu")
for encoder in $ENCODERS; do
  if ! capture one-frame docker "${DOCKER_RUN[@]}" --entrypoint /cnb/lifecycle/launcher "$IMAGE" \
    ffmpeg -nostdin -hide_banner -v error -f lavfi -i color=size=320x240:rate=24 -frames:v 1 \
    -c:v "$encoder" -bf "$B_FRAMES" -rc-lookahead "$LOOKAHEAD_FRAMES" -f null -; then
    gpu_failed "a one-frame $encoder encode" "$(cat "$WORK/one-frame")"
  fi
done
if records_ten_bit && ! capture one-frame docker "${DOCKER_RUN[@]}" --entrypoint /cnb/lifecycle/launcher "$IMAGE" \
  ffmpeg -nostdin -hide_banner -v error -f lavfi -i color=size=320x240:rate=24 -frames:v 1 -vf format=p010le \
  -c:v "$TEN_BIT_ENCODER" -profile:v main10 -bf "$B_FRAMES" -rc-lookahead "$LOOKAHEAD_FRAMES" -f null -; then
  gpu_failed "a one-frame Main 10 $TEN_BIT_ENCODER encode" "$(cat "$WORK/one-frame")"
fi

capture node-image docker image inspect "$NODE_IMAGE" || capture node-image docker pull "$NODE_IMAGE" ||
  skip "cannot pull $NODE_IMAGE"
capture node-version docker "${CONTAINER_RUN[@]}" "$NODE_IMAGE" node --version ||
  skip "Node does not run in $NODE_IMAGE"
NODE_VERSION=$(head -n 1 "$WORK/node-version")
[[ "$NODE_VERSION" == "v$(node_version_wanted)" ]] ||
  skip "$NODE_IMAGE holds Node $NODE_VERSION, and buildpacks/ffmpeg/.nvmrc names $(node_version_wanted)"
printf 'preflight: GPU driver %s, compute capability %s; %s encode one frame; Node %s\n' \
  "${GPU_INFO%%,*}" "${GPU_INFO#*, }" "${ENCODERS// /, }" "$NODE_VERSION"

write_recording() {
  printf '%s\n' "${COMMAND[@]}" >"$WORK/out/$NAME.args"
  printf '%s\n' "$META" >"$WORK/out/$NAME.meta"
}
for_each_recording write_recording

TEN_BIT_SOURCES=0
if records_ten_bit; then
  TEN_BIT_SOURCES=1
  cp "$DOLBY_VISION_RPU_FIXTURE" "$WORK/dolby-vision-rpus.mp4"
fi

cat >"$WORK/record.sh" <<CONTAINER
set -euo pipefail
cd /work
ffmpeg -version | head -n 1 > ffmpeg-version
# The source: 1920x1080 testsrc2 at $FRAME_RATE, $SOURCE_SECONDS s, cut to SMPTE bars from 3.5 s to
# 4.5 s and from 27.5 s to 28.5 s, so that the encoder sees scene cuts inside segment 0 and inside
# the merged segment 3, after the keyframe the GOP places there. No cut falls between 12 s and the
# extended GOP after it, where the missed-keyframe recording looks for the keyframe the GOP places.
ffmpeg -hide_banner -nostdin -loglevel error -y \\
  -f lavfi -i testsrc2=size=1920x1080:rate=$FRAME_RATE:duration=$SOURCE_SECONDS \\
  -f lavfi -i smptehdbars=size=1920x1080:rate=$FRAME_RATE:duration=$SOURCE_SECONDS \\
  -filter_complex "[0:v][1:v]overlay=enable='gte(t,3.5)*lt(t,4.5)+gte(t,27.5)*lt(t,28.5)',format=yuv420p[v]" -map "[v]" \\
  -c:v libx264 -preset veryfast -crf 18 -g 48 source.mp4
# The 10-bit sources hold the same picture as libx265 Main 10, each with the colour description of
# its range. The PQ source also carries constructed HDR10 static metadata on its keyframes.
ten_bit_source() {
  ffmpeg -hide_banner -nostdin -loglevel error -y \\
    -f lavfi -i testsrc2=size=1920x1080:rate=$FRAME_RATE:duration=$SOURCE_SECONDS \\
    -f lavfi -i smptehdbars=size=1920x1080:rate=$FRAME_RATE:duration=$SOURCE_SECONDS \\
    -filter_complex "[0:v][1:v]overlay=enable='gte(t,3.5)*lt(t,4.5)+gte(t,27.5)*lt(t,28.5)',format=yuv420p10le[v]" -map "[v]" \\
    -c:v libx265 -preset ultrafast -tag:v hvc1 \\
    -x265-params "keyint=48:no-open-gop=1:log-level=error:\$2" "source-\$1.mp4"
}
if [ $TEN_BIT_SOURCES = 1 ]; then
  ten_bit_source sdr10 "colorprim=bt709:transfer=bt709:colormatrix=bt709"
  ten_bit_source pq "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:$PQ_SOURCE_STATIC_METADATA"
  ten_bit_source hlg "colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc"
  # The Dolby Vision profile 5 source holds the same picture, and each frame carries an RPU of the
  # fixture, whose 144 RPUs repeat. libx265 writes each RPU after its picture's slices. FFmpeg's
  # libx265 declares the IPT-C2 matrix for Dolby Vision, which a profile 5 stream usually leaves
  # unspecified, so the stream declares none. x265 encodes Dolby Vision only with a VBV.
  ffmpeg -hide_banner -nostdin -loglevel error -y -stream_loop -1 -i dolby-vision-rpus.mp4 \\
    -frames:v \$(($SOURCE_SECONDS * 24)) -c copy -bsf:v hevc_mp4toannexb -f hevc dolby-vision-rpus.hevc
  ffmpeg -hide_banner -nostdin -loglevel error -y -r $FRAME_RATE -i dolby-vision-rpus.hevc \\
    -f lavfi -i testsrc2=size=1920x1080:rate=$FRAME_RATE:duration=$SOURCE_SECONDS \\
    -f lavfi -i smptehdbars=size=1920x1080:rate=$FRAME_RATE:duration=$SOURCE_SECONDS \\
    -filter_complex "[0:v]scale=1920:1080,format=yuv420p10le[rpus];[1:v][2:v]overlay=enable='gte(t,3.5)*lt(t,4.5)+gte(t,27.5)*lt(t,28.5)',format=yuv420p10le[picture];[rpus][picture]overlay=format=yuv420p10:shortest=1[v]" -map "[v]" \\
    -c:v libx265 -preset ultrafast -tag:v dvh1 -dolbyvision 1 -strict unofficial \\
    -bsf:v hevc_metadata=matrix_coefficients=2 \\
    -x265-params "keyint=48:no-open-gop=1:log-level=error:vbv-maxrate=40000:vbv-bufsize=40000" \\
    "source-$DOLBY_VISION_RANGE.mp4"
  rm dolby-vision-rpus.hevc
fi
duration=\$(ffprobe -v error -show_entries format=duration -of csv=p=0 source.mp4)
millis=\$(awk -v seconds="\$duration" 'BEGIN { printf "%d", seconds * 1000 }')
count=\$(((millis + $PERIOD * 1000 - 1) / ($PERIOD * 1000)))
if [ "\$count" != $SLOT_COUNT ]; then
  echo "the source lasts \$duration s, which covers \$count slots of $PERIOD s, not $SLOT_COUNT" >&2
  exit 5
fi
for args in out/*.args; do
  name=\$(basename "\$args" .args)
  mapfile -t command < "\$args"
  # The log also holds the source's framecrc, which the worker's second output writes there.
  "\${command[@]}" > "out/\$name.fmp4" 2> "logs/\$name.log" || {
    echo "\$name failed:" >&2
    grep -v -e '^#' -e '^[0-9]*,' "logs/\$name.log" | tail -n 5 >&2
    exit 4
  }
done
CONTAINER

set -- "$WORK"/out/*.args
printf 'recording %s encodes into %s\n' "$#" "$RESULTS_DIR"
# The launcher prints its own lines on standard output; FFmpeg's pipe:1 goes to files inside the
# container script, so that noise never reaches a recording.
run_child docker "${DOCKER_RUN[@]}" -v "$WORK:/work" --entrypoint /cnb/lifecycle/launcher "$IMAGE" \
  bash /work/record.sh >"$WORK/launcher.log" 2>&1 || {
  cat "$WORK/launcher.log" >&2
  exit 4
}

{
  printf 'image=%s\n' "$IMAGE"
  printf 'ffmpegVersion=%s\n' "$(cat "$WORK/ffmpeg-version")"
  printf 'driverVersion=%s\n' "${GPU_INFO%%,*}"
  printf 'computeCapability=%s\n' "${GPU_INFO#*, }"
} >"$WORK/environment"

mkdir "$WORK/results"
run_child docker "${CONTAINER_RUN[@]}" -v "$HERE:/recorder:ro" -v "$WORK:/work" "$NODE_IMAGE" \
  node /recorder/nvenc-recordings.mjs analyze /work /work/results
# The old results move aside only once every recording and its analysis have succeeded, and
# cleanup puts them back unless every new result is in place.
mkdir "$WORK/previous"
PUBLISH_STAGE=1
result_files "$RESULTS_DIR" -exec mv {} "$WORK/previous/" \;
if [[ -n "$(result_files "$RESULTS_DIR" -print)" ]]; then
  echo "$SCRIPT_NAME: cannot move the old results in $RESULTS_DIR aside" >&2
  exit 4
fi
PUBLISH_STAGE=2
mv "$WORK/results/"* "$RESULTS_DIR/"
PUBLISH_STAGE=0
printf 'wrote %s/recordings.json; check it with: node src/test/fmp4-recorder/nvenc-recordings.mjs check %s\n' \
  "$RESULTS_DIR" "$RESULTS_DIR"
