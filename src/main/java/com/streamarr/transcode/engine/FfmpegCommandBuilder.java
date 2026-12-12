package com.streamarr.transcode.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class FfmpegCommandBuilder {

  @NonNull private final String ffmpegPath;
  @NonNull private final Duration fragmentationTarget;

  // FFmpeg's default, passed so that a new default cannot move it: the muxer holds one stream's
  // packets until every stream has one or the held span exceeds this, which bounds how far the
  // output's audio trails its video when the input's does not.
  private static final String MAX_INTERLEAVE_DELTA_MICROSECONDS = "10000000";
  // The second input of a command that reads its encoded audio from an input of its own, and the
  // outputs of a held encode's filter graph.
  private static final int AUDIO_INPUT = 1;
  private static final String HELD_VIDEO_LABEL = "[held_video]";
  private static final String BURNED_VIDEO_LABEL = "[burned_video]";
  private static final String FILTER_COMPLEX = "-filter_complex";
  // How long before the attempt's seek the subtitle's input starts reading: as far back as mpv
  // reads for a Matroska subtitle by default (demuxer-mkv-subtitle-preroll-secs-index). A line
  // that began longer before the seek stays unseen until the stream's next line.
  private static final Duration SUBTITLE_LOOK_BACK = Duration.ofSeconds(10);
  // The 8-bit 4:2:0 format every encoder takes unless its traits name another.
  private static final String DEFAULT_EIGHT_BIT_PIXEL_FORMAT = "yuv420p";
  private static final String PROFILE_OPTION = "-profile:v";
  private static final String LEVEL_OPTION = "-level:v";
  private static final String PRESET_OPTION = "-preset";
  private static final String COPY_TIMESTAMPS = "-copyts";
  private static final String START_AT_ZERO = "-start_at_zero";
  private static final String COPY_INITIAL_NON_KEYFRAMES = "-copyinkf";
  // The planar 10-bit 4:2:0 format that the software encoders and the Dolby Vision reshape take.
  private static final String PLANAR_TEN_BIT_PIXEL_FORMAT = "yuv420p10le";
  // The filter that converts each frame into the pixel format named after it.
  private static final String FORMAT_FILTER = "format=";

  /**
   * The filters that reshape Dolby Vision without a compatible base with each frame's RPU into
   * planar 10-bit BT.2020 PQ. tonemapx reshapes only from planar 10-bit input, and aborts FFmpeg
   * for PQ in an 8-bit format.
   */
  private static final String DOLBY_VISION_TO_PQ_RESHAPE_FILTERS =
      FORMAT_FILTER
          + PLANAR_TEN_BIT_PIXEL_FORMAT
          + ",tonemapx=t=smpte2084:p=bt2020:m=bt2020:r=tv:format="
          + PLANAR_TEN_BIT_PIXEL_FORMAT;

  // The hardware encoders take 10-bit 4:2:0 video as biplanar p010.
  private static final String P010 = "p010le";

  /**
   * The input options that decode the video with NVDEC into CUDA frames, which stay on the GPU
   * through the filters to NVENC. When NVDEC refuses the source, FFmpeg decodes in software, and
   * the GPU filters, which take only CUDA frames, fail the attempt (ADR 0044).
   */
  static final List<String> GPU_DECODE_OPTIONS =
      List.of("-hwaccel", "cuda", "-hwaccel_output_format", "cuda");

  // tonemap_cuda reshapes each CUDA frame with its RPU, as tonemapx does in system memory. It fails
  // a frame without an RPU unless the frame is PQ or HLG under a matrix that it reads. A profile 5
  // stream declares no transfer, and some streams declare the IPT-C2 matrix. The filters therefore
  // declare every frame BT.2020 PQ first, and the attempt keeps every picture (ADR 0013).
  // tonemap_cuda ignores the declaration of a frame that carries an RPU. It applies its tone curve
  // to a frame without one, also for a PQ output, so tonemap=none makes such a frame come out
  // unreshaped. On a GPU with few multiprocessors from before Ampere, tonemap_cuda would look the
  // conversion up in a 3D table by default. That table misses ADR 0013's bound against the exact
  // value, so tradeoff=disabled makes tonemap_cuda compute the conversion for each pixel.
  private static final String GPU_DOLBY_VISION_TO_PQ_RESHAPE_FILTER =
      "setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc,"
          + "tonemap_cuda=t=smpte2084:p=bt2020:m=bt2020:r=tv:tonemap=none:tradeoff=disabled:format=";
  private static final EncoderTraits UNLISTED_ENCODER = traits().build();
  private static final EncoderTraits FIXED_GOP =
      traits().fixedGop(true).tenBitPixelFormat(P010).build();
  // The RTX 5090 recordings (src/test/resources/nvenc) show every forced keyframe as an IDR
  // picture with no leading pictures under these B-frames and lookahead, and the GOP count
  // restarting there.
  private static final EncoderTraits NVENC =
      traits()
          .keyframeVerified(true)
          .takesNvencPreset(true)
          .fixedGop(true)
          .tenBitPixelFormat(P010)
          .writesStaticHdrMetadataOfFrames(true)
          .frameTypeOptions(List.of("-bf", "3", "-rc-lookahead", "20"))
          .codecProfileForcing(CodecProfileForcing.NVENC)
          .build();
  // hevc_nvenc's Main 10 recordings from 10-bit BT.709, PQ and HLG sources show the same keyframes
  // (src/test/resources/nvenc). The reshape of Dolby Vision into PQ runs before the encoder, which
  // then takes the arguments of a PQ encode: on the GPU where the worker's test encode of that
  // chain passes, and otherwise on the CPU. The features are named one by one, so a later feature
  // joins only with recordings of its own.
  private static final EncoderTraits HEVC_NVENC =
      NVENC.toBuilder()
          .testsGpuDolbyVisionReshape(true)
          .testedEncodeFeatures(
              Set.of(
                  EncodeFeature.TEN_BIT,
                  EncodeFeature.PQ,
                  EncodeFeature.HLG,
                  EncodeFeature.DOLBY_VISION_TO_PQ))
          .build();
  // QSV and VAAPI take nv12 from system memory and refuse yuv420p.
  private static final String NV12 = "nv12";
  private static final EncoderTraits QSV =
      traits().fixedGop(true).eightBitPixelFormat(NV12).tenBitPixelFormat(P010).build();
  private static final EncoderTraits VAAPI =
      traits().eightBitPixelFormat(NV12).tenBitPixelFormat(P010).build();

  // What the command passes each encoder differently; an encoder not listed has none of it. A
  // keyframe-verified encoder's recordings show every forced keyframe as a sync sample that starts
  // a closed GOP, with its GOP count restarting there (ADR 0037 as amended;
  // src/test/resources/fmp4/README.md, "Verified encoders"); of the hardware encoders, only
  // h264_nvenc and hevc_nvenc are keyframe-verified.
  private static final Map<String, EncoderTraits> ENCODER_TRAITS =
      Map.ofEntries(
          Map.entry(
              "libx264",
              traits()
                  .keyframeVerified(true)
                  .takesPresetName(true)
                  .disablesSceneCutsByThreshold(true)
                  .codecProfileForcing(CodecProfileForcing.LIBX264)
                  .build()),
          Map.entry(
              "libsvtav1",
              traits()
                  .keyframeVerified(true)
                  .takesSvtAv1PresetNumber(true)
                  .fixedGop(true)
                  .capsBitrateOnlyInCrfMode(true)
                  .testedEncodeFeatures(Set.of(EncodeFeature.values()))
                  .codecProfileForcing(CodecProfileForcing.LIBSVTAV1)
                  .build()),
          Map.entry(
              "libx265",
              traits()
                  .keyframeVerified(true)
                  .takesPresetName(true)
                  .closesGopsByX265Parameters(true)
                  .testedEncodeFeatures(Set.of(EncodeFeature.values()))
                  .codecProfileForcing(CodecProfileForcing.LIBX265)
                  .build()),
          Map.entry("h264_nvenc", NVENC),
          Map.entry("hevc_nvenc", HEVC_NVENC),
          Map.entry("av1_nvenc", FIXED_GOP),
          Map.entry("h264_qsv", QSV),
          Map.entry("hevc_qsv", QSV),
          Map.entry("av1_qsv", QSV),
          Map.entry("h264_amf", FIXED_GOP),
          Map.entry("hevc_amf", FIXED_GOP),
          Map.entry("av1_amf", FIXED_GOP),
          Map.entry("h264_rkmpp", FIXED_GOP),
          Map.entry("hevc_rkmpp", FIXED_GOP),
          Map.entry("h264_vaapi", VAAPI),
          Map.entry("hevc_vaapi", VAAPI),
          Map.entry("av1_vaapi", VAAPI));

  // By default x265 opens its GOPs, so a forced keyframe is a CRA picture despite -forced-idr, and
  // it adds a keyframe at each scene cut, inside a segment.
  private static final String CLOSED_GOP_X265_PARAMETERS = "no-scenecut=1:no-open-gop=1";

  private static final String FLUSH_PACKETS = "-flush_packets";
  private static final String COPY_PRIOR_SEEK_START = "-copypriorss";
  // Places the input that follows on the timeline of the input whose index the option names.
  private static final String SYNC_TO_INPUT = "-isync";

  // The copy of the source that the encode of a profile 5 source reads: fragmented MP4, whose
  // muxer writes each packet as soon as it has one and whose movie timescale keeps every timestamp
  // the source's demuxer reads. skip_trailer stops the muxer from keeping an index entry of every
  // fragment for a random-access index that the pipe has no use for.
  // FFmpeg writes each output's metadata to its error output, where the worker reads the
  // framecrc of the chosen source streams, so no output copies the source's metadata or chapters.
  private static final List<String> NO_SOURCE_METADATA =
      List.of("-map_metadata", "-1", "-map_chapters", "-1");
  private static final String STANDARD_OUTPUT = "pipe:1";
  private static final String FRAMECRC = "framecrc";
  private static final List<String> FRAMECRC_ON_STANDARD_OUTPUT =
      List.of("-f", FRAMECRC, STANDARD_OUTPUT);
  // A keyframe scan's options before its seek: its times lie on the attempt's zero-based timeline.
  private static final List<String> KEYFRAME_SCAN_OPTIONS =
      List.of("-nostdin", "-v", "quiet", COPY_TIMESTAMPS, START_AT_ZERO);
  // A first picture check reads q on its standard input. FFmpeg reads that input when its main
  // thread wakes to report progress, by default every 0.5 s, and at most once every 100 ms. Waking
  // every 10 ms makes FFmpeg act on q within about 100 ms, in which it still reads on past the
  // check's end on fast storage.
  private static final List<String> FIRST_PICTURE_CHECK_OPTIONS =
      List.of("-stats_period", "0.01", "-v", "quiet", COPY_TIMESTAMPS, START_AT_ZERO);
  private static final List<String> SOURCE_COPY_OUTPUT =
      List.of(
          "-f",
          "mp4",
          "-movflags",
          "delay_moov+default_base_moof+frag_keyframe+skip_trailer",
          "-frag_duration",
          "1",
          "-movie_timescale",
          "1000000",
          FLUSH_PACKETS,
          "1",
          STANDARD_OUTPUT);

  static final List<String> MP4_MOVFLAGS =
      List.of("cmaf", "delay_moov", "skip_trailer", "frag_keyframe", "frag_discont");

  // How far past the advertised end the padded audio runs: further than any codec's frame lasts, so
  // that the encoder writes the frame that holds the advertised end whole. The producer drops every
  // padded audio sample that starts at or after the advertised end.
  private static final Duration PADDED_AUDIO_RUN_PAST_ADVERTISED_END = Duration.ofSeconds(1);

  // libswresample starts its output at first_pts, here time zero: it writes silence up to a first
  // frame that starts later and drops the samples of one that starts earlier (async=1), to the
  // sample (min_comp=0). From there it counts its output's times itself, and fills with silence
  // a gap in its input's times of 10 ms or more (min_hard_comp), which is less than a frame of
  // any codec the worker decodes lasts, and more than the rounding of any time lasts.
  private static final String PADDED_OR_TRIMMED_TO_ZERO =
      "aresample=async=1:min_comp=0:min_hard_comp=0.01:first_pts=0";

  private static final String STEREO = "stereo";
  private static final String TRUEHD = "truehd";

  // The input each audio encoder takes, as FFmpeg 8 negotiates it: the sample formats and rates
  // that the encoder lists, and the channel layout that FFmpeg gives the job's channel count, the
  // encoder's first layout of that count or else FFmpeg's default one. A padded encode converts its
  // audio to that input before apad, in the one conversion FFmpeg would run before the encoder: a
  // resampler that met silence instead of the end of its input would change the last source
  // samples it writes, and a conversion split around apad rounds every sample differently.
  private static final Map<Integer, String> DEFAULT_CHANNEL_LAYOUTS =
      Map.of(1, "mono", 2, STEREO, 6, "5.1", 8, "7.1");

  private static final String AAC = "aac";
  private static final String LIBOPUS = "libopus";
  private static final String FLAC = "flac";
  private static final String VORBIS = "vorbis";
  private static final String FRAME_SIZE = "-frame_size:a";
  private static final StreamTime MEDIA_TIME_ZERO = new StreamTime(0, 1, 1);

  // Each audio option that a job's audio takes, and the form that names one audio stream of the
  // output once that stream's position among the output's audio streams follows it.
  private static final Map<String, String> PER_STREAM_AUDIO_OPTIONS =
      Map.of(
          "-c:a",
          "-c:a:",
          "-af",
          "-filter:a:",
          "-b:a",
          "-b:a:",
          "-ac",
          "-ac:a:",
          "-ch_layout",
          "-ch_layout:a:",
          FRAME_SIZE,
          "-frame_size:a:",
          "-bsf:a",
          "-bsf:a:",
          "-vbr",
          "-vbr:a:",
          "-mapping_family",
          "-mapping_family:a:");

  private static final Map<Integer, String> AC3_CHANNEL_LAYOUTS =
      Map.of(1, "mono", 2, STEREO, 3, "3.0(back)", 4, "quad(side)", 5, "5.0(side)", 6, "5.1(side)");

  private static final Map<String, AudioEncoderInput> AUDIO_ENCODER_INPUTS =
      Map.of(
          AAC,
          AudioEncoderInput.of(
              "fltp",
              "96000|88200|64000|48000|44100|32000|24000|22050|16000|12000|11025|8000|7350",
              DEFAULT_CHANNEL_LAYOUTS),
          "ac3",
          AudioEncoderInput.of("fltp", "48000|44100|32000", AC3_CHANNEL_LAYOUTS),
          "eac3",
          AudioEncoderInput.of("fltp", "48000|44100|32000", AC3_CHANNEL_LAYOUTS),
          "opus",
          AudioEncoderInput.of("fltp", "48000", Map.of(1, "mono", 2, STEREO)),
          LIBOPUS,
          AudioEncoderInput.of("s16|flt", "48000|24000|16000|12000|8000", DEFAULT_CHANNEL_LAYOUTS),
          FLAC,
          new AudioEncoderInput("s16|s32", Optional.empty(), DEFAULT_CHANNEL_LAYOUTS),
          "alac",
          new AudioEncoderInput(
              "s32p|s16p",
              Optional.empty(),
              Map.of(
                  1,
                  "mono",
                  2,
                  STEREO,
                  3,
                  "3.0",
                  4,
                  "4.0",
                  5,
                  "5.0",
                  6,
                  "5.1",
                  7,
                  "6.1(back)",
                  8,
                  "7.1(wide)")));

  // Each encoder's frame and the lead of its first input sample over its first frame without
  // priming, in samples at its sample rate SR, as the pinned FFmpeg writes them: FFmpeg's AAC
  // encoder primes a whole frame of 1,024 samples, AC-3 and E-AC-3 256 of 1,536, FFmpeg's opus
  // encoder 120 of 960, and libopus 6.5 ms of 20 ms. ALAC and FLAC prime nothing. FFmpeg's FLAC
  // encoder frames the longest FLAC block size that lasts at most 105 ms.
  private static final Map<String, AudioFrames> AUDIO_ENCODER_FRAMES =
      Map.of(
          AAC,
          new AudioFrames("1024", "0"),
          "ac3",
          new AudioFrames("1536", "1280"),
          "eac3",
          new AudioFrames("1536", "1280"),
          "opus",
          new AudioFrames("960", "840"),
          LIBOPUS,
          new AudioFrames("SR/50", "SR*27/2000"),
          "alac",
          new AudioFrames("4096", "0"),
          FLAC,
          new AudioFrames(longestBlockWithin105Milliseconds(), "0"));

  // How long after its keyframe seek position an encoded replacement attempt's audio starts at the
  // latest: a margin for a demuxer that delivers its first audio sample after the keyframe it seeks
  // to.
  private static final Duration AUDIO_AFTER_THE_KEYFRAME = Duration.ofSeconds(1);

  private static String longestBlockWithin105Milliseconds() {
    var sizes = List.of(32768, 16384, 8192, 4608, 4096, 2304, 2048, 1152, 1024, 576, 512, 256);
    var blockSize = new StringBuilder();
    for (var size : sizes) {
      blockSize.append("if(gte(trunc(SR*105/1000),").append(size).append("),").append(size);
      blockSize.append(',');
    }

    return blockSize.append("192").append(")".repeat(sizes.size())).toString();
  }

  // The longest argument Linux passes to a program: MAX_ARG_STRLEN, 32 pages, holds the argument
  // and its terminating NUL, and a page is at least 4 KiB.
  private static final int LONGEST_ARGUMENT_BYTES = 32 * 4096 - 1;

  /**
   * @throws IllegalStateException when the job still carries a keyframe search time, which the
   *     engine replaces with the seek position it finds before it builds the command
   */
  public FfmpegPipeline buildPipeline(TranscodeJob job) {
    if (job.request().readFromLastKeyframePresentingAtOrBefore().isPresent()) {
      throw new IllegalStateException(
          "The engine finds the keyframe that the attempt reads from before it builds its command");
    }

    if (needsRpuMove(job.request())) {
      return new FfmpegPipeline.RpuMovingPipe(
          buildSourceCopyCommand(job),
          buildCommand(job, EncoderInput.COPY_OF_THE_SOURCE),
          mapsAudio(job.request()));
    }

    return new FfmpegPipeline.SingleProcess(
        buildCommand(job, EncoderInput.SOURCE),
        readsAudioFromItsOwnInput(job.request(), EncoderInput.SOURCE));
  }

  // The encode of a profile 5 source's copy reads the copy on its standard input, and any audio
  // that it maps, copied or encoded, from the source, an input of its own. FFmpeg holds the copy
  // back while that audio trails, as it holds a single command's video input.
  private static boolean mapsAudio(TranscodeRequest request) {
    var decision = request.transcodeDecision();
    return decision.audioDecision().mode() != AudioMode.NONE || !decision.renditions().isEmpty();
  }

  // Dolby Vision profiles 5 and 10.0 have no compatible base, and of those only profile 5 is
  // HEVC, so only its picture needs the RPU that FFmpeg's HEVC decoder skips when the RPU starts a
  // sample. A job whose mode copies the video decodes nothing, whatever its video decision.
  private static boolean needsRpuMove(TranscodeRequest request) {
    var decision = request.transcodeDecision();
    if (!decision.transcodeMode().encodesVideo()) {
      return false;
    }

    return profile5HevcSourceOf(decision.videoDecision())
        .filter(present -> mayStartSamplesWithRpus(present.rpuPlacement()))
        .isPresent();
  }

  // The copy stamps a packet without a presentation time with its decode time, so the encode of
  // the copy loses the pictures that B-frames reorder. A source whose packets the probe did not see
  // carry presentation times stays with one FFmpeg. For a raw HEVC stream that is enough: FFmpeg's
  // HEVC parser starts each packet at a unit that begins an access unit, never at an RPU after the
  // first packet, so an RPU after its picture's slices ends the packet where the decoder reads it.
  private static Optional<VideoDynamicRange.DolbyVision.Present> profile5HevcSourceOf(
      VideoDecision video) {
    if (!(video instanceof VideoDecision.Encode encode)
        || !encode.sourcePacketsCarryPresentationTimes()
        || !encode.sourceCodecFamily().equals(Optional.of(CodecFamily.HEVC))
        || encode.sourceDynamicRange().compatibleBase() != VideoDynamicRange.CompatibleBase.NONE
        || !(encode.sourceDynamicRange().dolbyVision()
            instanceof VideoDynamicRange.DolbyVision.Present present)) {
      return Optional.empty();
    }

    return Optional.of(present);
  }

  // Samples that start with RPUs are moved as the shifted layout, which mkvmerge wrote before
  // version 57, whether or not its start was cut away. The probe cannot tell that layout from one
  // whose RPUs start their own pictures' samples, which no known muxer writes, and to each of whose
  // pictures the move gives the next picture's RPU. A probe that could not tell the placement may
  // leave RPUs where they start samples or where the decoder ignores them, so the move covers it
  // too: a source whose every RPU ends its sample passes unchanged.
  private static boolean mayStartSamplesWithRpus(
      VideoDynamicRange.DolbyVisionRpuPlacement placement) {
    return switch (placement) {
      case STARTS_SAMPLE, UNSPECIFIED -> true;
      case AFTER_OWN_PICTURE -> false;
    };
  }

  private List<String> buildCommand(TranscodeJob job, EncoderInput input) {
    var cmd = new ArrayList<String>();
    var decision = job.request().transcodeDecision();
    var mode = decision.transcodeMode();

    addInputAndStreamSelection(cmd, job, input);
    addCommonFlags(cmd);
    addCodecArgs(cmd, job, input);

    if (mode.encodesVideo()) {
      addFrameRateArgs(cmd, job.request());
      addKeyframeArgs(cmd, job);
    }

    addFragmentedMp4Output(cmd);
    addSourceStreamsOutput(cmd, decision, sourceStreamInputs(job.request(), input));
    if (readsAudioFromItsOwnInput(job.request(), input)) {
      addVideoInUse(cmd, decision, AUDIO_INPUT);
    }

    addSubtitleClock(cmd, job.request(), input);
    return List.copyOf(cmd);
  }

  // The copy reads the source's video with the single command's seek and keeps the timestamps that
  // the source's demuxer reads, which the encode of the copy shifts as the single command's
  // -start_at_zero shifts its own. The copy carries no audio: the mp4 muxer writes nothing until
  // every track has a sample, so audio would hold back every picture read before its first sample,
  // and the encode of the copy reads the audio from the source itself. The mp4 muxer keeps a Dolby
  // Vision configuration record only when the compliance is unofficial.
  private List<String> buildSourceCopyCommand(TranscodeJob job) {
    var request = job.request();
    var video = request.transcodeDecision().videoDecision();
    var cmd = new ArrayList<>(List.of(ffmpegPath, "-y"));
    addSeekArgs(cmd, request);
    cmd.addAll(List.of("-i", request.sourcePath().toString(), "-map", "0:" + video.streamIndex()));
    addTimestampFlags(cmd);
    addMuxingFlags(cmd);
    cmd.addAll(List.of("-c:v", "copy", "-strict", "unofficial"));
    cmd.addAll(SOURCE_COPY_OUTPUT);
    addVideoTimingOutput(cmd, video);
    return List.copyOf(cmd);
  }

  // The FFmpeg that encodes copies the chosen source streams' packets, from the keyframe its seek
  // reads on, to a framecrc on its error output, its second output: the worker reads there where
  // each stream's last source sample ends. FFmpeg writes each record at once, so that no log line
  // splits it. Audio that the job encodes is also decoded, by the decoder that the encode uses, to
  // PCM as the framecrc's third stream: a decoder discards trailing padding that only side data
  // records, which no packet's duration shows.
  private static void addSourceStreamsOutput(
      List<String> cmd, TranscodeDecision decision, SourceStreamInputs inputs) {
    cmd.addAll(List.of("-map", inputs.video() + ":" + decision.videoDecision().streamIndex()));
    addSourceAudioStreams(cmd, decision, inputs.audio());
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(List.of("-f", FRAMECRC, FLUSH_PACKETS, "1", "pipe:2"));
  }

  // The decoded PCM trails the other streams as the encoded audio does, and FFmpeg holds an input
  // back only while every output stream that it feeds runs ahead of the one that trails. Mapped
  // from the video's input, the PCM would keep that input reading on, so a copy's framecrc reads
  // its audio from the audio's own input. The held encode's one filter graph keeps its video
  // beside its audio, and its framecrc stays with the first input.
  private static SourceStreamInputs sourceStreamInputs(
      TranscodeRequest request, EncoderInput input) {
    if (copiesVideoBesideAudioOfItsOwnInput(request, input)) {
      return new SourceStreamInputs(input.sourceInputIndex(), AUDIO_INPUT);
    }

    return new SourceStreamInputs(input.sourceInputIndex(), input.sourceInputIndex());
  }

  private static boolean copiesVideoBesideAudioOfItsOwnInput(
      TranscodeRequest request, EncoderInput input) {
    return readsAudioFromItsOwnInput(request, input) && !holdsLastFrame(request);
  }

  // The exclusions undo both maps of a named stream that is no audio stream, and the PCM encoder
  // applies only to an audio stream, so the producer still refuses the job for its sound track.
  private static void addSourceAudioStreams(
      List<String> cmd, TranscodeDecision decision, int source) {
    if (!decision.renditions().isEmpty()) {
      addSourceRenditionStreams(cmd, decision.renditions(), source);
      return;
    }

    var audio = decision.audioDecision();
    if (audio.mode() != AudioMode.TRANSCODE) {
      addAudioStreamSelection(cmd, audio, source);
      cmd.addAll(List.of("-c", "copy", COPY_PRIOR_SEEK_START, "1"));
      return;
    }

    var audioMap = audioMap(audio, source);
    cmd.addAll(List.of("-map", audioMap, "-map", audioMap));
    addNamedAudioStreamExclusions(cmd, audio, source);
    cmd.addAll(List.of("-c", "copy", COPY_PRIOR_SEEK_START, "1", "-c:a:1", "pcm_f32le"));
  }

  // Each rendition's stream once, in the order of the first output's sound tracks: the packets of
  // a rendition that the job copies, and the decoded samples of one that it encodes. The framecrc
  // carries no packets of an encoded rendition's stream. FFmpeg copies a stream with the
  // parameters that it read when it opened the source, and it writes no framecrc for an audio
  // stream whose sample rate it had not read by then, as for an MPEG-TS track that starts late;
  // the encode reads such a track's parameters from its first decoded frame.
  private static void addSourceRenditionStreams(
      List<String> cmd, List<AudioRendition> renditions, int source) {
    for (var rendition : renditions) {
      cmd.addAll(List.of("-map", audioMap(rendition.decision(), source)));
    }

    addNamedAudioStreamExclusions(cmd, renditions.getFirst().decision(), source);
    cmd.addAll(List.of("-c", "copy", COPY_PRIOR_SEEK_START, "1"));
    IntStream.range(0, renditions.size())
        .filter(audioStream -> renditions.get(audioStream).encodes())
        .forEach(audioStream -> cmd.addAll(List.of("-c:a:" + audioStream, "pcm_f32le")));
  }

  /**
   * The command that checks where an encode's read from a seek position starts (ADR 0037, seek): it
   * copies the chosen video stream's first packet, beside the chosen audio's, from where the job
   * attempt's own seek to the position starts reading, to a framecrc on standard output. It reads
   * the attempt's own streams, so its times lie on the attempt's zero-based timeline, whose zero is
   * the earliest start among the streams that a command reads.
   */
  List<String> buildSeekLandingCommand(
      Path source, TranscodeDecision decision, Duration seekPosition) {
    var cmd = new ArrayList<>(List.of(ffmpegPath));
    cmd.addAll(KEYFRAME_SCAN_OPTIONS);
    cmd.addAll(List.of("-ss", seekArgument(seekPosition), "-i", source.toString()));
    addChosenSourceStreams(cmd, decision, 0);
    cmd.addAll(
        List.of(
            "-c",
            "copy",
            COPY_INITIAL_NON_KEYFRAMES,
            COPY_PRIOR_SEEK_START,
            "1",
            "-frames:v",
            "1"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(FRAMECRC_ON_STANDARD_OUTPUT);
    return List.copyOf(cmd);
  }

  /**
   * The command that finds the first picture of an encode's read from a seek position (ADR 0037,
   * seek): from where the job attempt's own seek to the position starts reading, it decodes the
   * chosen video stream as the attempt does and writes the decoder's first picture to a framecrc on
   * standard output. It copies the chosen video and audio streams' packets, which keep its times on
   * the attempt's zero-based timeline, to a second framecrc on standard error, which FFmpeg writes
   * as it reads: the first output writes nothing before the picture. The command reads until the
   * worker sends q on standard input, after which FFmpeg decodes the packets that it has read. One
   * decoding thread delivers each picture once the pictures that it waits for have decoded, without
   * frame threads' delay.
   */
  List<String> buildFirstPictureCommand(
      Path source, TranscodeDecision decision, Duration seekPosition) {
    var cmd = new ArrayList<>(List.of(ffmpegPath));
    cmd.addAll(FIRST_PICTURE_CHECK_OPTIONS);
    cmd.addAll(List.of("-threads", "1"));
    if (seekPosition.isPositive()) {
      cmd.addAll(List.of("-ss", seekArgument(seekPosition), "-noaccurate_seek"));
    }

    cmd.addAll(List.of("-i", source.toString()));
    cmd.addAll(
        List.of(
            "-map",
            "0:" + decision.videoDecision().streamIndex(),
            "-c:v:0",
            "wrapped_avframe",
            "-fps_mode:v:0",
            "passthrough",
            "-enc_time_base:v:0",
            "demux",
            "-frames:v:0",
            "1",
            FLUSH_PACKETS,
            "1"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(FRAMECRC_ON_STANDARD_OUTPUT);
    addChosenSourceStreams(cmd, decision, 0);
    cmd.addAll(
        List.of(
            "-c",
            "copy",
            COPY_INITIAL_NON_KEYFRAMES,
            COPY_PRIOR_SEEK_START,
            "1",
            FLUSH_PACKETS,
            "1"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(List.of("-f", FRAMECRC, "pipe:2"));
    return List.copyOf(cmd);
  }

  /**
   * The command of a keyframe scan in the search for the keyframe that an encode reads from (ADR
   * 0037, seek): it copies the packets of the chosen video and audio streams, without decoding
   * them, from where a seek to the position lands for the length, to a framecrc on standard output.
   * It reads the attempt's own streams, so its times lie on the attempt's zero-based timeline. Like
   * the landing command, it copies the packets before the seek's target that the seek reads.
   */
  List<String> buildKeyframeScanCommand(
      Path source, TranscodeDecision decision, Duration from, Duration length) {
    var cmd = new ArrayList<>(List.of(ffmpegPath));
    cmd.addAll(KEYFRAME_SCAN_OPTIONS);
    if (from.isPositive()) {
      cmd.addAll(List.of("-ss", seekArgument(from)));
    }

    cmd.addAll(List.of("-t", seekArgument(length), "-i", source.toString()));
    addChosenSourceStreams(cmd, decision, 0);
    cmd.addAll(List.of("-c", "copy", COPY_INITIAL_NON_KEYFRAMES, COPY_PRIOR_SEEK_START, "1"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(FRAMECRC_ON_STANDARD_OUTPUT);
    return List.copyOf(cmd);
  }

  // The copy's muxer replaces each video packet's duration with the gap to the next packet's
  // decode time; this output's framecrc keeps the duration the source's demuxer read, which the
  // worker writes back into the copy. The worker waits for each packet's record before it passes
  // the packet's sample on, so every record is flushed as it is written.
  private static void addVideoTimingOutput(List<String> cmd, VideoDecision video) {
    cmd.addAll(List.of("-map", "0:" + video.streamIndex(), "-c:v", "copy"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(List.of("-f", FRAMECRC, FLUSH_PACKETS, "1"));
  }

  // The encode of the copy reads the copy's video on its standard input, where FFmpeg reads no
  // commands while it reads media, and the source's audio from the source, seeked as the single
  // command seeks it. -isync shifts the copy's timestamps by the difference between the two inputs'
  // start times: with -start_at_zero, both then lie on the single command's timeline.
  private void addInputAndStreamSelection(List<String> cmd, TranscodeJob job, EncoderInput input) {
    var request = job.request();
    var decision = request.transcodeDecision();
    cmd.addAll(List.of(ffmpegPath, "-y"));
    if (input == EncoderInput.SOURCE) {
      cmd.addAll(gpuDecodeOptions(job));
      addSourceInputsAndStreamSelection(cmd, request);
      return;
    }

    var source = input.sourceInputIndex();
    cmd.addAll(gpuDecodeOptions(job));
    cmd.addAll(
        List.of(
            "-analyzeduration",
            "1",
            "-fpsprobesize",
            "0",
            SYNC_TO_INPUT,
            String.valueOf(source),
            "-f",
            "mp4",
            "-i",
            "pipe:0"));
    addSourceInput(cmd, request);
    addSubtitleInput(cmd, request, input);
    cmd.addAll(List.of("-map", encodedVideoMap(decision, "0:v:0")));
    addAudioStreamSelection(cmd, decision.audioDecision(), source);
    addRenditionStreamSelection(cmd, decision, source);
  }

  // A demuxer that seeks reads on from a keyframe and never returns the packet of a line that
  // began before it, so an attempt that read its subtitle from the video's input would draw a line
  // already on screen only from the stream's next line. The subtitle therefore comes from an input
  // of its own, which starts reading earlier (SUBTITLE_LOOK_BACK). An input of a format whose
  // timestamps may jump starts its timeline at the earliest start among the streams in use, which
  // differ here from the source input's, so -isync places this input on that input's timeline.
  private static void addSubtitleInput(
      List<String> cmd, TranscodeRequest request, EncoderInput input) {
    if (burnedInSubtitleOf(request.transcodeDecision()).isEmpty()) {
      return;
    }

    cmd.addAll(List.of(SYNC_TO_INPUT, String.valueOf(input.sourceInputIndex())));
    cmd.addAll(SubtitleOverlay.inputTiming());
    var seekPosition = inputSeekPosition(request).minus(SUBTITLE_LOOK_BACK);
    if (seekPosition.isPositive()) {
      cmd.addAll(List.of("-ss", seekArgument(seekPosition)));
    }

    cmd.addAll(List.of("-i", request.sourcePath().toString()));
  }

  // FFmpeg draws a subtitle up to the presentation time of the last packet that it read from a
  // stream in use of the subtitle's input, and reads on to the stream's next line when the input
  // has no other stream in use. A video stream's packets lie in decoding order, so their times
  // run ahead of the read position by up to the reorder depth, and a line would start and end
  // that many pictures late. Audio packets lie in the order of their times, so the input's first
  // audio stream counts the subtitle's time, a second behind (SubtitleOverlay.inputTiming),
  // through a copy to FFmpeg's null muxer, which writes nothing. That muxer refuses an output
  // without a stream, and a source may have no audio, so the output also copies the video that
  // the encode decodes: FFmpeg then reads the two inputs level with each other, and that input's
  // packets time no canvas.
  private static void addSubtitleClock(
      List<String> cmd, TranscodeRequest request, EncoderInput input) {
    var decision = request.transcodeDecision();
    if (burnedInSubtitleOf(decision).isEmpty()) {
      return;
    }

    var firstAudioStreamIfAny = subtitleInput(request, input) + ":a:0?";
    cmd.addAll(List.of("-map", decodedVideo(decision, input), "-map", firstAudioStreamIfAny));
    cmd.addAll(List.of("-c", "copy"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(List.of("-f", "null", "-"));
  }

  private static String decodedVideo(TranscodeDecision decision, EncoderInput input) {
    if (input == EncoderInput.SOURCE) {
      return "0:" + decision.videoDecision().streamIndex();
    }

    return "0:v:0";
  }

  // The subtitle's input follows the source's inputs: the one that the video reads, the source
  // beside the copy, and the audio's own.
  private static int subtitleInput(TranscodeRequest request, EncoderInput input) {
    if (readsAudioFromItsOwnInput(request, input)) {
      return AUDIO_INPUT + 1;
    }

    return input.sourceInputIndex() + 1;
  }

  // Only an encode draws on its pictures, and a request refuses a burned-in subtitle in a mode
  // that copies the video.
  private static Optional<BurnedInSubtitle> burnedInSubtitleOf(TranscodeDecision decision) {
    if (decision.videoDecision() instanceof VideoDecision.Encode encode) {
      return encode.burnedInSubtitle();
    }

    return Optional.empty();
  }

  private static String encodedVideoMap(TranscodeDecision decision, String sourceVideo) {
    if (burnedInSubtitleOf(decision).isPresent()) {
      return BURNED_VIDEO_LABEL;
    }

    return sourceVideo;
  }

  // The options apply to the input that follows them, the one whose video the encode decodes. A
  // second input of the source feeds only the audio.
  private static List<String> gpuDecodeOptions(TranscodeJob job) {
    if (!reshapesDolbyVisionOnTheGpu(job)) {
      return List.of();
    }

    return GPU_DECODE_OPTIONS;
  }

  // The GPU filters run a job only when the encoder passed the worker's test encode of them and
  // every filter before the encoder takes CUDA frames. bwdif takes frames from system memory, and
  // no recording shows the hardware decode of AV1 profile 10.0 with its RPUs, so an interlaced
  // source and a source of another codec than HEVC keep the CPU filters. FFmpeg turns a picture by
  // its display matrix only in system memory, so a source that turns its picture keeps them too.
  // So does an encode that burns in a subtitle, which the overlay draws in system memory.
  private static boolean reshapesDolbyVisionOnTheGpu(TranscodeJob job) {
    return job.gpuDolbyVisionReshapeVerified()
        && pictureConversion(job) == PictureConversion.RESHAPE_DOLBY_VISION_TO_PQ
        && job.request().transcodeDecision().videoDecision() instanceof VideoDecision.Encode encode
        && encode.sourceCodecFamily().equals(Optional.of(CodecFamily.HEVC))
        && encode.deinterlace().isEmpty()
        && encode.sourceRotationDegrees() == 0
        && encode.burnedInSubtitle().isEmpty();
  }

  // ADR 0043 reads each track of an encoded replacement attempt from at most one segment period
  // before its first segment. A filter cannot trim copied packets, so the copy drops the packets
  // before that point, however far back the keyframe that the seek reads lies: an attempt that
  // encodes video from a later segment starts its copied audio one segment period before that
  // segment. One that holds the last frame encodes its video from its seek instead, and the mp4
  // muxer holds every picture until the audio has a packet, so its audio starts at that seek too.
  // Empty for any other attempt.
  private static Optional<Duration> copiedAudioStart(TranscodeRequest request) {
    if (holdsLastFrame(request)) {
      return encodingStart(request);
    }

    return firstSegmentStartOfAnEncode(request)
        .map(start -> start.minus(Duration.ofSeconds(request.targetSegmentDuration())));
  }

  // The video copy keeps the chosen video in use during the seek and shows where it landed.
  // A scan has no default track. Each encode counts from its own first sample.
  static List<String> flacScanArguments(
      TranscodeRequest request, Duration until, List<String> input) {
    // Concat already subtracts the file's start. Its own start can be a negative priming
    // packet, so neither shift the packets again nor seek relative to that packet.
    var cmd =
        new ArrayList<>(
            List.of("-nostdin", "-v", "error", "-xerror", COPY_TIMESTAMPS, "-seek_timestamp", "1"));
    var seek = inputSeekPosition(request);
    cmd.addAll(List.of("-t", seekArgument(until.minus(seek))));
    addSourceInput(cmd, request, input);
    var decision = request.transcodeDecision();
    addRenditionStreamSelection(cmd, decision, 0);
    var position = 0;
    for (var rendition : decision.renditions()) {
      var first = rendition.firstSample().orElseThrow();
      var audio =
          new OutputAudio(
              rendition.decision(), rendition.sourceAudio(), Optional.of(gridOf(rendition, first)));
      // A seek before this track must not add preroll silence ahead of the track.
      var timing =
          seek.isZero() || first.mediaTime().compareTo(MediaTime.of(seek)) >= 0
              ? request.toBuilder().startSequenceNumber(0).build()
              : request;
      cmd.addAll(namingAudioStream(position++, audioArgs(audio, timing)));
    }

    cmd.addAll(
        List.of(
            "-map",
            "0:" + decision.videoDecision().streamIndex(),
            "-c:v",
            "copy",
            "-copytb",
            "1",
            "-copyinkf:v",
            "-copypriorss:v",
            "1",
            "-avoid_negative_ts",
            "disabled"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(FRAMECRC_ON_STANDARD_OUTPUT);
    return List.copyOf(cmd);
  }

  // An input that decodes the audio that the job encodes takes that decoder's options.
  private static void addSourceInput(List<String> cmd, TranscodeRequest request) {
    addSourceInput(cmd, request, List.of("-i", request.sourcePath().toString()));
  }

  private static void addSourceInput(
      List<String> cmd, TranscodeRequest request, List<String> input) {
    addSeekArgs(cmd, request);
    var decision = request.transcodeDecision();
    encodeInNamedLayout(new OutputAudio(decision.audioDecision(), request.sourceAudio()))
        .ifPresent(options -> cmd.addAll(options.inputOptions()));
    for (var rendition : decision.renditions()) {
      encodeInNamedLayout(new OutputAudio(rendition.decision(), rendition.sourceAudio()))
          .ifPresent(options -> cmd.addAll(options.inputOptions()));
    }

    cmd.addAll(input);
  }

  // A demuxer ends every stream of its input only at the end of the whole file, and until then
  // FFmpeg keeps back the last packets inside a frame-threaded audio decoder, the audio encoder's
  // last frame and all of apad's silence. FFmpeg holds an input back only while every output
  // stream that it feeds runs ahead of the one that trails. Read from the input that also feeds
  // the encoded audio, a copied video therefore ran on once the audio's packets stopped, and that
  // audio came out only at the end of the file, after the worker had delivered the segments it
  // belongs to. A copy that encodes its audio reads the audio from a second input of the source
  // instead, seeked as the first, and every output takes its audio from that input
  // (sourceStreamInputs), so the first input feeds only video and FFmpeg holds it back while the
  // audio trails. The audio's input keeps its video in use (addVideoInUse).
  //
  // For a format whose timestamps may jump, such as MPEG-TS, FFmpeg starts an input's timeline at
  // the earliest start among the streams that the input's outputs use. The audio's input uses the
  // video and the audio, as the one input did, so its timeline is the one input's, and -isync
  // places the first input, which uses the video alone, on it. Placed the other way round, both
  // inputs would count from the video's start, and audio that starts before the video would lose
  // that lead.
  //
  // FFmpeg counts an encoded audio stream as ended once its filter graph ends, before the encoder
  // has written the frames queued for it. apad keeps that graph running up to the advertised end.
  // Without padding, the video's input runs on while the encoder writes its last frames, and the
  // producer fails an attempt whose audio then arrives after its segment (AudioSampleQueue).
  //
  // The held encode reads its audio from a second input for tpad, which repeats the last picture
  // once its input ends: read from the audio's input, the video ended only once all of the audio
  // after it had gone through the audio's decoder, filters and encoder. Its video's filters and
  // the filtered audio meet in one filter graph, which filters each output in turn from the one
  // with the earliest time, so its pictures do not run ahead of the audio, and that graph maps the
  // encode's outputs (addOneFilterGraphOfBothInputs).
  private void addSourceInputsAndStreamSelection(List<String> cmd, TranscodeRequest request) {
    if (!readsAudioFromItsOwnInput(request, EncoderInput.SOURCE)) {
      addSourceInput(cmd, request);
      addSubtitleInput(cmd, request, EncoderInput.SOURCE);
      addStreamSelection(cmd, request.transcodeDecision());
      return;
    }

    if (holdsLastFrame(request)) {
      addSourceInput(cmd, request);
      cmd.addAll(List.of(SYNC_TO_INPUT, String.valueOf(EncoderInput.SOURCE.sourceInputIndex())));
      addSourceInput(cmd, request);
      addSubtitleInput(cmd, request, EncoderInput.SOURCE);
      return;
    }

    cmd.addAll(List.of(SYNC_TO_INPUT, String.valueOf(AUDIO_INPUT)));
    addSeekArgs(cmd, request);
    cmd.addAll(List.of("-i", request.sourcePath().toString()));
    addSourceInput(cmd, request);
    addStreamSelection(cmd, request.transcodeDecision(), AUDIO_INPUT);
  }

  // An encode that holds no frame keeps the one input. The held encode names the audio that it
  // encodes as the input of a filter graph, which FFmpeg refuses for a stream that is no audio
  // stream, so a named stream that the worker did not read as audio, the variant's or an encoded
  // rendition's, stays with the one input's optional map, and the producer refuses the output
  // without that sound track as the job's error. A copy's optional map does the same from the
  // second input.
  private static boolean readsAudioFromItsOwnInput(TranscodeRequest request, EncoderInput input) {
    var decision = request.transcodeDecision();
    if (input != EncoderInput.SOURCE || !encodesAudio(decision)) {
      return false;
    }

    if (!encodesVideo(request)) {
      return true;
    }

    return holdsLastFrame(request) && readEveryNamedStreamThatItEncodes(request);
  }

  // A rendition always names its stream.
  private static boolean readEveryNamedStreamThatItEncodes(TranscodeRequest request) {
    var decision = request.transcodeDecision();
    var readTheVariantsAudio =
        !namesAudioStream(decision.audioDecision()) || request.sourceAudio().isPresent();
    return readTheVariantsAudio
        && decision.renditions().stream()
            .filter(AudioRendition::encodes)
            .allMatch(rendition -> rendition.sourceAudio().isPresent());
  }

  // A rendition that the job encodes trails as the variant's own encoded audio does.
  private static boolean encodesAudio(TranscodeDecision decision) {
    return decision.audioDecision().mode() == AudioMode.TRANSCODE
        || decision.renditions().stream().anyMatch(AudioRendition::encodes);
  }

  // The encode's video filters and each audio stream's that it encodes, as one filter graph of the
  // two inputs, and the maps of the output's streams: the video, then the variant's audio or each
  // rendition in turn, a copied one straight from the audio's input. The video's filters and the
  // audio's, which may be a graph of their own whose one unlabelled input and output these labels
  // name, leave the output's options for the graphs. FFmpeg rebuilds a whole filter graph when the
  // frames of one of its inputs change format, and a rebuilt tpad has no picture left to hold once
  // the video has ended. Each audio stream's filters therefore run in a graph of their own, whose
  // output keeps its first format through a rebuild, so the graph that holds the picture is never
  // rebuilt for the audio. That output takes the encoder's input, which the encoder could no longer
  // negotiate across the graphs: the format of the first frames would decide the channels, and an
  // integer downmix would lower the level.
  private static void addOneFilterGraphOfBothInputs(List<String> cmd, TranscodeDecision decision) {
    var video = takeOptionValue(cmd, "-vf").orElseThrow();
    var heldVideo =
        new StringBuilder(
            "[0:" + decision.videoDecision().streamIndex() + "]" + video + HELD_VIDEO_LABEL);
    var maps = new ArrayList<>(List.of("-map", HELD_VIDEO_LABEL));
    for (var track : heldAudio(cmd, decision)) {
      var map =
          switch (track) {
            case HeldAudio.Filtered(var streamSpecifier, var filters, var name) -> {
              var filtered = "[filtered_" + name + "]";
              var passedOn = "[" + name + "]";
              cmd.addAll(
                  List.of(
                      FILTER_COMPLEX,
                      "[" + AUDIO_INPUT + ":" + streamSpecifier + "]" + filters + filtered));
              heldVideo.append(';').append(filtered).append("anull").append(passedOn);
              yield passedOn;
            }
            case HeldAudio.Copied(var copied) -> copied;
          };
      maps.addAll(List.of("-map", map));
    }

    cmd.addAll(List.of(FILTER_COMPLEX, heldVideo.toString()));
    cmd.addAll(maps);
    if (decision.renditions().stream().anyMatch(rendition -> !rendition.encodes())) {
      addNamedAudioStreamExclusions(cmd, decision.renditions().getFirst().decision(), AUDIO_INPUT);
    }
  }

  private static List<HeldAudio> heldAudio(List<String> cmd, TranscodeDecision decision) {
    var renditions = decision.renditions();
    if (renditions.isEmpty()) {
      var audio = decision.audioDecision();
      var filters = heldFilters(cmd, audio, UnaryOperator.identity());
      return List.of(new HeldAudio.Filtered(audio.sourceStreamSpecifier(), filters, "held_audio"));
    }

    var tracks = new ArrayList<HeldAudio>();
    for (var position = 0; position < renditions.size(); position++) {
      tracks.add(heldRendition(cmd, renditions.get(position), position));
    }

    return tracks;
  }

  // A rendition's options name its stream: the output's audio stream at its position.
  private static HeldAudio heldRendition(List<String> cmd, AudioRendition rendition, int position) {
    var audio = rendition.decision();
    if (!rendition.encodes()) {
      return new HeldAudio.Copied(audioMap(audio, AUDIO_INPUT));
    }

    UnaryOperator<String> naming = option -> PER_STREAM_AUDIO_OPTIONS.get(option) + position;
    return new HeldAudio.Filtered(
        audio.sourceStreamSpecifier(), heldFilters(cmd, audio, naming), "held_audio_" + position);
  }

  // The audio's filters, which leave the output's options, and then the encoder's input. naming
  // gives the form of an audio option that names the audio's stream of the output.
  private static String heldFilters(
      List<String> cmd, AudioDecision audio, UnaryOperator<String> naming) {
    return takeOptionValue(cmd, naming.apply("-af")).orElse("anull")
        + encoderInputOfTheAudio(cmd, audio, naming);
  }

  // An audio stream of the held encode's output, mapped from the output of a graph of its filters
  // when the encode encodes it, or from the audio's input when it copies it.
  private sealed interface HeldAudio {

    // The stream that the graph reads from the audio's input, the graph's filters, and the name of
    // its output, which the video's graph passes on under the name of the encode's output.
    record Filtered(String streamSpecifier, String filters, String name) implements HeldAudio {}

    record Copied(String map) implements HeldAudio {}
  }

  // The encoder's input as FFmpeg negotiates it: the sample formats and rates that the encoder
  // lists, and a named layout's -ch_layout or the layout FFmpeg gives -ac's count, which is the
  // count's default layout for an encoder that lists none.
  private static String encoderInputOfTheAudio(
      List<String> cmd, AudioDecision audio, UnaryOperator<String> naming) {
    var input =
        Optional.ofNullable(
            AUDIO_ENCODER_INPUTS.get(optionValue(cmd, naming.apply("-c:a")).orElseThrow()));
    var layout =
        optionValue(cmd, naming.apply("-ch_layout"))
            .or(() -> input.flatMap(encoder -> encoder.layoutOf(audio.channels())))
            .orElse(audio.channels() + "c");
    return ",aformat="
        + input.map(encoder -> encoder.formatsAndRates() + ":").orElse("")
        + "channel_layouts="
        + layout;
  }

  private static Optional<String> optionValue(List<String> cmd, String option) {
    var index = cmd.indexOf(option);
    if (index < 0) {
      return Optional.empty();
    }

    return Optional.of(cmd.get(index + 1));
  }

  // A Matroska demuxer that discards the video after a seek drops every audio block until one
  // passes the seek's cue, laced frames that reach past the first segment's start among them. And
  // an input of a format whose timestamps may jump starts its timeline at the earliest start among
  // the streams in use, which must stay the earlier of the video's and the audio's for a copy
  // (addSourceInputsAndStreamSelection). The audio's input keeps its video in use, as the one
  // input did, through a copy to FFmpeg's null muxer, which writes nothing and, like every output,
  // no metadata of the source.
  private static void addVideoInUse(List<String> cmd, TranscodeDecision decision, int input) {
    cmd.addAll(List.of("-map", input + ":" + decision.videoDecision().streamIndex(), "-c", "copy"));
    cmd.addAll(NO_SOURCE_METADATA);
    cmd.addAll(List.of("-f", "null", "-"));
  }

  private static Optional<String> takeOptionValue(List<String> cmd, String option) {
    var index = cmd.indexOf(option);
    if (index < 0) {
      return Optional.empty();
    }

    var value = cmd.remove(index + 1);
    cmd.remove(index);
    return Optional.of(value);
  }

  private static void addSeekArgs(List<String> cmd, TranscodeRequest request) {
    var seekPosition = inputSeekPosition(request);
    if (seekPosition.isPositive()) {
      cmd.addAll(List.of("-ss", seekArgument(seekPosition)));
      addDecodeOnlySeekArgs(cmd, request);
    }
  }

  // An encode decodes every picture from the keyframe its seek reads, and its filters trim them at
  // the first segment's start after the frame-rate conversion. FFmpeg's exact seek trims before
  // every filter instead, which drops the picture that the conversion repeats across a gap between
  // pictures up to that start.
  private static void addDecodeOnlySeekArgs(List<String> cmd, TranscodeRequest request) {
    if (encodesVideo(request)) {
      cmd.add("-noaccurate_seek");
    }
  }

  // A job that carries a keyframe seek position, the server's for a copy or the one that the
  // engine's read check keeps or finds for an encode, seeks to that position. A stream copy's
  // keyframe starts the copy's first segment, and the server sends its decode time. An encode's
  // keyframe is the last one whose presentation time lies at or before the first segment's start
  // minus 0.5 s and whose read shows a picture by then, so that the encode decodes the picture that
  // fills that start. For an encode, the server sends that keyframe's presentation time from an MP4
  // or MOV source and its decode time from a Matroska, MPEG-TS or any other source when it stores
  // the keyframes, and the engine checks that read or finds another. An MP4 demuxer seeks by
  // presentation time, so a decode time before the keyframe's
  // presentation time reads from the keyframe before it, a whole GOP earlier. An MPEG-TS seek reads
  // from the last packet whose decode time is at or before the target, so a seek to the segment's
  // boundary skips that keyframe when its decode time lies far enough before the boundary. The seek
  // can still read from an earlier keyframe: for a stream with B-frames, FFmpeg moves the target
  // 3/23 s earlier unless the container seeks by presentation time, as Matroska and MPEG-TS do not.
  // The producer discards what a copy reads before its first segment as preroll. A copy from a
  // later segment that encodes its audio reads from one period earlier, so that its audio encoder
  // receives the samples of its lead before the first segment's start, which an AC-3, E-AC-3 or
  // Opus encoder needs.
  private static Duration inputSeekPosition(TranscodeRequest request) {
    var position = request.seekPosition().orElseGet(() -> inputSeekStart(request));
    if (!copiesVideoBesideEncodedAudioFromALaterSegment(request)) {
      return position;
    }

    var earlier = position.minusSeconds(request.targetSegmentDuration());
    if (earlier.isNegative()) {
      return Duration.ZERO;
    }

    return earlier;
  }

  private static boolean copiesVideoBesideEncodedAudioFromALaterSegment(TranscodeRequest request) {
    return request.transcodeDecision().transcodeMode() == TranscodeMode.AUDIO_TRANSCODE
        && request.startSequenceNumber() > 0;
  }

  // FFmpeg reads microseconds. Rounding up keeps the target at or after the server's position.
  private static String seekArgument(Duration position) {
    return BigDecimal.valueOf(position.getSeconds())
        .add(BigDecimal.valueOf(position.getNano(), 9))
        .setScale(6, RoundingMode.CEILING)
        .stripTrailingZeros()
        .toPlainString();
  }

  // An attempt that encodes video from a later segment always carries the seek position that the
  // engine's read check keeps or finds. Any other attempt without
  // the server's keyframe position seeks to its first segment's start. An exact start rounds down
  // to nanoseconds, which the seek rounds up to microseconds.
  private static Duration inputSeekStart(TranscodeRequest request) {
    return request
        .segmentIntervals()
        .startTimeOf(request.startSequenceNumber())
        .truncatedToNanoseconds();
  }

  // Where an attempt that encodes video from a later segment starts encoding video: its first
  // segment's start, as it decodes from its seek up to there. An attempt that holds the last frame
  // starts at its seek instead, where the demuxer delivers a picture. tpad repeats the last
  // picture only after the demuxer reaches the end of the whole source, so a start after that
  // picture would hold back every encoded frame until the demuxer had read all of the audio. The
  // producer discards what that attempt encodes before its first segment as preroll. Empty for any
  // other attempt.
  private static Optional<Duration> encodingStart(TranscodeRequest request) {
    if (holdsLastFrame(request)) {
      return firstSegmentStartOfAnEncode(request)
          .map(_ -> inputSeekPosition(request))
          .filter(Duration::isPositive);
    }

    return firstSegmentStartOfAnEncode(request);
  }

  private static Optional<Duration> firstSegmentStartOfAnEncode(TranscodeRequest request) {
    if (!encodesVideo(request)) {
      return Optional.empty();
    }

    return firstSegmentStartOfALaterAttempt(request);
  }

  // Where an attempt from a later segment, which encodes its audio whether it encodes or copies
  // its video, opens that audio: its first segment's start. Empty for an attempt from segment 0.
  private static Optional<Duration> firstSegmentStartOfALaterAttempt(TranscodeRequest request) {
    if (request.startSequenceNumber() == 0) {
      return Optional.empty();
    }

    return Optional.of(
        request
            .segmentIntervals()
            .startTimeOf(request.startSequenceNumber())
            .truncatedToNanoseconds());
  }

  private static boolean encodesVideo(TranscodeRequest request) {
    return request.transcodeDecision().transcodeMode().encodesVideo();
  }

  private void addStreamSelection(List<String> cmd, TranscodeDecision decision) {
    addStreamSelection(cmd, decision, EncoderInput.SOURCE.sourceInputIndex());
  }

  // The video from the first input and the audio from this one.
  private void addStreamSelection(List<String> cmd, TranscodeDecision decision, int audioInput) {
    var sourceVideo = "0:" + decision.videoDecision().streamIndex();
    cmd.addAll(List.of("-map", encodedVideoMap(decision, sourceVideo)));
    var audio = decision.audioDecision();
    addAudioStreamSelection(cmd, audio, audioInput);
    addRenditionStreamSelection(cmd, decision, audioInput);
    var namesItsAudio = namesAudioStream(audio) || !decision.renditions().isEmpty();
    if (decision.subtitleDecision().mode() == SubtitleMode.EXCLUDE && !namesItsAudio) {
      cmd.addAll(List.of("-map", "-0:s"));
    }
  }

  // The renditions' streams in ascending stream index, which is then the order of the output's
  // sound tracks. Each map is optional and the exclusions undo the map of a stream that is no audio
  // stream, as for a stream that a job names for its variant: the output then lacks a sound track,
  // and the producer refuses it as the job's error.
  private static void addRenditionStreamSelection(
      List<String> cmd, TranscodeDecision decision, int input) {
    var renditions = decision.renditions();
    if (renditions.isEmpty()) {
      return;
    }

    for (var rendition : renditions) {
      cmd.addAll(List.of("-map", audioMap(rendition.decision(), input)));
    }

    addNamedAudioStreamExclusions(cmd, renditions.getFirst().decision(), input);
  }

  // The streams that the attempt's own command reads: the video, and the variant's audio or every
  // rendition's.
  private static void addChosenSourceStreams(
      List<String> cmd, TranscodeDecision decision, int input) {
    cmd.addAll(List.of("-map", input + ":" + decision.videoDecision().streamIndex()));
    addAudioStreamSelection(cmd, decision.audioDecision(), input);
    addRenditionStreamSelection(cmd, decision, input);
  }

  // A negative map undoes the maps before it that it matches, so a named subtitle, data,
  // attachment or cover art stream maps nothing and the producer refuses the output without a
  // sound track, where FFmpeg would fail writing it. The chosen video stream is never cover art.
  private static void addAudioStreamSelection(List<String> cmd, AudioDecision audio, int input) {
    if (audio.mode() == AudioMode.NONE) {
      return;
    }

    cmd.addAll(List.of("-map", audioMap(audio, input)));
    addNamedAudioStreamExclusions(cmd, audio, input);
  }

  private static void addNamedAudioStreamExclusions(
      List<String> cmd, AudioDecision audio, int input) {
    if (!namesAudioStream(audio)) {
      return;
    }

    var exclusion = "-" + input + ":";
    cmd.addAll(
        List.of(
            "-map",
            exclusion + "s",
            "-map",
            exclusion + "d",
            "-map",
            exclusion + "t",
            "-map",
            exclusion + "disp:attached_pic"));
  }

  private static boolean namesAudioStream(AudioDecision audio) {
    return audio.mode() != AudioMode.NONE && audio.streamIndex().isPresent();
  }

  // A stream that the job names maps nothing when the source has no stream there, so that the
  // producer refuses the output that lacks its sound track as the job's error, where FFmpeg would
  // fail to start. Without a name, FFmpeg fails as before when the source has no audio stream.
  private static String audioMap(AudioDecision audio, int input) {
    var map = input + ":" + audio.sourceStreamSpecifier();
    if (audio.streamIndex().isPresent()) {
      return map + "?";
    }

    return map;
  }

  private static void addCommonFlags(List<String> cmd) {
    addTimestampFlags(cmd);
    cmd.add(START_AT_ZERO);
    addMuxingFlags(cmd);
  }

  private static void addTimestampFlags(List<String> cmd) {
    cmd.addAll(
        List.of(
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            COPY_TIMESTAMPS,
            "-avoid_negative_ts",
            "disabled"));
  }

  private static void addMuxingFlags(List<String> cmd) {
    cmd.addAll(
        List.of(
            "-max_muxing_queue_size",
            "128",
            "-max_interleave_delta",
            MAX_INTERLEAVE_DELTA_MICROSECONDS));
  }

  private void addCodecArgs(List<String> cmd, TranscodeJob job, EncoderInput input) {
    var decision = job.request().transcodeDecision();

    if (!decision.transcodeMode().encodesVideo()) {
      cmd.addAll(List.of("-c:v", "copy"));
      cmd.addAll(copiedVideoArgs(decision.videoDecision()));
      cmd.addAll(complianceArgs(decision));
      addAudioArgs(cmd, decision.audioDecision(), job.request());
      addRenditionArgs(cmd, job.request(), input);
      return;
    }

    cmd.addAll(List.of("-c:v", job.videoEncoder()));
    addPresetArgs(cmd, job);
    PlayableSampleEntry.ofEncoder(job.videoEncoder())
        .ifPresent(entry -> cmd.addAll(tagArgs(entry)));
    cmd.addAll(forcedCodecProfileArgs(job));
    cmd.addAll(hdrColourArgs(job));
    addScaleAndBitrateArgs(cmd, job, input);
    cmd.addAll(complianceArgs(decision));
    addAudioArgs(cmd, encodedAudio(decision.audioDecision(), input), job.request());
    addRenditionArgs(cmd, job.request(), input);
    if (readsAudioFromItsOwnInput(job.request(), input)) {
      addOneFilterGraphOfBothInputs(cmd, decision);
    }
  }

  // FFmpeg's opus encoder is experimental, so the encode of the copy names libopus.
  private static AudioDecision encodedAudio(AudioDecision audio, EncoderInput input) {
    if (input == EncoderInput.SOURCE
        || audio.mode() != AudioMode.TRANSCODE
        || !"opus".equals(audio.codec())) {
      return audio;
    }

    return AudioDecision.builder()
        .mode(audio.mode())
        .streamIndex(audio.streamIndex())
        .codec(LIBOPUS)
        .channels(audio.channels())
        .bitrate(audio.bitrate())
        .channelLayout(audio.channelLayout())
        .outputSampleRate(audio.outputSampleRate())
        .padsWithSilenceToAdvertisedEnd(audio.padsWithSilenceToAdvertisedEnd())
        .build();
  }

  // The FFmpeg that decodes the source discards, through the source's own markings, such as an
  // MP4 edit list, the frames before zero. The stream copy keeps them, so the encode of the copy
  // of an attempt from zero trims its video at zero: after -start_at_zero, nothing else lies
  // before zero. An attempt that holds the last frame trims after the hold.
  private static boolean trimsTheCopyAtZero(TranscodeRequest request, EncoderInput input) {
    return input == EncoderInput.COPY_OF_THE_SOURCE && encodingStart(request).isEmpty();
  }

  // A copy of H.264 or HEVC gets the codec family's playable sample entry.
  private static List<String> copiedVideoArgs(VideoDecision decision) {
    if (decision instanceof VideoDecision.Copy copy) {
      return PlayableSampleEntry.ofCopy(copy)
          .map(entry -> sampleEntryArgs(copy, entry))
          .orElse(List.of());
    }

    return List.of();
  }

  // The mp4 muxer writes a Dolby Vision configuration record only at unofficial compliance or
  // laxer, so a copy that strips Dolby Vision names no compliance; no encode writes a record. The
  // muxer writes a TrueHD track only at experimental compliance, which is laxer still: the producer
  // then drops the record that the muxer writes for a copy that strips Dolby Vision. -f_strict sets
  // the muxer's compliance alone. -strict would also reach the encoders, and FFmpeg's FLAC encoder
  // writes 32 bits at experimental compliance where it otherwise writes 24, so a rendition's
  // encode would depend on the tracks beside it.
  private static List<String> complianceArgs(TranscodeDecision decision) {
    if (writesATrueHdRendition(decision) || copiesTrueHdIntoTheVariant(decision)) {
      return List.of("-f_strict", "experimental");
    }

    if (decision.transcodeMode().encodesVideo()
        || decision.videoDecision().lists(BitstreamRewrite.STRIP_DOLBY_VISION)) {
      return List.of();
    }

    return List.of("-strict", "unofficial");
  }

  private static boolean writesATrueHdRendition(TranscodeDecision decision) {
    return decision.renditions().stream()
        .anyMatch(rendition -> TRUEHD.equals(rendition.decision().codec()));
  }

  private static boolean copiesTrueHdIntoTheVariant(TranscodeDecision decision) {
    var audio = decision.audioDecision();
    return audio.mode() == AudioMode.COPY && TRUEHD.equals(audio.codec());
  }

  // A copy that keeps every packet's bytes passes the source's samples and decoder configuration
  // record to the mp4 muxer unchanged. Any other copy turns its samples into Annex B first.
  private static List<String> sampleEntryArgs(VideoDecision.Copy copy, PlayableSampleEntry entry) {
    if (copy.keepsPacketBytes()) {
      return tagArgs(entry);
    }

    var args = new ArrayList<>(List.of("-bsf:v", entry.annexBFilter()));
    args.addAll(tagArgs(entry));
    return List.copyOf(args);
  }

  private static List<String> tagArgs(PlayableSampleEntry entry) {
    return List.of("-tag:v", entry.tag());
  }

  // A hardware encoder takes a preset only once it has a column in the preset scale (ADR 0044).
  private static void addPresetArgs(List<String> cmd, TranscodeJob job) {
    var traits = traitsOf(job);
    if (traits.takesPresetName()) {
      cmd.addAll(List.of(PRESET_OPTION, job.request().encoderPreset().scaleName()));
      return;
    }

    if (traits.takesNvencPreset()) {
      cmd.addAll(List.of(PRESET_OPTION, job.request().encoderPreset().nvencPreset()));
      return;
    }

    if (traits.takesSvtAv1PresetNumber()) {
      cmd.addAll(
          List.of(PRESET_OPTION, String.valueOf(job.request().encoderPreset().svtAv1Preset())));
    }
  }

  private void addAudioArgs(List<String> cmd, AudioDecision audio, TranscodeRequest request) {
    cmd.addAll(audioArgs(new OutputAudio(audio, request.sourceAudio()), request));
  }

  // FFmpeg applies an audio option that names no stream to every audio stream of the output, so
  // each rendition's options name its own stream: the output's audio stream at the rendition's
  // position. Every rendition's track declares und, the undetermined language, whatever tag the
  // source stream carries.
  private static void addRenditionArgs(
      List<String> cmd, TranscodeRequest request, EncoderInput input) {
    var renditions = request.transcodeDecision().renditions();
    var origin = gridOrigin(request.transcodeDecision());
    for (var position = 0; position < renditions.size(); position++) {
      var rendition = renditions.get(position);
      var audio =
          new OutputAudio(
              encodedAudio(rendition.decision(), input),
              rendition.sourceAudio(),
              Optional.of(gridOf(rendition, origin)));
      cmd.addAll(namingAudioStream(position, audioArgs(audio, request)));
      cmd.addAll(List.of("-metadata:s:a:" + position, "language=und"));
    }
  }

  // The audio frame grids of a job's renditions count from the default track's first kept sample
  // (ADR 0043). A default track for which the worker read no first sample, as for a stream without
  // a timed packet, gives the grids no origin. They then count from media time zero, so that every
  // attempt of every variant still counts the same grid.
  private static StreamTime gridOrigin(TranscodeDecision decision) {
    return decision
        .audioRenditions()
        .flatMap(
            renditions ->
                renditions.renditions().stream()
                    .filter(
                        rendition ->
                            rendition.streamIndex() == renditions.defaultTrackStreamIndex())
                    .findFirst()
                    .flatMap(FfmpegCommandBuilder::firstKeptSample))
        .orElse(MEDIA_TIME_ZERO);
  }

  // Every attempt drops each copied packet that starts before zero (#503). The first sample that
  // every attempt keeps of a copy from before zero is therefore the start of the copy's first
  // packet at or after zero. The worker reads a copied Opus track's first packets, a copied E-AC-3
  // default track's sample rate, and the first frames of any other copied default track. An encode
  // keeps its first sample, and so does a copy whose packets, sample rate or frames give no such
  // start.
  private static Optional<StreamTime> firstKeptSample(AudioRendition rendition) {
    var first = rendition.firstSample();
    if (rendition.encodes() || first.filter(sample -> sample.ticks() < 0).isEmpty()) {
      return first;
    }

    var firstPacket = first.orElseThrow();
    return rendition
        .sourceAudio()
        .flatMap(source -> firstPacketAtOrAfterZero(source, firstPacket))
        .or(() -> first);
  }

  private static Optional<StreamTime> firstPacketAtOrAfterZero(
      SourceAudio source, StreamTime firstPacket) {
    if (!source.firstPackets().isEmpty()) {
      return CopiedOpusPackets.firstAtOrAfterZero(firstPacket, source.firstPackets());
    }

    return CopiedFrames.of(source).map(frames -> frames.firstAtOrAfterZero(firstPacket));
  }

  // A track for which the worker read no first sample starts at the grid's origin: an attempt from
  // the start then encodes from there, and writes silence up to the track's first decoded sample.
  private static AudioFrameGrid gridOf(AudioRendition rendition, StreamTime origin) {
    return AudioFrameGrid.of(origin, rendition.firstSample().orElse(origin));
  }

  private static List<String> namingAudioStream(int position, List<String> args) {
    var named = new ArrayList<String>();
    for (var index = 0; index < args.size(); index += 2) {
      var option = args.get(index);
      var perStream =
          Optional.ofNullable(PER_STREAM_AUDIO_OPTIONS.get(option))
              .orElseThrow(
                  () -> new IllegalStateException("No per-stream form of the option " + option));
      named.add(perStream + position);
      named.add(args.get(index + 1));
    }

    return List.copyOf(named);
  }

  // The options of one audio stream, as pairs of an option and its value, in the form that
  // applies to every audio stream of the output.
  private static List<String> audioArgs(OutputAudio output, TranscodeRequest request) {
    var audio = output.decision();
    if (audio.mode() == AudioMode.NONE) {
      return List.of();
    }

    if (audio.mode() == AudioMode.COPY) {
      return copiedAudioArgs(audio.codec(), copiedAudioStart(request));
    }

    var namedLayout = encodeInNamedLayout(output);
    if (namedLayout.isPresent()) {
      var options = namedLayout.orElseThrow();
      var timed =
          timingFilter(output, request, framesOf(options))
              .map(options::withTrailingFilter)
              .orElse(options);
      return ontoTheTracksFrames(output)
          .map(timed::withLeadingFilter)
          .orElse(timed)
          .outputOptions();
    }

    var frameSize = flacFrameSizeOnAGrid(output);
    var frames = framesOf(audio.codec(), frameSize);
    var args = new ArrayList<String>();
    chained(ontoTheTracksFrames(output), audioFilter(output, request, frames))
        .ifPresent(filter -> args.addAll(List.of("-af", filter)));
    args.addAll(List.of("-c:a", audio.codec()));
    args.addAll(List.of("-ac", String.valueOf(audio.channels())));
    args.addAll(List.of("-b:a", audio.bitrate() / 1000 + "k"));
    frameSize.ifPresent(size -> args.addAll(List.of(FRAME_SIZE, String.valueOf(size))));
    return List.copyOf(args);
  }

  // ADR 0043: a rendition's FLAC frames hold its sample rate divided by 20, rounded down. An encode
  // to a channel count keeps the track's rate, which a rendition that encodes FLAC carries
  // (AudioRendition). In a job without renditions, FLAC's encoder keeps its own frames.
  private static OptionalInt flacFrameSizeOnAGrid(OutputAudio output) {
    if (output.grid().isEmpty() || !FLAC.equals(output.decision().codec())) {
      return OptionalInt.empty();
    }

    var rate = output.source().orElseThrow().sampleRate().orElseThrow();
    return OptionalInt.of(AudioEncodeOptions.flacFrameSamples(rate));
  }

  // Every attempt places the decoded frames. In the attempt from the start too, FFmpeg's decoder
  // can move a frame when the track's first packet holds a rounded time. The filter runs first, on
  // the decoded frames at the source's sample rate.
  private static Optional<String> ontoTheTracksFrames(OutputAudio output) {
    return output.source().flatMap(FramePlacement::of).map(FramePlacement::filter);
  }

  private static Optional<String> chained(Optional<String> first, Optional<String> then) {
    if (first.isEmpty()) {
      return then;
    }

    return Optional.of(first.orElseThrow() + then.map(filter -> "," + filter).orElse(""));
  }

  // A job that names its output layout encodes in it (ADR 0050); any other keeps -ac.
  private static Optional<AudioEncodeOptions> encodeInNamedLayout(OutputAudio output) {
    var audio = output.decision();
    if (audio.mode() != AudioMode.TRANSCODE || audio.channelLayout().isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(AudioEncodeOptions.of(audio, output.source().orElseThrow()));
  }

  // The padding, the frame-aligned shift and the filters that start the input on a grid read the
  // sample rate that the encoder takes, so the conversion to the encoder's input runs before them.
  private static Optional<String> audioFilter(
      OutputAudio output, TranscodeRequest request, Optional<AudioFrames> frames) {
    var audio = output.decision();
    var timing = timingFilter(output, request, frames);
    var shifts =
        firstSegmentStartOfALaterAttempt(request)
            .flatMap(_ -> frameAlignedShift(frames, request))
            .isPresent();
    var startsOnAGrid = output.grid().isPresent() && frames.isPresent();
    if (!audio.padsWithSilenceToAdvertisedEnd() && !shifts && !startsOnAGrid) {
      return timing;
    }

    return timing.map(filter -> encoderInputConversion(audio) + filter);
  }

  // apad appends digital silence after the last decoded sample and changes no sample before it.
  // When the attempt reads no source sample, FFmpeg sets the filters up with the stream's own
  // sample rate and layout, as for a decoded one, and apad's silence carries no timestamps, so
  // asetpts starts it at the attempt's start. atrim drops the silence before the start and ends
  // the padding. An attempt from a later segment trims its encoded audio itself, as its seek no
  // longer does. The padding ends after the shift back, on the attempt's own times. In a named
  // layout's encode these filters follow its own: its resampler and limiter meet
  // the end of the source instead of silence, its dither never reaches the silence, and no
  // conversion replaces its layout with FFmpeg's default for the channel count.
  private static Optional<String> timingFilter(
      OutputAudio output, TranscodeRequest request, Optional<AudioFrames> frames) {
    if (output.grid().isPresent() && frames.isPresent()) {
      return Optional.of(gridFilter(output, request, frames.orElseThrow()));
    }

    var audio = output.decision();
    var trimStart = audioTrimStart(frames, request);
    var shift =
        firstSegmentStartOfALaterAttempt(request).flatMap(_ -> frameAlignedShift(frames, request));
    var start =
        shift
            .map(_ -> alignedTrimSeconds(request))
            .orElseGet(() -> seekArgument(trimStart.orElseGet(() -> inputSeekPosition(request))));
    var shiftForward = shift.map(samples -> "asetpts='PTS+" + samples + "',").orElse("");
    var shiftBack = shift.map(samples -> ",asetpts='PTS-" + samples + "'").orElse("");
    if (audio.padsWithSilenceToAdvertisedEnd()) {
      var end =
          seekArgument(
              request.advertisedEnd().orElseThrow().plus(PADDED_AUDIO_RUN_PAST_ADVERTISED_END));
      var endTrim = shift.map(_ -> shiftBack + ",atrim=end=" + end).orElse(":end=" + end);
      return Optional.of(
          shiftForward
              + "apad,asetpts='if(isnan(PTS),"
              + start
              + "/TB+N/SR/TB,PTS)',atrim=start="
              + start
              + endTrim);
    }

    return trimStart.map(_ -> shiftForward + "atrim=start=" + start + shiftBack);
  }

  // An encoder's frames lie on its rendition's audio frame grid (ADR 0043) when its input starts
  // at a sample that the grid allows and runs on without a break. The first asetpts moves that
  // sample to time zero, where libswresample starts its output: it writes the silence before a
  // track that starts later, as an attempt from the start reads it, and drops the samples before
  // zero, which an attempt from a later segment decodes so that the encoder's first frames match.
  // It changes no sample, as the rate and the format stay. The second asetpts moves the times
  // back. FFmpeg's adelay cannot write that silence: a filter that holds back the first frame, as
  // the downmix's limiter does, makes adelay stamp its silence before it knows any time. A padded
  // rendition's silence follows the track's last sample and ends past the advertised end, on the
  // attempt's own times; silence that follows no sample carries no time, and starts at zero.
  private static String gridFilter(
      OutputAudio output, TranscodeRequest request, AudioFrames frames) {
    var start =
        "round((" + encoderInputStart(output.grid().orElseThrow(), frames, request) + ")/SR/TB)";
    var toZero = "asetpts='PTS-" + start + "',";
    var back = ",asetpts='PTS+" + start + "'";
    if (!output.decision().padsWithSilenceToAdvertisedEnd()) {
      return toZero + PADDED_OR_TRIMMED_TO_ZERO + back;
    }

    var end =
        seekArgument(
            request.advertisedEnd().orElseThrow().plus(PADDED_AUDIO_RUN_PAST_ADVERTISED_END));
    return toZero
        + "apad,asetpts='if(isnan(PTS),N/SR/TB,PTS)',"
        + PADDED_OR_TRIMMED_TO_ZERO
        + back
        + ",atrim=end="
        + end;
  }

  // The sample at which an encoder's input starts, as an expression of SR. The encoder starts its
  // first frame without priming the lead after its input's start, so its frames lie on the grid
  // when the input starts the lead before a grid point. An attempt from the start takes the last
  // such sample at or before the track's first sample: the default track's encode then starts its
  // lead before the track. An attempt from a later segment takes the one whole frames before the
  // first grid point at or after its first segment's start, as far back as its audio reaches.
  private static String encoderInputStart(
      AudioFrameGrid grid, AudioFrames frames, TranscodeRequest request) {
    if (firstSegmentStartOfALaterAttempt(request).isEmpty()) {
      var pastTheGridPoint = grid.trackStart() + "-" + grid.origin() + "+(" + frames.lead() + ")";
      return grid.trackStart() + "-" + remainderOfAFrame(pastTheGridPoint, frames);
    }

    var segmentStart = firstSampleOfTheFirstSegment(request);
    return segmentStart
        + "+"
        + remainderOfAFrame(grid.origin() + "-" + segmentStart, frames)
        + "-("
        + frames.lead()
        + ")-"
        + wholeFramesWithin(seekArgument(audioReach(request)), frames)
        + "*("
        + frames.samples()
        + ")";
  }

  // FFmpeg's mod rounds its quotient down, so the remainder of a negative count is not negative.
  private static String remainderOfAFrame(String samples, AudioFrames frames) {
    return "mod(" + samples + ",(" + frames.samples() + "))";
  }

  // The first sample at or after the first segment's exact start.
  private static String firstSampleOfTheFirstSegment(TranscodeRequest request) {
    var start = exactFirstSegmentStart(request);
    if (start.remainder() == 0) {
      return start.seconds() + "*SR";
    }

    return "("
        + start.seconds()
        + "*SR+ceil("
        + start.remainder()
        + "*SR/"
        + start.denominator()
        + "))";
  }

  // Where an attempt from a later segment trims its encoded audio: at the first segment's start,
  // between the shifts that align the encoder's frames on it, or, for an encoder whose frames the
  // worker does not know, where the audio's reach back from that start ends.
  private static Optional<Duration> audioTrimStart(
      Optional<AudioFrames> frames, TranscodeRequest request) {
    var firstSegmentStart = firstSegmentStartOfALaterAttempt(request);
    if (frames.isPresent()) {
      return firstSegmentStart;
    }

    return firstSegmentStart.map(start -> start.minus(audioReach(request)));
  }

  // The encoder's first frame without priming starts on the first segment's start when its input
  // starts the frame's lead, plus whole frames, before that start. The trim between the two shifts
  // cuts the input there, at a time that depends on the sample rate the encoder takes, and so
  // follows the conversion to that rate. Each shift is a whole number of ticks, so that the two
  // cancel. The whole frames reach back to where the demuxer has delivered audio: a second after
  // the keyframe seek position, and no more than one segment period. The lead and the whole frames
  // together fit in that reach, so an exact seek that discards the audio before its target leaves
  // the encoder its lead. Every frame from the first segment's start on then starts where the
  // attempt that encodes from the start writes one, give or take less than a frame, and with no
  // gap. The expressions are quoted, as a FLAC frame's holds commas. Empty for an encoder whose
  // frames the worker does not know.
  private static Optional<String> frameAlignedShift(
      Optional<AudioFrames> frames, TranscodeRequest request) {
    var seconds = seekArgument(audioReach(request));
    var toTheTrim = samplesFromTheStartToTheTrim(request);
    return frames.map(
        encoderFrames ->
            "round(("
                + encoderFrames.lead()
                + "+"
                + wholeFramesWithin(seconds, encoderFrames)
                + "*("
                + encoderFrames.samples()
                + ")"
                + toTheTrim
                + ")/SR/TB)");
  }

  // An encoder without a lead keeps the expression that the recordings pin.
  private static String wholeFramesWithin(String seconds, AudioFrames frames) {
    if (frames.lead().equals("0")) {
      return "floor(" + seconds + "*SR/(" + frames.samples() + "))";
    }

    return "max(0,floor((" + seconds + "*SR-(" + frames.lead() + "))/(" + frames.samples() + ")))";
  }

  // atrim rounds a start in seconds to the nearest sample, which for an exact start between two
  // samples can fall before it, and the encoder's first frame would then join the segment before.
  // So the trim cuts at the first whole second at or after the first segment's start, and the shift
  // grows by the samples from the start's first sample up to that second, as an expression of SR:
  // the encoder's first frame without priming then starts on the first sample at or after the
  // start, at any sample rate. Each operand is a whole number below 2^53, so the expression keeps
  // them exact.
  private static String alignedTrimSeconds(TranscodeRequest request) {
    var start = exactFirstSegmentStart(request);
    if (start.remainder() == 0) {
      return String.valueOf(start.seconds());
    }

    return String.valueOf(start.seconds() + 1);
  }

  private static String samplesFromTheStartToTheTrim(TranscodeRequest request) {
    var start = exactFirstSegmentStart(request);
    if (start.remainder() == 0) {
      return "";
    }

    return "+SR-ceil(" + start.remainder() + "*SR/" + start.denominator() + ")";
  }

  private static MediaTime.WholeSeconds exactFirstSegmentStart(TranscodeRequest request) {
    return request.segmentIntervals().startTimeOf(request.startSequenceNumber()).wholeSeconds();
  }

  private static Optional<AudioFrames> framesOf(String encoder) {
    return Optional.ofNullable(AUDIO_ENCODER_FRAMES.get(encoder));
  }

  // A named layout's encode runs libopus for Opus, and FLAC frames of the size its options set.
  private static Optional<AudioFrames> framesOf(AudioEncodeOptions options) {
    return framesOf(options.encoder(), options.frameSize());
  }

  // The encoder's frames, of the size that the encode's options set when they set one.
  private static Optional<AudioFrames> framesOf(String encoder, OptionalInt frameSize) {
    var frames = framesOf(encoder);
    if (frameSize.isEmpty()) {
      return frames;
    }

    return frames.map(
        encoderFrames ->
            new AudioFrames(String.valueOf(frameSize.getAsInt()), encoderFrames.lead()));
  }

  // How far before the first segment's start an encoded replacement attempt's audio starts: at
  // most one segment period, so that the audio the producer discards before the first picture
  // stays small however far back the server's keyframe lies. An attempt that holds the last frame
  // encodes its video from its seek, and its audio reaches back as far, so that the mp4 muxer holds
  // back no pictures until the audio's first packet.
  private static Duration audioReach(TranscodeRequest request) {
    var firstSegmentStart = firstSegmentStartOfALaterAttempt(request).orElseThrow();
    var reach = firstSegmentStart.minus(inputSeekPosition(request));
    if (request.seekPosition().isPresent()) {
      reach = reach.minus(AUDIO_AFTER_THE_KEYFRAME);
    }

    if (reach.isNegative()) {
      return Duration.ZERO;
    }

    var period = Duration.ofSeconds(request.targetSegmentDuration());
    if (reach.compareTo(period) > 0 && !holdsLastFrame(request)) {
      return period;
    }

    return reach;
  }

  // Empty for an encoder not listed: FFmpeg then converts the padded audio before the encoder.
  private static String encoderInputConversion(AudioDecision audio) {
    return Optional.ofNullable(AUDIO_ENCODER_INPUTS.get(audio.codec()))
        .map(input -> input.conversionFor(audio.channels()) + ",")
        .orElse("");
  }

  // An encoder that takes any sample rate keeps the source's, and a channel count that the table
  // leaves out keeps FFmpeg's own choice of layout.
  private record AudioEncoderInput(
      String sampleFormats, Optional<String> sampleRates, Map<Integer, String> channelLayouts) {

    static AudioEncoderInput of(
        String sampleFormats, String sampleRates, Map<Integer, String> channelLayouts) {
      return new AudioEncoderInput(sampleFormats, Optional.of(sampleRates), channelLayouts);
    }

    String conversionFor(int channels) {
      return "aformat="
          + formatsAndRates()
          + layoutOf(channels).map(layout -> ":channel_layouts=" + layout).orElse("");
    }

    String formatsAndRates() {
      return "sample_fmts="
          + sampleFormats
          + sampleRates.map(rates -> ":sample_rates=" + rates).orElse("");
    }

    Optional<String> layoutOf(int channels) {
      return Optional.ofNullable(channelLayouts.get(channels));
    }
  }

  // FFmpeg expressions of the sample rate SR.
  private record AudioFrames(String samples, String lead) {}

  // One audio stream of the output: how the job copies or encodes it, what the worker read of
  // its source stream, and the audio frame grid of a rendition whose grid the worker knows.
  private record OutputAudio(
      AudioDecision decision, Optional<SourceAudio> source, Optional<AudioFrameGrid> grid) {

    OutputAudio(AudioDecision decision, Optional<SourceAudio> source) {
      this(decision, source, Optional.empty());
    }
  }

  // A rendition's audio frame grid (ADR 0043): its origin, the default track's first sample, and
  // the first sample of the rendition's own track, each in samples as an expression of SR.
  private record AudioFrameGrid(String origin, String trackStart) {

    static AudioFrameGrid of(StreamTime origin, StreamTime trackStart) {
      return new AudioFrameGrid(samplesOf(origin), samplesOf(trackStart));
    }

    private static String samplesOf(StreamTime time) {
      return "round("
          + Math.multiplyExact(time.ticks(), time.timeBaseNumerator())
          + "*SR/"
          + time.timeBaseDenominator()
          + ")";
    }
  }

  // A placement holds the frames that the worker read of a track whose ticks last longer than a
  // sample, as Matroska's milliseconds do at 48 kHz. FFmpeg's decoder gives a frame its packet's
  // rounded time when that time lies more than about a tick and a half off the time that the
  // decoder counts on from the earlier frames. The decoder also gives the first frame that a seek
  // reads its packet's rounded time.
  private record FramePlacement(TrackFrames frames, int sampleRate) {

    // Vorbis's encoder switches between short and long blocks as the signal changes. The frames
    // after the worker's read can then hold another length than the frames that the worker read.
    static Optional<FramePlacement> of(SourceAudio source) {
      if (source.frames().isEmpty()
          || source.sampleRate().isEmpty()
          || VORBIS.equals(source.codec())) {
        return Optional.empty();
      }

      var placement =
          new FramePlacement(source.frames().orElseThrow(), source.sampleRate().getAsInt());
      return Optional.of(placement).filter(FramePlacement::placeable);
    }

    // A track whose ticks last no longer than a sample holds each frame's time exactly. A frame no
    // longer than two bounds can lie within the bound of two of the track's frame boundaries.
    private boolean placeable() {
      var start = frames.firstFrameStart();
      var samplesTimesDenominator =
          Math.multiplyExact(start.timeBaseNumerator(), (long) sampleRate);
      var denominator = start.timeBaseDenominator();
      var twoBounds = Math.multiplyExact(2, Math.addExact(samplesTimesDenominator, denominator));
      return samplesTimesDenominator > denominator
          && twoBounds < Math.multiplyExact(frames.frameSamples(), denominator);
    }

    // Moves each decoded frame by the distance from its boundary to the nearest of the track's
    // frame boundaries, which start at the end of the track's first frame and follow one another
    // the frames' step apart. The boundary of the first decoded frame is its end, which a seek's
    // trim leaves in place. The boundary of each later frame is its start. A frame whose distance
    // exceeds the bound, a tick and a sample, keeps its decoded time. FFmpeg computes a boundary
    // from the frame's time in seconds. That arithmetic can miss a whole sample by a rounding
    // error, so the filter rounds the distance to a whole sample before the comparison.
    String filter() {
      var start = frames.firstFrameStart();
      var firstFrameEnd =
          "(" + AudioFrameGrid.samplesOf(start) + "+" + frames.firstFrameSamples() + ")";
      var boundary = "PTS*TB*SR+if(eq(N,0),NB_SAMPLES,0)";
      var step = frames.frameSamples();
      var distance =
          firstFrameEnd
              + "+round(("
              + boundary
              + "-"
              + firstFrameEnd
              + ")/"
              + step
              + ")*"
              + step
              + "-("
              + boundary
              + ")";
      var bound = start.timeBaseNumerator() + "*SR/" + start.timeBaseDenominator() + "+1";
      return "asetpts='PTS+if(lte(abs(st(1,round("
          + distance
          + "))),"
          + bound
          + "),round(ld(1)/SR/TB),0)'";
    }
  }

  private static List<String> copiedAudioArgs(String codec, Optional<Duration> start) {
    var args = new ArrayList<>(List.of("-c:a", "copy"));
    var filters = new ArrayList<String>();
    // The noise filter drops each packet whose expression is not zero. It sees the packets on the
    // attempt's timeline, after -start_at_zero, where -copypriorss would compare them with the seek
    // less the source's start time. Register 0 counts the keyframe packets at or after the start,
    // so the copy starts at a keyframe packet, as FFmpeg's own copy does: a TrueHD copy builds its
    // dmlp box from its first packet, which must be a major sync. Every packet of the other copied
    // codecs is a keyframe. The filter runs first, so that the AAC filter takes its configuration
    // from the first packet kept.
    start.ifPresent(
        position ->
            filters.add(
                "noise=drop='eq(st(0,ld(0)+gte(pts*tb," + seekArgument(position) + ")*key),0)'"));
    // delay_moov stops the mp4 muxer from inserting this filter itself, and a copy of the ADTS
    // AAC that MPEG-TS sources carry fails without it. Raw AAC passes through unchanged.
    if (AAC.equals(codec)) {
      filters.add("aac_adtstoasc");
    }

    if (!filters.isEmpty()) {
      args.addAll(List.of("-bsf:a", String.join(",", filters)));
    }

    // The mp4 muxer writes a copied stream's bitrate into the initialization segment's esds and
    // btrt boxes: whatever the demuxer has measured when the output starts. Seeking an MPEG-TS
    // source runs FFmpeg's audio parser over the frames the seek reads, so that average differs
    // with the attempt's start. Zero declares the bitrate unknown, so that every job attempt of a
    // variant writes the same initialization segment.
    args.addAll(List.of("-b:a", "0"));
    return List.copyOf(args);
  }

  private void addScaleAndBitrateArgs(List<String> cmd, TranscodeJob job, EncoderInput input) {
    var request = job.request();
    // The deinterlacer runs first, so that no filter mixes the two fields of a frame. The held
    // picture is the last one the filters before the hold produce from the source. Only the
    // overlay of a burned-in subtitle follows the hold, so that each repeated picture, of a hold
    // or of a gap in the source, shows the line of its own time.
    var videoFilter =
        deinterlaceFilter(job)
            + trimBeforeTheScale(request, input)
            + scaleAndFormat(job)
            + ","
            + frameGridFilter(request)
            + heldFrameFilter(request)
            + trimAfterTheFrameGrid(request, input).map(trim -> ",trim=" + trim).orElse("")
            + subtitleOnTheFrameGrid(job, input);
    cmd.addAll(videoFilterArguments(job, input, videoFilter));
    var bitrate = String.valueOf(request.bitrate());
    // SVT-AV1 supports a bitrate cap only in CRF mode. Its default CRF is 35. FFmpeg keeps only
    // the last -svtav1-params of an output, so the HDR settings join the cap's value.
    if (traitsOf(job).capsBitrateOnlyInCrfMode()) {
      var parameters = new ArrayList<>(List.of("mbr-overshoot-pct=0"));
      parameters.addAll(forcedSvtAv1Parameters(job));
      cmd.addAll(
          List.of(
              "-crf", "35", "-maxrate", bitrate, "-svtav1-params", String.join(":", parameters)));
      return;
    }

    cmd.addAll(
        List.of(
            "-b:v", bitrate,
            "-maxrate", bitrate,
            "-bufsize", String.valueOf(request.bitrate() * 2)));
  }

  // The filters of an encode that burns in a subtitle read two inputs, which only a filter graph
  // that names its inputs and its output can. The graph of a held encode's two inputs names them
  // itself (addOneFilterGraphOfBothInputs).
  private static List<String> videoFilterArguments(
      TranscodeJob job, EncoderInput input, String filters) {
    var decision = job.request().transcodeDecision();
    if (burnedInSubtitleOf(decision).isEmpty() || readsAudioFromItsOwnInput(job.request(), input)) {
      return List.of("-vf", filters);
    }

    return List.of(
        FILTER_COMPLEX, "[" + decodedVideo(decision, input) + "]" + filters + BURNED_VIDEO_LABEL);
  }

  // The filters that scale the picture to the variant's height and turn it into the format and
  // range that the encoder takes.
  private static String scaleAndFormat(TranscodeJob job) {
    if (reshapesDolbyVisionOnTheGpu(job)) {
      return gpuDolbyVisionReshapeFilters(
          job.videoEncoder(),
          job.request().transcodeDecision().videoDecision(),
          job.request().height());
    }

    // Every variant takes the job's picture format: an encoder otherwise keeps a 10-bit or 4:4:4
    // source's format, and few hardware decoders accept 10-bit H.264. An SDR variant that no
    // filter tone-maps is converted to BT.709. A PQ or HLG variant keeps the source's transfer and
    // is converted to limited-range BT.2020, which the filters then declare on every frame.
    var colorConversion =
        switch (pictureConversion(job)) {
          case CONVERT_TO_BT709 ->
              assumedSourceMatrixOption(job)
                  + ":out_color_matrix=bt709:out_range=tv:out_primaries=bt709:out_transfer=bt709";
          case KEEP_THE_SOURCES_RANGE ->
              ":out_color_matrix=bt2020nc:out_range=tv:out_primaries=bt2020:out_transfer="
                  + hdrTransferOf(job).orElseThrow().ffmpegName();
          case TONE_MAP_TO_SDR, RESHAPE_DOLBY_VISION_TO_PQ -> "";
        };
    return noMatrixFilter(job)
        + "scale=-2:"
        + job.request().height()
        + colorConversion
        + ","
        + formatBeforeTheFrameGrid(job);
  }

  // The overlay of a burned-in subtitle draws on the planar picture in the output's range, after
  // any tone mapping or reshape, so that the subtitle's colours are converted once, to that range,
  // and no later filter changes them. The encoder's own format then follows the overlay
  // (subtitleOnTheFrameGrid).
  private static String formatBeforeTheFrameGrid(TranscodeJob job) {
    var decision = job.request().transcodeDecision();
    if (burnedInSubtitleOf(decision).isPresent()) {
      return planarPicture(decision.videoDecision());
    }

    return videoFormat(job);
  }

  private static String subtitleOnTheFrameGrid(TranscodeJob job, EncoderInput input) {
    var request = job.request();
    var burnedIn = burnedInSubtitleOf(request.transcodeDecision());
    if (burnedIn.isEmpty()) {
      return "";
    }

    var encoder = job.videoEncoder();
    var decision = request.transcodeDecision().videoDecision();
    var overlay =
        SubtitleOverlay.builder()
            .subtitleInput(subtitleInput(request, input) + ":" + burnedIn.get().streamIndex())
            .frameRate(request.outputFrameRate().orElseThrow())
            .tenBit(outputPictureFormat(decision).bitDepth() > 8)
            .hdrTransfer(hdrTransferOf(decision))
            .build();
    return ","
        + overlay.filters()
        + encoderFormatAfterThePlanarOne(encoder, decision)
        + hdrColourParameters(encoder, decision);
  }

  // The filters that turn a scaled picture into the planar format of the output's range.
  private static String planarPicture(VideoDecision decision) {
    return switch (pictureConversion(decision)) {
      case TONE_MAP_TO_SDR -> toneMapToSdrFilters(decision);
      case RESHAPE_DOLBY_VISION_TO_PQ -> DOLBY_VISION_TO_PQ_RESHAPE_FILTERS;
      case KEEP_THE_SOURCES_RANGE, CONVERT_TO_BT709 -> FORMAT_FILTER + planarFormat(decision);
    };
  }

  // fps places each picture on the output's frame grid by its presentation time alone, and -r
  // then keeps that grid. FFmpeg's constant-rate conversion behind -r also reads each frame's
  // duration: an MP4 written by a B-frame encoder can give the picture after a gap between pictures
  // the gap's duration, and that conversion then repeated the picture for the gap's length and
  // dropped the source's pictures behind it. At the end of its input fps passes on the picture it
  // holds: rounding there drops the last picture when its slot on the grid is where the input
  // ends, as for a picture whose duration the source does not give.
  private static String frameGridFilter(TranscodeRequest request) {
    return "fps=" + request.outputFrameRate().orElseThrow().ffmpegArgument() + ":eof_action=pass";
  }

  // fps counts presentation times in frames, so the trim starts and ends on that grid: at the
  // first frame at or after the encoding start, as the forced keyframe does at a segment's start,
  // and at the first frame at or after the advertised end, after tpad has repeated the last picture
  // up to it. A time in seconds would round to the nearest frame instead. The trim follows the
  // hold, so that an attempt that starts after the video's last frame still has that frame to
  // repeat.
  private static Optional<String> trimAfterTheFrameGrid(
      TranscodeRequest request, EncoderInput input) {
    var frameRate = request.outputFrameRate().orElseThrow();
    var options = new ArrayList<String>();
    encodingStart(request)
        .ifPresent(start -> options.add("start_pts=" + frameRate.framesStartingBefore(start)));
    if (holdsLastFrame(request) && trimsTheCopyAtZero(request, input)) {
      options.add("start=0");
    }

    if (holdsLastFrame(request)) {
      options.add(
          "end_pts=" + frameRate.framesStartingBefore(request.advertisedEnd().orElseThrow()));
    }

    if (options.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(String.join(":", options));
  }

  private static String trimBeforeTheScale(TranscodeRequest request, EncoderInput input) {
    if (!trimsTheCopyAtZero(request, input) || holdsLastFrame(request)) {
      return "";
    }

    return "trim=start=0,";
  }

  // tpad repeats the last picture at the output frame rate.
  private static String heldFrameFilter(TranscodeRequest request) {
    if (!holdsLastFrame(request)) {
      return "";
    }

    return ",tpad=stop=-1:stop_mode=clone";
  }

  private static boolean holdsLastFrame(TranscodeRequest request) {
    return request.transcodeDecision().videoDecision() instanceof VideoDecision.Encode encode
        && encode.holdsLastFrameToAdvertisedEnd();
  }

  private static String deinterlaceFilter(TranscodeJob job) {
    return switch (job.request().transcodeDecision().videoDecision()) {
      case VideoDecision.Copy _ -> "";
      case VideoDecision.Encode encode ->
          encode.deinterlace().map(deinterlace -> deinterlace.filter() + ",").orElse("");
    };
  }

  private static String videoFormat(TranscodeJob job) {
    return videoFormat(job.videoEncoder(), job.request().transcodeDecision().videoDecision());
  }

  /**
   * The filters that turn a scaled picture into the format and range that the encoder takes for the
   * decision's output, as a job's command passes them. The worker's own test encode of each encode
   * feature runs them.
   */
  static String videoFormat(String encoder, VideoDecision decision) {
    return switch (pictureConversion(decision)) {
      case TONE_MAP_TO_SDR -> toneMapToSdrFilters(decision);
      case RESHAPE_DOLBY_VISION_TO_PQ ->
          DOLBY_VISION_TO_PQ_RESHAPE_FILTERS
              + encoderFormatAfterThePlanarOne(encoder, decision)
              + hdrColourParameters(encoder, decision);
      case KEEP_THE_SOURCES_RANGE ->
          FORMAT_FILTER
              + encoderPixelFormat(encoder, decision)
              + hdrColourParameters(encoder, decision);
      case CONVERT_TO_BT709 -> FORMAT_FILTER + encoderPixelFormat(encoder, decision);
    };
  }

  private static String toneMapToSdrFilters(VideoDecision decision) {
    return "tonemapx=tonemap=mobius:peak=100:desat=0:t=bt709:m=bt709:p=bt709:r=tv:format="
        + planarFormat(decision)
        + ",sidedata=mode=delete:type=AMBIENT_VIEWING_ENVIRONMENT";
  }

  /**
   * The filters that scale CUDA frames of Dolby Vision without a compatible base to the height and
   * reshape them with each frame's RPU into the encoder's 10-bit BT.2020 PQ format on the GPU, as a
   * job's command passes them. The worker's own test encode of the GPU reshape runs them.
   */
  static String gpuDolbyVisionReshapeFilters(String encoder, VideoDecision decision, int height) {
    return "scale_cuda=-2:"
        + height
        + ","
        + GPU_DOLBY_VISION_TO_PQ_RESHAPE_FILTER
        + encoderPixelFormat(encoder, decision)
        + hdrColourParameters(encoder, decision);
  }

  private static String hdrColourParameters(String encoder, VideoDecision decision) {
    return hdrTransferOf(decision)
        .map(transfer -> "," + frameColourFilter(transfer) + staticHdrMetadataDeletion(encoder))
        .orElse("");
  }

  // NVENC writes the mastering display and content light level of each keyframe's frame into the
  // samples, and takes no values from the command. A source's values can differ from the job's,
  // which the producer writes into the initialization segment, so the frames reach NVENC without
  // them.
  private static String staticHdrMetadataDeletion(String encoder) {
    if (!traitsOf(encoder).writesStaticHdrMetadataOfFrames()) {
      return "";
    }

    return ",sidedata=mode=delete:type=MASTERING_DISPLAY_METADATA"
        + ",sidedata=mode=delete:type=CONTENT_LIGHT_LEVEL";
  }

  /**
   * The filter that describes every frame with the transfer's BT.2020 colour description. The
   * encoder and the mp4 muxer take the colour description from the frames, so the filters describe
   * every frame as the job's output whatever the source's own tags say: without it, FFmpeg writes
   * no colr box for an untagged source.
   */
  private static String frameColourFilter(HdrTransfer transfer) {
    return "setparams=color_primaries=bt2020:color_trc="
        + transfer.ffmpegName()
        + ":colorspace=bt2020nc:range=tv";
  }

  /**
   * The encoder and the arguments with which it forces the encode's codec profile, colour
   * description and HDR10 static metadata, as a job's command passes them. The worker's own test
   * encode of each encode feature runs them.
   */
  static List<String> encoderArguments(String encoder, VideoDecision.Encode encode) {
    var forcing = traitsOf(encoder).codecProfileForcing();
    var arguments = new ArrayList<>(List.of("-c:v", encoder));
    arguments.addAll(forcing.argumentsFor(encode));
    arguments.addAll(hdrColourArgs(HdrTransfer.of(encode.outputDynamicRange())));
    var x265 = forcing.x265ParametersFor(encode);
    if (!x265.isEmpty()) {
      arguments.addAll(List.of("-x265-params", String.join(":", x265)));
    }

    var svtAv1 =
        forcing == CodecProfileForcing.LIBSVTAV1
            ? HdrEncoderParameters.svtAv1(encode)
            : List.<String>of();
    if (!svtAv1.isEmpty()) {
      arguments.addAll(List.of("-svtav1-params", String.join(":", svtAv1)));
    }

    return List.copyOf(arguments);
  }

  private static String planarFormat(VideoDecision decision) {
    if (outputPictureFormat(decision).bitDepth() > 8) {
      return PLANAR_TEN_BIT_PIXEL_FORMAT;
    }

    return DEFAULT_EIGHT_BIT_PIXEL_FORMAT;
  }

  private static String encoderFormatAfterThePlanarOne(String encoder, VideoDecision decision) {
    var format = encoderPixelFormat(encoder, decision);
    if (format.equals(planarFormat(decision))) {
      return "";
    }

    return "," + FORMAT_FILTER + format;
  }

  private static String encoderPixelFormat(String encoder, VideoDecision decision) {
    if (outputPictureFormat(decision).bitDepth() > 8) {
      return traitsOf(encoder).tenBitPixelFormat();
    }

    return traitsOf(encoder).eightBitPixelFormat();
  }

  private static PictureFormat outputPictureFormat(VideoDecision decision) {
    return switch (decision) {
      case VideoDecision.Copy _ -> PictureFormat.EIGHT_BIT_420;
      case VideoDecision.Encode encode -> encode.outputPictureFormat();
    };
  }

  // How the encode's filters turn the source's picture into the output's range.
  private enum PictureConversion {
    // An SDR or untagged source to SDR output.
    CONVERT_TO_BT709,
    // A PQ, HLG or Dolby Vision source to SDR output.
    TONE_MAP_TO_SDR,
    // Dolby Vision without a compatible base, profile 5 or 10.0, to PQ output with its RPUs.
    RESHAPE_DOLBY_VISION_TO_PQ,
    // A PQ or HLG source to output of the same range.
    KEEP_THE_SOURCES_RANGE
  }

  private static PictureConversion pictureConversion(TranscodeJob job) {
    return pictureConversion(job.request().transcodeDecision().videoDecision());
  }

  private static PictureConversion pictureConversion(VideoDecision decision) {
    if (!(decision instanceof VideoDecision.Encode encode)) {
      return PictureConversion.CONVERT_TO_BT709;
    }

    var source = encode.sourceDynamicRange().compatibleBase();
    return switch (encode.outputDynamicRange().compatibleBase()) {
      case PQ, HLG ->
          source == VideoDynamicRange.CompatibleBase.NONE
              ? PictureConversion.RESHAPE_DOLBY_VISION_TO_PQ
              : PictureConversion.KEEP_THE_SOURCES_RANGE;
      case SDR, NONE, UNSPECIFIED ->
          switch (source) {
            case PQ, HLG, NONE -> PictureConversion.TONE_MAP_TO_SDR;
            case SDR, UNSPECIFIED -> PictureConversion.CONVERT_TO_BT709;
          };
    };
  }

  // The colour description of a PQ or HLG output, which the mp4 muxer writes into the colr box
  // and the encoder into the bitstream; an SDR output takes BT.709 from the scale filter.
  private static List<String> hdrColourArgs(TranscodeJob job) {
    return hdrColourArgs(hdrTransferOf(job));
  }

  private static List<String> hdrColourArgs(Optional<HdrTransfer> hdrTransfer) {
    return hdrTransfer
        .map(
            transfer ->
                List.of(
                    "-color_primaries",
                    "bt2020",
                    "-color_trc",
                    transfer.ffmpegName(),
                    "-colorspace",
                    "bt2020nc",
                    "-color_range",
                    "tv"))
        .orElse(List.of());
  }

  // swscale reads a frame that names no matrix as BT.601 at every picture size. The option makes
  // it read every frame of the source with the matrix that the job assumes (ADR 0013).
  private static String assumedSourceMatrixOption(TranscodeJob job) {
    if (!(job.request().transcodeDecision().videoDecision()
        instanceof VideoDecision.Encode encode)) {
      return "";
    }

    return encode
        .assumedSourceMatrix()
        .map(matrix -> ":in_color_matrix=" + matrix.scaleFilterName())
        .orElse("");
  }

  // A picture of a source without a compatible base shows correctly only through its RPU (ADR
  // 0013), whatever matrix the stream names. The scale filter refuses a frame whose matrix
  // swscale cannot read, such as the IPT-C2 matrix that x265 4.3 writes for profile 5, even though
  // these encodes ask it to convert no colour. setparams therefore makes every frame of such a
  // source name no matrix, as the usual profile 5 stream does. It changes no sample.
  private static String noMatrixFilter(TranscodeJob job) {
    if (!(job.request().transcodeDecision().videoDecision() instanceof VideoDecision.Encode encode)
        || encode.sourceDynamicRange().compatibleBase() != VideoDynamicRange.CompatibleBase.NONE) {
      return "";
    }

    return "setparams=colorspace=unknown,";
  }

  private static Optional<HdrTransfer> hdrTransferOf(TranscodeJob job) {
    return hdrTransferOf(job.request().transcodeDecision().videoDecision());
  }

  private static Optional<HdrTransfer> hdrTransferOf(VideoDecision decision) {
    if (!(decision instanceof VideoDecision.Encode encode)) {
      return Optional.empty();
    }

    return HdrTransfer.of(encode.outputDynamicRange());
  }

  private static List<String> forcedSvtAv1Parameters(TranscodeJob job) {
    return switch (job.request().transcodeDecision().videoDecision()) {
      case VideoDecision.Copy _ -> List.of();
      case VideoDecision.Encode encode -> HdrEncoderParameters.svtAv1(encode);
    };
  }

  // The rate the frame-count GOP is computed from. The fps filter already emits frames at this
  // rate, -r without -fps_mode keeps them, and -copyts keeps a seek's first timestamp.
  private static void addFrameRateArgs(List<String> cmd, TranscodeRequest request) {
    cmd.addAll(List.of("-r:v:0", request.outputFrameRate().orElseThrow().ffmpegArgument()));
  }

  private void addKeyframeArgs(List<String> cmd, TranscodeJob job) {
    var request = job.request();
    var forcedKeyframes = forcedKeyframes(request, request.startSequenceNumber());
    var gopSize = String.valueOf(gopFrameCount(job));

    cmd.addAll(List.of("-forced-idr", "1"));
    addForcedKeyframeArgs(cmd, job, forcedKeyframes);
    cmd.addAll(List.of("-g:v:0", gopSize));

    if (traitsOf(job).fixedGop()) {
      cmd.addAll(List.of("-keyint_min:v:0", gopSize));
    }

    cmd.addAll(traitsOf(job).frameTypeOptions());
  }

  private static int gopFrameCount(TranscodeJob job) {
    var request = job.request();
    var frameRate = request.outputFrameRate().orElseThrow();
    // One frame past the forced keyframes' gap, so the GOP never fires while forcing works, and a
    // keyframe it places for a dropped forced one still lands inside that interval. Past the end of
    // a list cut short, that GOP alone would drift past a segment interval and skip it. The list
    // from the variant's first segment decides, whatever the attempt's start: libx265 writes the
    // GOP into the initialization segment, which every attempt of a variant shares.
    if (isKeyframeVerified(job.videoEncoder())
        && forcedKeyframes(request, 0).reachesLastBoundary()) {
      return Math.addExact(frameRate.framesCovering(request.targetSegmentDuration()), 1);
    }

    // Rounded down, never up: an encoder that ignores the forced keyframe then still places a
    // keyframe inside every segment interval, often two, and never skips a segment. Exact starts
    // can lie closer than a period, down to 2 s apart, so their shortest interval decides.
    return frameRate.wholeFramesIn(request.segmentIntervals().shortestInterval());
  }

  private void addForcedKeyframeArgs(
      List<String> cmd, TranscodeJob job, ForcedKeyframes forcedKeyframes) {
    cmd.addAll(List.of("-force_key_frames:0", forcedKeyframes.times()));

    if (traitsOf(job).disablesSceneCutsByThreshold()) {
      cmd.addAll(List.of("-sc_threshold:v:0", "0"));
    }

    addX265Parameters(cmd, job);
  }

  // libx265 reads its settings from one -x265-params value, and FFmpeg keeps only the last
  // -x265-params of an output, so the closed-GOP settings and the forced level and tier join one
  // value.
  private static void addX265Parameters(List<String> cmd, TranscodeJob job) {
    var parameters = new ArrayList<String>();
    if (traitsOf(job).closesGopsByX265Parameters()) {
      parameters.add(CLOSED_GOP_X265_PARAMETERS);
    }

    parameters.addAll(forcedX265Parameters(job));
    if (parameters.isEmpty()) {
      return;
    }

    cmd.addAll(List.of("-x265-params", String.join(":", parameters)));
  }

  // FFmpeg's list mode compares each frame's own timestamp with these absolute media times, so
  // every attempt forces the same frame at a segment start it shares with another attempt; an
  // expression would measure from the attempt's first frame instead. An attempt's list starts at
  // its first segment, because FFmpeg consumes at most one time per frame, and ends at the last
  // advertised segment's start or the longest argument, past which the GOP places keyframes. A
  // merged segment's later slots get no forced keyframe; the GOP's keyframes there stay inside it.
  private static ForcedKeyframes forcedKeyframes(TranscodeRequest request, long firstSegment) {
    var intervals = request.segmentIntervals();
    var frameRate = request.outputFrameRate().orElseThrow();
    var times =
        new StringBuilder()
            .append(forcedKeyframeTime(intervals.startTimeOf(firstSegment), frameRate));
    for (var segment = firstSegment + 1; segment < request.mediaSegmentCount(); segment++) {
      var next = "," + forcedKeyframeTime(intervals.startTimeOf(segment), frameRate);
      if (times.length() + next.length() > LONGEST_ARGUMENT_BYTES) {
        return new ForcedKeyframes(times.toString(), false);
      }

      times.append(next);
    }

    return new ForcedKeyframes(times.toString(), true);
  }

  // FFmpeg reads each time in whole microseconds and forces the first frame that presents at or
  // after it, so a start in whole microseconds names itself. Any other start names the first output
  // frame at or after it, rounded down to a microsecond: rounding the start up could pass that
  // frame
  // when it lies on the start or less than a microsecond after it, and no earlier frame lies within
  // a microsecond of it.
  private static String forcedKeyframeTime(MediaTime start, OutputFrameRate frameRate) {
    var microseconds =
        start
            .wholeMicroseconds()
            .orElseGet(() -> frameRate.firstFrameAtOrAfterInMicroseconds(start));
    return BigDecimal.valueOf(microseconds, 6).stripTrailingZeros().toPlainString();
  }

  static boolean isKeyframeVerified(String encoder) {
    return traitsOf(encoder).keyframeVerified();
  }

  private static List<String> forcedCodecProfileArgs(TranscodeJob job) {
    return switch (job.request().transcodeDecision().videoDecision()) {
      case VideoDecision.Copy _ -> List.of();
      case VideoDecision.Encode encode -> traitsOf(job).codecProfileForcing().argumentsFor(encode);
    };
  }

  private static List<String> forcedX265Parameters(TranscodeJob job) {
    return switch (job.request().transcodeDecision().videoDecision()) {
      case VideoDecision.Copy _ -> List.of();
      case VideoDecision.Encode encode ->
          traitsOf(job).codecProfileForcing().x265ParametersFor(encode);
    };
  }

  /** The B-frame and lookahead options that every encode with the encoder passes. */
  static List<String> frameTypeOptions(String encoder) {
    return traitsOf(encoder).frameTypeOptions();
  }

  /**
   * The encode features that the worker runs its own test encode of with the encoder, and lists
   * once the encoder passes. A hardware encoder joins for a feature only once its recordings show
   * the keyframes that ADR 0037 asks of a keyframe-verified encoder in that output.
   */
  static Set<EncodeFeature> testedEncodeFeatures(String encoder) {
    return traitsOf(encoder).testedEncodeFeatures();
  }

  /**
   * Whether the worker runs its own test encode of the Dolby Vision reshape on the GPU with the
   * encoder, whose recordings show the keyframes that ADR 0037 asks for in that output.
   */
  static boolean testsGpuDolbyVisionReshape(String encoder) {
    return traitsOf(encoder).testsGpuDolbyVisionReshape();
  }

  /** Whether the command forces the job's codec profile, tier and level on the encoder. */
  static boolean forcesCodecProfile(String encoder) {
    return traitsOf(encoder).codecProfileForcing() != CodecProfileForcing.NONE;
  }

  private static EncoderTraits traitsOf(TranscodeJob job) {
    return traitsOf(job.videoEncoder());
  }

  private static EncoderTraits traitsOf(String encoder) {
    return ENCODER_TRAITS.getOrDefault(encoder, UNLISTED_ENCODER);
  }

  private void addFragmentedMp4Output(List<String> cmd) {
    cmd.addAll(
        List.of(
            "-f",
            "mp4",
            "-movflags",
            String.join("+", MP4_MOVFLAGS),
            "-frag_duration",
            String.valueOf(TimeUnit.MICROSECONDS.convert(fragmentationTarget)),
            STANDARD_OUTPUT));
  }

  @Builder(toBuilder = true)
  private record EncoderTraits(
      boolean keyframeVerified,
      boolean takesPresetName,
      boolean takesSvtAv1PresetNumber,
      boolean takesNvencPreset,
      boolean fixedGop,
      boolean disablesSceneCutsByThreshold,
      boolean closesGopsByX265Parameters,
      boolean capsBitrateOnlyInCrfMode,
      boolean writesStaticHdrMetadataOfFrames,
      boolean testsGpuDolbyVisionReshape,
      @NonNull String eightBitPixelFormat,
      @NonNull String tenBitPixelFormat,
      @NonNull List<String> frameTypeOptions,
      @NonNull Set<EncodeFeature> testedEncodeFeatures,
      @NonNull CodecProfileForcing codecProfileForcing) {}

  private static EncoderTraits.EncoderTraitsBuilder traits() {
    return EncoderTraits.builder()
        .eightBitPixelFormat(DEFAULT_EIGHT_BIT_PIXEL_FORMAT)
        .tenBitPixelFormat(PLANAR_TEN_BIT_PIXEL_FORMAT)
        .frameTypeOptions(List.of())
        .testedEncodeFeatures(Set.of())
        .codecProfileForcing(CodecProfileForcing.NONE);
  }

  // How an encoder takes the codec profile, tier and level that the job forces. The other hardware
  // encoders force nothing until each passes the forced-value check (worker #14 and #57); the
  // producer's output check fails an attempt whose output differs from the job, so until then the
  // worker runs the software encoder instead.
  private enum CodecProfileForcing {
    NONE,
    LIBX264,
    // libx265 ignores FFmpeg's -level, and writes the High tier unless told otherwise.
    LIBX265,
    // SVT-AV1 writes the Main tier and the only profile that 8-bit 4:2:0 allows.
    LIBSVTAV1,
    NVENC;

    List<String> argumentsFor(VideoDecision.Encode encode) {
      var level = String.valueOf(encode.level());
      return switch (this) {
        case NONE -> List.of();
        case LIBX264 ->
            List.of(PROFILE_OPTION, profileName(encode.codecProfile()), LEVEL_OPTION, level);
        case LIBX265 -> List.of(PROFILE_OPTION, profileName(encode.codecProfile()));
        case LIBSVTAV1 -> List.of(LEVEL_OPTION, level);
        case NVENC -> nvencProfileLevelAndTier(encode);
      };
    }

    List<String> x265ParametersFor(VideoDecision.Encode encode) {
      return switch (this) {
        case LIBX265 -> {
          var parameters = new ArrayList<>(x265LevelAndTier(encode));
          parameters.addAll(HdrEncoderParameters.x265(encode));
          yield List.copyOf(parameters);
        }
        case NONE, LIBX264, LIBSVTAV1, NVENC -> List.of();
      };
    }

    // NVENC reads a number as the level's own code, which for HEVC is 30 times the level, so the
    // level goes by the name that both NVENC encoders accept, such as 4.1.
    private static List<String> nvencProfileLevelAndTier(VideoDecision.Encode encode) {
      var levelName = encode.level() / 10 + "." + encode.level() % 10;
      var arguments =
          new ArrayList<>(
              List.of(PROFILE_OPTION, profileName(encode.codecProfile()), LEVEL_OPTION, levelName));
      encode.tier().ifPresent(tier -> arguments.addAll(List.of("-tier:v", tierName(tier))));
      return List.copyOf(arguments);
    }

    private static String tierName(VideoCodecTier tier) {
      return switch (tier) {
        case MAIN -> "main";
        case HIGH -> "high";
      };
    }

    private static String profileName(VideoCodecProfile profile) {
      return switch (profile) {
        case H264_HIGH -> "high";
        case HEVC_MAIN, AV1_MAIN -> "main";
        case HEVC_MAIN_10 -> "main10";
      };
    }

    private static List<String> x265LevelAndTier(VideoDecision.Encode encode) {
      var parameters = new ArrayList<>(List.of("level-idc=" + encode.level()));
      encode
          .tier()
          .ifPresent(tier -> parameters.add("high-tier=" + (tier == VideoCodecTier.HIGH ? 1 : 0)));
      return List.copyOf(parameters);
    }
  }

  private record ForcedKeyframes(@NonNull String times, boolean reachesLastBoundary) {}

  // The inputs whose packets of the chosen source streams the framecrc output copies.
  private record SourceStreamInputs(int video, int audio) {}

  /**
   * What the encoding FFmpeg reads its video from: the source, or the copy of the source's video
   * that the worker passes on, beside the source, which it then reads as its second input.
   */
  private enum EncoderInput {
    SOURCE(0),
    COPY_OF_THE_SOURCE(1);

    private final int sourceInputIndex;

    EncoderInput(int sourceInputIndex) {
      this.sourceInputIndex = sourceInputIndex;
    }

    int sourceInputIndex() {
      return sourceInputIndex;
    }
  }
}
