package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.DetectedCapabilities.realCapabilities;
import static com.streamarr.transcode.fixtures.DetectedCapabilities.softwareCapabilities;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.copiedVideo;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.requestBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.sdrDynamicRange;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.start;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.AudioDecision;
import build.buf.gen.streamarr.transcode.v1.AudioMode;
import build.buf.gen.streamarr.transcode.v1.AudioRendition;
import build.buf.gen.streamarr.transcode.v1.AudioRenditions;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunk;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunkStream;
import build.buf.gen.streamarr.transcode.v1.CompatibleBase;
import build.buf.gen.streamarr.transcode.v1.Deinterlace;
import build.buf.gen.streamarr.transcode.v1.DeinterlaceOutput;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionAbsent;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionConfiguration;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionPresent;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionRpuPlacement;
import build.buf.gen.streamarr.transcode.v1.EncoderPreset;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.FieldOrder;
import build.buf.gen.streamarr.transcode.v1.FlacEncodeOutput;
import build.buf.gen.streamarr.transcode.v1.Fraction;
import build.buf.gen.streamarr.transcode.v1.JobAttemptCompleted;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailed;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.JobAttemptProgress;
import build.buf.gen.streamarr.transcode.v1.KeyframePacketScanReason;
import build.buf.gen.streamarr.transcode.v1.KeyframePositionSource;
import build.buf.gen.streamarr.transcode.v1.KeyframePositions;
import build.buf.gen.streamarr.transcode.v1.KeyframesUnavailable;
import build.buf.gen.streamarr.transcode.v1.KeyframesUnavailableReason;
import build.buf.gen.streamarr.transcode.v1.MasteringDisplayColorVolume;
import build.buf.gen.streamarr.transcode.v1.MatrixCoefficients;
import build.buf.gen.streamarr.transcode.v1.Presence;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptResult;
import build.buf.gen.streamarr.transcode.v1.ProbeFailure;
import build.buf.gen.streamarr.transcode.v1.ProbeKeyframes;
import build.buf.gen.streamarr.transcode.v1.ProbeMediaInfo;
import build.buf.gen.streamarr.transcode.v1.ProbeRequest;
import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import build.buf.gen.streamarr.transcode.v1.ReportProbeAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.ReportProbeAttemptResponse;
import build.buf.gen.streamarr.transcode.v1.SegmentUploadMetadata;
import build.buf.gen.streamarr.transcode.v1.SourceEndedEarly;
import build.buf.gen.streamarr.transcode.v1.SourceStreamEnd;
import build.buf.gen.streamarr.transcode.v1.SourceStreamWithoutSamples;
import build.buf.gen.streamarr.transcode.v1.StartVariantCommand;
import build.buf.gen.streamarr.transcode.v1.StreamMeasurementSource;
import build.buf.gen.streamarr.transcode.v1.SubtitleMode;
import build.buf.gen.streamarr.transcode.v1.TranscodeExecution;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentRequest;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentResponse;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.VideoCodecFamily;
import build.buf.gen.streamarr.transcode.v1.VideoCodecProfile;
import build.buf.gen.streamarr.transcode.v1.VideoCodecTier;
import build.buf.gen.streamarr.transcode.v1.VideoDecision;
import build.buf.gen.streamarr.transcode.v1.VideoDynamicRange;
import build.buf.gen.streamarr.transcode.v1.VideoMode;
import build.buf.gen.streamarr.transcode.v1.WorkerRegistration;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.engine.AnnexTwoMeter;
import com.streamarr.transcode.engine.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.ProcessBuilderLauncher;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.Speaker;
import com.streamarr.transcode.engine.SpeakerLayout;
import com.streamarr.transcode.engine.TranscodeCapabilityService;
import com.streamarr.transcode.fixtures.AudioInterval;
import com.streamarr.transcode.fixtures.Mp4Samples;
import com.streamarr.transcode.fixtures.TopLevelBoxes;
import com.streamarr.transcode.fixtures.TopLevelBoxes.Box;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.worker.support.BitrateScanChunks;
import com.streamarr.transcode.worker.support.FfprobePackets;
import com.streamarr.transcode.worker.support.FfprobePackets.Packet;
import com.streamarr.transcode.worker.support.ReceivedProbeReports;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.TeeingProcessLauncher;
import com.streamarr.transcode.worker.support.X264Options;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("SmokeTest")
@DisplayName("Worker Media Smoke Tests")
class WorkerMediaSmokeTest {

  // The fields of an Ogg page header, by their byte offsets, and the PreSkip of an OpusHead packet.
  private static final int OGG_GRANULE_POSITION = 6;
  private static final int OGG_CHECKSUM = 22;
  private static final int OGG_SEGMENT_COUNT = 26;
  private static final int OGG_SEGMENT_TABLE = 27;
  private static final int OPUS_HEAD_PRE_SKIP = 10;

  // The 10 s fixture at the default 6 s period: the server advertises segments 0 and 1.
  private static final int FIXTURE_SEGMENT_COUNT = 2;

  // Media time of the long source; at a 1 s period it spans segments 0 to 1002.
  private static final int LONG_SOURCE_SECONDS = 1003;

  // The seekable sources span segments 0 to 2 at the default 6 s period. A replacement attempt
  // for segment 2 seeks to 12 s when it copies the video and to 6 s when it encodes it, so it
  // starts past the source's first frame either way.
  private static final int SEEKABLE_SOURCE_SECONDS = 18;
  // The long-GOP MPEG-TS source's audio runs to 40 s, inside segment 6 of 6 s segments.
  private static final int LONG_FINAL_GOP_SEGMENT_COUNT = 7;
  private static final int SEEKABLE_SOURCE_SEGMENT_COUNT = 3;
  private static final int SLOT_SECONDS = 3;
  // The 3 s slots where the segments of the source with keyframes 10 s apart start.
  private static final List<Integer> TEN_SECOND_KEYFRAME_SEGMENT_STARTS = List.of(0, 3, 6, 10);
  // The server lists a plain grid's segment starts in whole seconds.
  private static final Fraction WHOLE_SECONDS =
      Fraction.newBuilder().setNumerator(1).setDenominator(1).build();
  private static final int REPLACEMENT_START_SEQUENCE_NUMBER = 2;
  // A FLAC encode codes the sample rate divided by 20 a frame (ADR 0043).
  private static final int FLAC_FRAME_SAMPLES_AT_48_KHZ = 2_400;
  // The sources' copied AAC default track holds a 48 kHz tone in packets of 1,024 samples.
  private static final int AAC_TRACK_RATE = 48_000;
  private static final int AAC_FRAME_SAMPLES = 1_024;
  // The seekable sources' 6 s period in their 48 kHz audio timescale.
  private static final long SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS = 6L * 48_000;

  // The 10-bit source spans segments 0 and 1 at the default 6 s period.
  private static final int TEN_BIT_SOURCE_SECONDS = 8;
  private static final int TEN_BIT_SOURCE_SEGMENT_COUNT = 2;

  // The scene-cut source spans segments 0 to 2 at the default 6 s period.
  private static final int SCENE_CUT_SOURCE_FRAME_RATE = 30;
  private static final int SCENE_CUT_SOURCE_SEGMENT_COUNT = 3;

  // HEVC NAL unit types (ITU-T H.265, table 7-1): pictures are types 0 to 31, and the random
  // access pictures that a decoder can start at (BLA, IDR and CRA) are types 16 to 23.
  private static final int HEVC_LAST_VIDEO_CODING_LAYER_TYPE = 31;
  private static final int HEVC_FIRST_RANDOM_ACCESS_TYPE = 16;
  private static final int HEVC_LAST_RANDOM_ACCESS_TYPE = 23;
  private static final int HEVC_IDR_W_RADL = 19;
  private static final int HEVC_IDR_N_LP = 20;
  private static final int HEVC_VPS = 32;
  private static final int HEVC_SPS = 33;
  private static final int HEVC_PPS = 34;
  private static final Set<Integer> HEVC_PARAMETER_SET_TYPES = Set.of(HEVC_VPS, HEVC_SPS, HEVC_PPS);
  private static final int HEVC_PREFIX_SEI = 39;
  private static final int HEVC_SUFFIX_SEI = 40;

  // SEI payload types (ITU-T H.265, 7.3.5).
  private static final int HEVC_MASTERING_DISPLAY_SEI = 137;
  private static final int HEVC_CONTENT_LIGHT_LEVEL_SEI = 144;

  // The hvcC record's fields before its count of NAL unit arrays (ISO/IEC 14496-15, 8.3.3.1.2).
  private static final int HVCC_FIELDS_BEFORE_ARRAYS = 22;

  // A common HDR10 grade: BT.2020 primaries, a D65 white point, and a 1,000 cd/m2 display.
  private static final MasteringDisplayColourVolume HDR10_MASTERING_DISPLAY =
      new MasteringDisplayColourVolume(
          List.of(8500, 39850, 6550, 2300, 35400, 14600), 15635, 16450, 10_000_000, 50);
  private static final ContentLightLevel HDR10_CONTENT_LIGHT_LEVEL =
      new ContentLightLevel(1000, 400);
  // libx265's 64x36 Main 10 at level 1.0 in the Main tier.
  private static final String HDR10_CODEC_STRING = "hvc1.2.4.L30.90";

  // The fixture's Constrained Baseline H.264 at level 1.3. Its 160x90 variant at 24 fps and 500
  // kb/s
  // needs H.264 level 1.3.
  private static final H264Source FIXTURE = new H264Source("avc1.42C00D", 13);

  // The seekable sources' libx264 encode of testsrc's RGB: High 4:4:4 Predictive at level 1.0. Its
  // 64x36 variant needs H.264 level 1.1.
  private static final H264Source SEEKABLE_SOURCE = new H264Source("avc1.F4000A", 11);

  // The numbered-picture source's libx264 encode: High at level 3.0. Its 320x180 variant at 24 fps
  // and 500 kb/s needs H.264 level 1.3.
  private static final H264Source NUMBERED_PICTURE_SOURCE = new H264Source("avc1.64001E", 13);
  private static final int NUMBERED_PICTURE_WIDTH = 320;
  private static final int NUMBERED_PICTURE_HEIGHT = 180;
  private static final int NUMBERED_PICTURE_RATE = 24;
  // Two pictures more than the 144 of two 3 s periods, so that segment 2 holds two pictures.
  private static final int NUMBERED_PICTURE_COUNT = 146;
  // A picture's number in binary: eight stripes across the picture's top 36 rows, the lowest bit
  // on the left, white for one.
  private static final int NUMBER_STRIPES = 8;
  private static final int NUMBER_STRIPE_HEIGHT = 36;

  // The levels that a 64x36 variant at 24 fps and up to 100 kb/s needs: H.264 1.1, because High
  // allows 80 kb/s at level 1.0, H.265 1.0 and AV1 2.0.
  private static final Map<String, Integer> TINY_VARIANT_LEVELS =
      Map.of("h264", 11, "hevc", 10, "av1", 20);

  // The source that names only its range, and its variant at its own height: H.264 level 3.1 holds
  // 1280x720 at 24 fps. Sixteen filter threads cut those 720 lines into slices of 45.
  private static final int RANGE_ONLY_WIDTH = 1280;
  private static final int RANGE_ONLY_HEIGHT = 720;
  private static final int RANGE_ONLY_VARIANT_LEVEL = 31;
  private static final int HOST_FILTER_THREADS = 16;

  // The sample-entry sources span segments 0 and 1 at a 1 s period, with a keyframe every second.
  private static final int SAMPLE_ENTRY_SOURCE_SECONDS = 2;
  private static final int SAMPLE_ENTRY_SOURCE_FRAME_RATE = 24;
  // The changing-PPS source's stretches: the first PPS, another, then the first again.
  private static final int CHANGING_PPS_STRETCHES = 3;
  private static final int CHANGING_PPS_PICTURES =
      CHANGING_PPS_STRETCHES * SAMPLE_ENTRY_SOURCE_SECONDS * SAMPLE_ENTRY_SOURCE_FRAME_RATE;

  // ffprobe prints each time rounded to the microsecond, so the difference of two printed times
  // can be one microsecond off. A picture that took another's time moves a whole frame.
  private static final Comparator<BigDecimal> WITHIN_PRINTED_ROUNDING =
      (left, right) -> {
        if (left.subtract(right).abs().compareTo(new BigDecimal("0.000001")) <= 0) {
          return 0;
        }

        return left.compareTo(right);
      };

  // Two encodes of one picture differ in mean luma by a level or two; the bright copy of a time
  // that the timestamps-starting-again sources repeat lies about 90 levels above the first.
  private static final Comparator<Integer> WITHIN_EIGHT_LUMA_LEVELS =
      (left, right) -> {
        if (Math.abs(left - right) <= 8) {
          return 0;
        }

        return Integer.compare(left, right);
      };

  private static final String DOLBY_VISION_FIXTURE = "dolby-vision-8.2-dvh1.mp4";
  // The fixture's 10-bit base layer: Main 10 at level 2.0 in the Main tier.
  private static final String DOLBY_VISION_BASE_LAYER_CODEC_STRING = "hvc1.2.4.L60.90";

  // The profile 5 sources span three 2 s segments, with a keyframe every second.
  private static final int PROFILE_5_PERIOD_SECONDS = 2;
  private static final int PROFILE_5_SEGMENT_COUNT = 3;
  private static final int LARGE_PICTURE_SOURCE_SECONDS = 24;
  private static final int LARGE_PICTURE_REPLACEMENT_START_SEQUENCE_NUMBER = 7;
  private static final int DISPLAY_SOURCE_HEIGHT = 180;
  private static final int ACCESS_UNIT_DELIMITER = 35;
  // An HEVC NAL unit of type 62, as a Dolby Vision RPU, whose payload FFmpeg cannot parse as one.
  private static final byte[] STAND_IN_RPU =
      HexFormat.of().parseHex("000000017C01" + "19".repeat(24) + "80");

  // 18 s of video at the default 6 s period.
  private static final int ONE_FRAME_PER_SECOND_SEGMENT_COUNT = 3;

  // 90 s of video at the default 6 s period.
  private static final int AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT = 15;

  // Segment 5 starts at 30 s, where an attempt that copies the video seeks: 20 s after the audio's
  // end.
  private static final int AFTER_THE_AUDIOS_END_SEQUENCE_NUMBER = 5;

  // Seven segments of 6 s end at 42 s, 48 s before the video's end, so the worker stops FFmpeg
  // once the video has passed the last segment.
  private static final int SEGMENTS_BEFORE_THE_STOP = 7;

  // FFmpeg exits with 255 once SIGTERM has ended it, and with 0 at the end of its input.
  private static final int EXIT_CODE_OF_FFMPEG_ENDED_BY_SIGTERM = 255;

  // 84 s of audio in 6 s segments; the 64 s of video end inside segment 10.
  private static final int VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT = 14;
  private static final int VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT = 10;
  // The video stream, 0, ends at 64 s and the audio stream, 1, at 84 s.
  private static final int VIDEO_ENDS_BEFORE_AUDIO_AUDIO_INDEX = 1;
  private static final List<SourceStreamEnd> VIDEO_ENDS_BEFORE_AUDIO_STREAM_ENDS =
      List.of(streamEnd(0, Duration.ofSeconds(64)), streamEnd(1, Duration.ofSeconds(84)));
  // The 90 s that the truncated source's index promises, in 6 s segments.
  private static final int TRUNCATED_SOURCE_INDEXED_SEGMENT_COUNT = 15;
  private static final Duration ONE_FRAME_AT_24_FPS = Duration.ofNanos(1_000_000_000L / 24 + 1);
  // The same 64 s of video beside 300 s and beside 1,764 s of audio, in 6 s segments.
  private static final int FIVE_MINUTE_AUDIO_SECONDS = 300;
  private static final int FIVE_MINUTE_AUDIO_SEGMENT_COUNT = 50;
  private static final Duration HALF_OF_THE_FIVE_MINUTE_AUDIO = Duration.ofSeconds(150);
  private static final int HALF_HOUR_AUDIO_SECONDS = 1764;
  private static final int HALF_HOUR_AUDIO_SEGMENT_COUNT = 294;
  // The seekable sources' 6 s period at their 24 fps.
  private static final int FRAMES_IN_A_PERIOD = 144;
  // 40 s with keyframes 20 s apart: segment 6, the last, holds the 4 s from 36 s.
  private static final int SPARSE_KEYFRAME_SOURCE_SECONDS = 40;
  private static final int SPARSE_KEYFRAME_SEGMENT_COUNT = 7;
  // The capture that starts inside a GOP holds about 57.6 s: segment 9, the last, starts at 54 s.
  private static final int CAPTURE_SEGMENT_COUNT = 10;
  // The longest frame among the audio codecs these tests encode: AC-3 and E-AC-3 code 1,536
  // samples a frame, AAC 1,024.
  private static final long LONGEST_AUDIO_FRAME_TICKS = 1536;

  // 10 s of 30 fps video and audio, advertised as three 6 s segments that end at 15.01 s.
  private static final int THIRTY_FPS_SOURCE_SEGMENT_COUNT = 3;
  private static final Duration INSIDE_THE_LAST_SEGMENT = Duration.ofMillis(15_010);

  // 18 s of video and 10 s of FLAC audio in three 6 s segments.
  private static final int FLAC_SOURCE_SEGMENT_COUNT = 3;
  private static final int COUNTED_AUDIO_SAMPLE_RATE = 48_000;
  // The counted source's audio ends at 10 s, inside segment 3 of the twenty 3 s segments that its
  // video fills.
  private static final int COUNTED_AUDIO_SAMPLES = 10 * COUNTED_AUDIO_SAMPLE_RATE;
  private static final int COUNTED_AUDIO_SEGMENT_COUNT = 20;
  private static final int COUNTED_AUDIO_ADVERTISED_END_SAMPLES =
      COUNTED_AUDIO_SEGMENT_COUNT * SLOT_SECONDS * COUNTED_AUDIO_SAMPLE_RATE;
  // The counted MPEG-TS and MPEG-PS sources' 11.5 s of video and 10 s of audio start 0.5 s apart
  // and end by 12 s, in four segments of 3 s.
  private static final int COUNTED_MPEG_SOURCE_SEGMENT_COUNT = 4;
  private static final int COUNTED_MPEG_SOURCE_VIDEO_MILLIS = 11_500;
  // The DVD PCM source's counted audio fills the counted MPEG sources' four segments of 3 s.
  private static final int DVD_PCM_SOURCE_SAMPLES =
      COUNTED_MPEG_SOURCE_SEGMENT_COUNT * SLOT_SECONDS * COUNTED_AUDIO_SAMPLE_RATE;
  // One tick of the 90 kHz clock of MPEG-TS and MPEG-PS timestamps, rounded up.
  private static final Duration MPEG_TICK = Duration.ofNanos(11_112);
  private static final int FLAC_SOURCE_SAMPLE_RATE = 48_000;
  // FFmpeg's FLAC encoder codes 4,608 samples a frame at 48 kHz, less than 0.1 s.
  private static final int FLAC_SAMPLES_PAST_THE_END_AT_MOST = 4_800;

  // The fragmentation target that a worker passes FFmpeg unless its settings name another.
  private static final Duration DEFAULT_FRAGMENTATION_TARGET = Duration.ofMillis(250);

  private static final Duration JOB_LIMIT = Duration.ofMinutes(5);
  // How long the server waits for an attempt's progress before it replaces the attempt's producer.
  private static final Duration SERVER_STALL_THRESHOLD = Duration.ofSeconds(10);
  // The stall timeout of an engine that reads the source with video long after its audio through
  // paced pipes: a sixth of the worker's own, so that the read after the audio's end outlasts it.
  private static final Duration PACED_STALL_TIMEOUT = Duration.ofSeconds(5);
  // How long FFmpeg may take to exit once the producer has asked it to terminate, after which the
  // producer destroys it and reports the failure.
  private static final Duration FFMPEG_GRACE_PERIOD = Duration.ofSeconds(5);
  // The source with video long after its audio: 51 s of video in seventeen 3 s segments.
  private static final int VIDEO_LONG_AFTER_AUDIO_SEGMENT_COUNT = 17;
  // About three times the byte rate of that source's video, which fills it after the audio's end.
  private static final int THRICE_THE_VIDEOS_BYTE_RATE = 280_000;
  // About three times the byte rate of the profile 5 source's video, which fills that source after
  // the audio's end.
  private static final int THRICE_THE_PROFILE_5_VIDEOS_BYTE_RATE = 200_000;
  // About three times the 256 kb/s of the audio that makes up nearly all of a source's bytes.
  private static final int THRICE_THE_SOURCES_BYTE_RATE = 96 * 1024;

  // The interlaced sources hold three 3 s segments of 29.97 fps frames, each weaving two fields.
  // An encoded replacement attempt for segment 2 seeks to segment 1, past the source's start.
  private static final int INTERLACED_SOURCE_SEGMENT_COUNT = 3;
  private static final int INTERLACED_SOURCE_FRAMES = 270;
  private static final int INTERLACED_REPLACEMENT_START = 2;
  // Each woven frame of an interlaced source shown twice, as an encode that does not deinterlace
  // writes it at the field rate. With the pinned FFmpeg, deinterlaced frames scored about 3 dB
  // higher against their own pictures than against these frames; frames left woven, or
  // deinterlaced with the other field first, scored about 1 dB lower.
  private static final String WOVEN_FRAMES_AT_THE_FIELD_RATE = "fps=60000/1001,";
  private static final Pattern IDET_MULTI_FRAME =
      Pattern.compile("Multi frame detection: TFF: *(\\d+) BFF: *(\\d+) Progressive: *(\\d+)");
  private static final Pattern PSNR_AVERAGE = Pattern.compile("average:([0-9.]+)");
  private static final String EMPTY_EDIT_SOURCE = "mp4-empty-edit.mp4";
  private static final String TRIMMED_START_SOURCE = "mp4-trimmed-start.mp4";
  private static final String MOV_SOURCE = "mov-bframes-editlist.mov";
  private static final String REORDERED_AVI_SOURCE = "avi-bframes.avi";
  private static final String FRACTIONAL_START_SOURCE = "mp4-fractional-start.mp4";
  private static final String NEGATIVE_OFFSETS_SOURCE = "mp4-negative-offsets.mp4";
  private static final String NEGATIVE_OFFSETS_EMPTY_EDIT_SOURCE =
      "mp4-negative-offsets-empty-edit.mp4";
  private static final String LATE_AUDIO_SOURCE = "mpegts-late-audio.ts";
  private static final int PERMITTED_KEEPALIVE_SECONDS = 10;
  private static final String MPEG2_TS_SOURCE = "mpeg2-ac3-mp2.ts";
  private static final String MPEG2_TS_INSIDE_GROUP_SOURCE = "mpeg2-ac3-mp2-inside-a-group.ts";
  private static final String SPARSE_CUES_SOURCE = "h264-aac-ac3-sparse-cues.mkv";
  private static final String MPEG4_AVI_SOURCE = "mpeg4-mp3.avi";
  private static final String AUDIO_COMPOSITION_OFFSETS_SOURCE = "audio-presentation-offsets.mp4";
  private static final String H264_AC3_SOURCE = "h264-ac3.mkv";
  private static final String MOVED_AUDIO_BLOCK_SOURCE = "h264-ac3-moved-audio-block.mkv";
  private static final String AUDIO_BLOCK_ONE_TICK_EARLY_SOURCE =
      "h264-ac3-audio-block-one-tick-early.mkv";
  private static final byte[] MATROSKA_SEGMENT_ID = {0x18, 0x53, (byte) 0x80, 0x67};
  private static final byte[] MATROSKA_CLUSTER_ID = {0x1F, 0x43, (byte) 0xB6, 0x75};
  private static final byte CLUSTER_TIMESTAMP_ID = (byte) 0xE7;
  private static final byte SIMPLE_BLOCK_ID = (byte) 0xA3;
  private static final byte TRACK_2 = (byte) 0x82;
  // anoisesrc draws a new seed on every run unless it is given one. The noise sets the size of
  // each AAC packet, and with it where a seek into an MPEG-TS fixture starts to read: with seed 0,
  // a seek to the stored keyframe of the capture that starts inside a GOP reads from the packet
  // after it.
  private static final String PINK_NOISE =
      "anoisesrc=color=pink:sample_rate=48000:amplitude=0.5:seed=0";

  @TempDir static Path longSources;

  @TempDir static Path seekableSources;

  @TempDir static Path tenBitSources;
  @TempDir static Path irregularKeyframeSources;
  @TempDir static Path rpuLayoutSources;
  @TempDir static Path largePictureSources;
  @TempDir static Path interlacedSources;

  // The seven audio dispositions of probe version 7, by the names that ffprobe prints.
  private static final Map<String, Predicate<ProbeStreamInfo>> AUDIO_DISPOSITIONS =
      Map.of(
          "comment", ProbeStreamInfo::getIsComment,
          "visual_impaired", ProbeStreamInfo::getIsVisualImpaired,
          "descriptions", ProbeStreamInfo::getIsDescriptions,
          "original", ProbeStreamInfo::getIsOriginal,
          "dub", ProbeStreamInfo::getIsDub,
          "clean_effects", ProbeStreamInfo::getIsCleanEffects,
          "dependent", ProbeStreamInfo::getIsDependent);

  // A source joins only once FFmpeg has written it successfully, so that a later case generates it
  // again instead of reading what a failed or timed-out run left behind.
  private static final Set<Path> generatedSeekableSources = new HashSet<>();

  private static Path longSource;

  @TempDir Path root;

  @Test
  @DisplayName("Should return video dimensions when a worker probes a real media file")
  void shouldReturnVideoDimensionsWhenAWorkerProbesARealMediaFile() throws Exception {
    copyMedia();
    var runtime = new ScriptedWorkerRuntime();
    var request = requestBuilder().build();
    try (var worker = workerBuilder(root).runtime(runtime).ffprobe(probeExecutor()).build()) {
      worker.start("localhost", 1);
      start(runtime.connection(), request);
      runtime.probes().drain();

      assertThat(runtime.connection().results())
          .singleElement()
          .satisfies(
              result -> {
                assertThat(result.getProbeAttemptId()).isEqualTo(request.getProbeAttemptId());
                assertThat(result.getMedia().getStreamsList())
                    .filteredOn(stream -> "video".equals(stream.getCodecType()))
                    .singleElement()
                    .satisfies(
                        video -> {
                          assertThat(video.getCodec()).isEqualTo("h264");
                          assertThat(video.getWidth()).isEqualTo(320);
                          assertThat(video.getHeight()).isEqualTo(180);
                        });
              });
    }
  }

  @Test
  @DisplayName("Should report invalid media when the real producer cannot decode a file")
  void shouldReportInvalidMediaWhenTheRealProducerCannotDecodeAFile() throws Exception {
    Files.writeString(root.resolve("movie.mkv"), "This file contains no media stream.");
    var runtime = new ScriptedWorkerRuntime();
    var request = requestBuilder().build();
    try (var worker = workerBuilder(root).runtime(runtime).ffprobe(probeExecutor()).build()) {
      worker.start("localhost", 1);
      start(runtime.connection(), request);
      runtime.probes().drain();

      assertThat(runtime.connection().results())
          .singleElement()
          .satisfies(
              result -> {
                assertThat(result.getProbeAttemptId()).isEqualTo(request.getProbeAttemptId());
                assertThat(result.getFailure()).isEqualTo(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA);
              });
    }
  }

  @Test
  @DisplayName(
      "Should report the video's codec string when a Matroska file holds an attachment too large"
          + " to print")
  void shouldReportTheVideosCodecStringWhenAMatroskaFileHoldsAnAttachmentTooLargeToPrint()
      throws Exception {
    // ffprobe's -show_data prints 16 bytes as a 68-character line, so the 32 MiB attachment
    // would take about 142.6 million characters: more than the 100 million that Jackson reads
    // as one string.
    var font = root.resolve("font.ttf");
    Files.write(font, new byte[32 * 1024 * 1024]);
    var source = root.resolve("attachment.mkv");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x36:rate=24:duration=1",
            "-c:v",
            "libx264",
            "-profile:v",
            "baseline",
            "-level",
            "1.0",
            "-pix_fmt",
            "yuv420p",
            "-attach",
            font.toString(),
            "-metadata:s:t",
            "mimetype=font/ttf"),
        source);

    var result = probeExecutor().probe(source, keyframeRequest()).getResult();

    // Constrained Baseline at level 1.0.
    assertThat(result.getMedia().getStreams(0).getCodecString()).isEqualTo("avc1.42C00A");
  }

  @Test
  @DisplayName(
      "Should report each audio stream's layout, depth, dispositions and FLAC block size when a"
          + " worker probes a real Matroska file")
  void
      shouldReportEachAudioStreamsLayoutDepthDispositionsAndFlacBlockSizeWhenAWorkerProbesARealFile()
          throws Exception {
    var subtitle = root.resolve("commentary.srt");
    Files.writeString(subtitle, "1\n00:00:00,000 --> 00:00:01,000\nHello\n");
    var source = root.resolve("audio-facts.mkv");
    // 24-bit quad FLAC in 144-sample blocks, marked original; quad PCM, whose layout Matroska does
    // not store; mono AC-3 whose bitstream mode is commentary, which replaces its default
    // disposition; and a subtitle stream marked as commentary.
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x36:rate=24:duration=1",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=1",
            "-i",
            subtitle.toString(),
            "-filter_complex",
            "[1]asplit=3[a][b][mono];[a]pan=quad|FL=c0|FR=c0|BL=c0|BR=c0[flac];"
                + "[b]pan=quad|FL=c0|FR=c0|BL=c0|BR=c0[pcm]",
            "-map",
            "0:v",
            "-map",
            "[flac]",
            "-map",
            "[pcm]",
            "-map",
            "[mono]",
            "-map",
            "2:s",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-c:a:0",
            "flac",
            "-sample_fmt:a:0",
            "s32",
            "-frame_size:a:0",
            "144",
            "-c:a:1",
            "pcm_s16le",
            "-c:a:2",
            "ac3",
            "-audio_service_type:a:2",
            "co",
            "-disposition:a:0",
            "original",
            "-disposition:a:2",
            "default",
            "-disposition:s:0",
            "comment",
            "-c:s",
            "srt"),
        source);

    var streams = probeExecutor().probe(source, keyframeRequest()).getResult().getMedia();

    var flac = streams.getStreams(1);
    assertThat(flac.getChannelLayout()).isEqualTo("quad");
    assertThat(flac.getSampleFormat()).isEqualTo("s32");
    assertThat(flac.getBitDepth()).isEqualTo(24);
    assertThat(flac.getFlacMinimumBlockSizeSamples()).isEqualTo(144);
    assertThat(flac.getIsOriginal()).isTrue();
    var pcm = streams.getStreams(2);
    assertThat(pcm.hasChannelLayout()).isFalse();
    assertThat(pcm.getChannels()).isEqualTo(4);
    assertThat(pcm.getBitDepth()).isEqualTo(16);
    assertThat(pcm.hasFlacMinimumBlockSizeSamples()).isFalse();
    var commentary = streams.getStreams(3);
    assertThat(commentary.getChannelLayout()).isEqualTo("mono");
    assertThat(commentary.hasBitDepth()).isFalse();
    assertThat(commentary.getIsComment()).isTrue();
    assertThat(commentary.getIsDefault()).isFalse();
    assertThat(streams.getStreams(4).getIsComment()).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("audioDepthCases")
  @DisplayName(
      "Should report the sample format and the bit depth that ffprobe prints when a worker probes"
          + " a real audio stream")
  void shouldReportSampleFormatAndBitDepthThatFfprobePrintsWhenAWorkerProbesARealAudioStream(
      AudioDepthCase audioCase) throws Exception {
    var arguments = new ArrayList<>(List.of("-map", "1:a"));
    arguments.addAll(audioCase.audioArguments());

    var audio = probeAudioSource("depth." + audioCase.container(), arguments).getStreams(1);

    assertThat(audio.getSampleFormat()).isEqualTo(audioCase.sampleFormat());
    assertThat(
            Optional.of(audio)
                .filter(ProbeStreamInfo::hasBitDepth)
                .map(ProbeStreamInfo::getBitDepth))
        .isEqualTo(Optional.ofNullable(audioCase.bitDepth()));
  }

  // FLAC, ALAC, TrueHD and PCM report a depth. ffprobe prints no depth for AC-3.
  static Stream<AudioDepthCase> audioDepthCases() {
    return Stream.of(
        AudioDepthCase.builder()
            .audioArguments(List.of("-c:a", "flac", "-sample_fmt", "s16"))
            .container("mkv")
            .sampleFormat("s16")
            .bitDepth(16)
            .build(),
        AudioDepthCase.builder()
            .audioArguments(List.of("-c:a", "pcm_s24le"))
            .container("mkv")
            .sampleFormat("s32")
            .bitDepth(24)
            .build(),
        AudioDepthCase.builder()
            .audioArguments(List.of("-c:a", "alac", "-sample_fmt", "s16p"))
            .container("mp4")
            .sampleFormat("s16p")
            .bitDepth(16)
            .build(),
        AudioDepthCase.builder()
            .audioArguments(List.of("-c:a", "alac", "-sample_fmt", "s32p"))
            .container("mp4")
            .sampleFormat("s32p")
            .bitDepth(24)
            .build(),
        // FFmpeg's TrueHD encoder runs only when experimental encoders are allowed.
        AudioDepthCase.builder()
            .audioArguments(List.of("-c:a", "truehd", "-strict", "experimental"))
            .container("mkv")
            .sampleFormat("s32")
            .bitDepth(24)
            .build(),
        AudioDepthCase.builder()
            .audioArguments(List.of("-c:a", "ac3"))
            .container("mkv")
            .sampleFormat("fltp")
            .build());
  }

  // An absent bit depth means that the probe reports none.
  @Builder
  private record AudioDepthCase(
      List<String> audioArguments, String container, String sampleFormat, Integer bitDepth) {

    @Override
    public String toString() {
      return String.join(" ", audioArguments) + " in " + container;
    }
  }

  @ParameterizedTest(name = "{1}-sample blocks in {0}")
  @CsvSource({"mkv, 144", "mkv, 4608", "mp4, 144", "mp4, 4608"})
  @DisplayName(
      "Should report the STREAMINFO minimum block size of a FLAC stream and none for an ALAC"
          + " stream when a worker probes a real file")
  void shouldReportFlacMinimumBlockSizeAndNoneForAlacWhenAWorkerProbesARealFile(
      String container, int frameSize) throws Exception {
    var media =
        probeAudioSource(
            "block-size." + container,
            List.of(
                "-map",
                "1:a",
                "-map",
                "1:a",
                "-c:a:0",
                "flac",
                "-frame_size:a:0",
                Integer.toString(frameSize),
                "-c:a:1",
                "alac"));

    assertThat(media.getStreams(1).getFlacMinimumBlockSizeSamples()).isEqualTo(frameSize);
    var alac = media.getStreams(2);
    assertThat(alac.getCodec()).isEqualTo("alac");
    assertThat(alac.hasFlacMinimumBlockSizeSamples()).isFalse();
  }

  // Each row sets one disposition on an AAC stream and expects the flags that ffprobe reads back.
  // Matroska stores the comment, visual impaired and original flags, and a dub as original 0 (RFC
  // 9559). FFmpeg writes MP4 dispositions as DASH roles, and one role stands for both
  // visual_impaired and descriptions. MPEG-TS stores one ISO 639 audio type: clean effects,
  // hearing impaired or visual impaired commentary.
  @ParameterizedTest(name = "{1} in {0}")
  @CsvSource(
      textBlock =
          """
          mkv, comment,         comment
          mkv, visual_impaired, visual_impaired
          mkv, descriptions,
          mkv, original,        original
          mkv, dub,             dub
          mkv, clean_effects,
          mkv, dependent,
          mp4, comment,         comment
          mp4, visual_impaired, descriptions visual_impaired
          mp4, descriptions,    descriptions visual_impaired
          mp4, original,
          mp4, dub,             dub
          mp4, clean_effects,
          mp4, dependent,
          ts,  comment,
          ts,  visual_impaired, descriptions visual_impaired
          ts,  descriptions,
          ts,  original,
          ts,  dub,
          ts,  clean_effects,   clean_effects
          ts,  dependent,
          """)
  @DisplayName(
      "Should report the audio dispositions that survive the container when a worker probes a real"
          + " file")
  void shouldReportAudioDispositionsThatSurviveTheContainerWhenAWorkerProbesARealFile(
      String container, String disposition, String surviving) throws Exception {
    var media =
        probeAudioSource(
            "disposition." + container,
            List.of("-map", "1:a", "-c:a", "aac", "-disposition:a", disposition));

    assertThat(audioDispositionsOf(media.getStreams(1))).isEqualTo(flagsNamed(surviving));
  }

  // Both AC-3 streams carry the comment and visual impaired container flags. The first stream's
  // bitstream mode is complete main, so ffprobe keeps the flags that the container stores. The
  // second stream's bitstream mode is music and effects. ffprobe replaces every container flag of
  // that stream with clean effects, a flag that Matroska and MP4 cannot store.
  @ParameterizedTest(name = "{0}")
  @CsvSource(
      textBlock =
          """
          mkv, comment visual_impaired
          mp4, comment descriptions visual_impaired
          ts,  descriptions visual_impaired
          """)
  @DisplayName(
      "Should report the bitstream mode's flag instead of the container flags when a worker probes"
          + " a real AC-3 stream whose mode is not complete main")
  void shouldReportBitstreamModeFlagInsteadOfContainerFlagsWhenAc3ModeIsNotCompleteMain(
      String container, String containerFlags) throws Exception {
    var media =
        probeAudioSource(
            "bitstream-mode." + container,
            List.of(
                "-map",
                "1:a",
                "-map",
                "1:a",
                "-c:a",
                "ac3",
                "-audio_service_type:a:0",
                "ma",
                "-audio_service_type:a:1",
                "ef",
                "-disposition:a",
                "comment+visual_impaired"));

    assertThat(audioDispositionsOf(media.getStreams(1))).isEqualTo(flagsNamed(containerFlags));
    assertThat(audioDispositionsOf(media.getStreams(2))).containsExactly("clean_effects");
  }

  // Probes a one-second file whose stream 0 is a 64x36 H.264 picture track, because the probe
  // fails a file without video. Input 1 is a 48 kHz sine tone for the audio arguments to map.
  private ProbeMediaInfo probeAudioSource(String fileName, List<String> audioArguments)
      throws Exception {
    var source = root.resolve(fileName);
    var arguments =
        new ArrayList<>(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x36:rate=24:duration=1",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=48000:duration=1",
                "-map",
                "0:v",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast"));
    arguments.addAll(audioArguments);
    runFfmpeg(arguments, source);
    return probeExecutor().probe(source, keyframeRequest()).getResult().getMedia();
  }

  private static Set<String> audioDispositionsOf(ProbeStreamInfo stream) {
    return AUDIO_DISPOSITIONS.entrySet().stream()
        .filter(disposition -> disposition.getValue().test(stream))
        .map(Map.Entry::getKey)
        .collect(Collectors.toSet());
  }

  // A blank CSV cell names no flag.
  private static Set<String> flagsNamed(String names) {
    return Optional.ofNullable(names).map(list -> Set.of(list.split(" "))).orElse(Set.of());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("mp4SourceFactCases")
  @DisplayName(
      "Should report the sample entry and the major brand that an MP4 or MOV file stores when a"
          + " worker probes a real file")
  void shouldReportTheSampleEntryAndMajorBrandThatAnMp4OrMovFileStoresWhenAWorkerProbesARealFile(
      Mp4SourceFactCase sourceCase) throws Exception {
    var source = root.resolve(sourceCase.fileName());
    runFfmpeg(videoSourceArguments(sourceCase.codec(), sourceCase.muxerArguments()), source);

    var media = probeExecutor().probe(source, keyframeRequest()).getResult().getMedia();

    assertThat(media.getStreams(0).getSampleEntry()).isEqualTo(sourceCase.sampleEntry());
    assertThat(media.getContainer().getMajorBrand()).isEqualTo(sourceCase.majorBrand());
  }

  // FFmpeg's mp4 muxer writes hev1 for HEVC unless the tag option names hvc1. Its mov muxer writes
  // the QuickTime brand, whose last two characters are spaces.
  static Stream<Mp4SourceFactCase> mp4SourceFactCases() {
    return Stream.of(
        Mp4SourceFactCase.builder()
            .fileName("source-facts-h264.mp4")
            .codec("libx264")
            .muxerArguments(List.of())
            .sampleEntry("avc1")
            .majorBrand("isom")
            .build(),
        Mp4SourceFactCase.builder()
            .fileName("source-facts-hevc.mp4")
            .codec("libx265")
            .muxerArguments(List.of())
            .sampleEntry("hev1")
            .majorBrand("isom")
            .build(),
        Mp4SourceFactCase.builder()
            .fileName("source-facts-hvc1.mp4")
            .codec("libx265")
            .muxerArguments(List.of("-tag:v", "hvc1"))
            .sampleEntry("hvc1")
            .majorBrand("isom")
            .build(),
        Mp4SourceFactCase.builder()
            .fileName("source-facts-hvc1.mov")
            .codec("libx265")
            .muxerArguments(List.of("-tag:v", "hvc1"))
            .sampleEntry("hvc1")
            .majorBrand("qt  ")
            .build(),
        Mp4SourceFactCase.builder()
            .fileName("source-facts-mp42.mp4")
            .codec("libx264")
            .muxerArguments(List.of("-brand", "mp42"))
            .sampleEntry("avc1")
            .majorBrand("mp42")
            .build());
  }

  @Builder
  private record Mp4SourceFactCase(
      String fileName,
      String codec,
      List<String> muxerArguments,
      String sampleEntry,
      String majorBrand) {

    @Override
    public String toString() {
      return String.join(" ", muxerArguments) + " " + codec + " in " + fileName;
    }
  }

  @Test
  @DisplayName(
      "Should report the ftyp box's major brand when a real MP4 file's metadata names the source's")
  void shouldReportTheFtypBoxsMajorBrandWhenARealMp4FilesMetadataNamesTheSources()
      throws Exception {
    var quickTime = root.resolve("metadata-brand-source.mov");
    runFfmpeg(videoSourceArguments("libx264", List.of()), quickTime);
    // The mp4 muxer writes the isom brand, and use_metadata_tags keeps the QuickTime source's
    // major_brand as metadata, which ffprobe then prints as the file's major_brand.
    var source = root.resolve("metadata-brand.mp4");
    runFfmpeg(
        List.of("-i", quickTime.toString(), "-c", "copy", "-movflags", "use_metadata_tags"),
        source);

    var media = probeExecutor().probe(source, keyframeRequest()).getResult().getMedia();

    assertThat(media.getContainer().getMajorBrand()).isEqualTo("isom");
  }

  @Test
  @DisplayName(
      "Should report the brand that ffprobe prints when a real MP4 file holds a second ftyp box"
          + " before its movie box")
  void shouldReportTheBrandThatFfprobePrintsWhenARealMp4FileHoldsASecondFtypBoxBeforeItsMovieBox()
      throws Exception {
    var written = root.resolve("two-brands-written.mp4");
    runFfmpeg(videoSourceArguments("libx264", List.of()), written);
    // FFmpeg's mp4 muxer writes ftyp(isom), free, mdat, moov. A second ftyp box between the mdat
    // and the moov moves no sample, and FFmpeg reads it before the movie box adds streams.
    var source = root.resolve("two-brands.mp4");
    Files.write(source, withBoxBeforeMovieBox(Files.readAllBytes(written), quickTimeFileType()));

    var media = probeExecutor().probe(source, keyframeRequest()).getResult().getMedia();

    assertThat(media.getContainer().getMajorBrand()).isEqualTo("qt  ");
    assertThat(formatTag(source, "major_brand")).isEqualTo("qt  ");
  }

  private static byte[] quickTimeFileType() {
    var brand = "qt  ".getBytes(StandardCharsets.US_ASCII);
    return ByteBuffer.allocate(20)
        .putInt(20)
        .put("ftyp".getBytes(StandardCharsets.US_ASCII))
        .put(brand)
        .putInt(0)
        .put(brand)
        .array();
  }

  // Inserts the box in front of the file's top-level moov box.
  private static byte[] withBoxBeforeMovieBox(byte[] mp4, byte[] box) {
    var buffer = ByteBuffer.wrap(mp4);
    var position = 0;
    while (true) {
      var size = buffer.getInt(position);
      var type = new String(mp4, position + 4, 4, StandardCharsets.US_ASCII);
      if ("moov".equals(type)) {
        break;
      }

      position += size;
    }

    var result = new byte[mp4.length + box.length];
    System.arraycopy(mp4, 0, result, 0, position);
    System.arraycopy(box, 0, result, position, box.length);
    System.arraycopy(mp4, position, result, position + box.length, mp4.length - position);
    return result;
  }

  private static String formatTag(Path media, String tag) throws Exception {
    return runToCompletion(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-show_entries",
                "format_tags=" + tag,
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                media.toString()),
            media)
        .replaceFirst("\\R\\z", "");
  }

  // FFmpeg cannot write the Dolby Vision sample entries without a Dolby Vision stream, so each
  // case renames the sample entry that FFmpeg wrote.
  @ParameterizedTest(name = "{1} renamed {2}")
  @CsvSource({"libx265, hev1, dvh1, hvc1.", "libx264, avc1, dvav, avc1."})
  @DisplayName(
      "Should report the Dolby Vision sample entry apart from the copy's codec string when an MP4"
          + " file stores one")
  void shouldReportTheDolbyVisionSampleEntryApartFromTheCopysCodecStringWhenAnMp4FileStoresOne(
      String codec, String written, String renamed, String codecStringPrefix) throws Exception {
    var writtenSource = root.resolve("written-" + written + ".mp4");
    runFfmpeg(videoSourceArguments(codec, List.of()), writtenSource);
    var source =
        withSampleEntry(
            Files.readAllBytes(writtenSource), written, renamed, renamed + "-source.mp4");

    var video =
        probeExecutor().probe(source, keyframeRequest()).getResult().getMedia().getStreams(0);

    assertThat(video.getSampleEntry()).isEqualTo(renamed);
    assertThat(video.getCodecString()).startsWith(codecStringPrefix);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"mkv", "ts"})
  @DisplayName(
      "Should report no sample entry and no major brand when a real file of another container"
          + " holds video copied from an MP4 file")
  void shouldReportNoSampleEntryAndNoMajorBrandWhenAnotherContainerHoldsVideoCopiedFromAnMp4File(
      String container) throws Exception {
    var mp4 = root.resolve("remuxed-from.mp4");
    runFfmpeg(videoSourceArguments("libx265", List.of("-tag:v", "hvc1")), mp4);
    // A copy keeps the MP4 file's major_brand as an ordinary tag of the new container.
    var source = root.resolve("remuxed." + container);
    runFfmpeg(List.of("-i", mp4.toString(), "-c", "copy"), source);

    var media = probeExecutor().probe(source, keyframeRequest()).getResult().getMedia();

    assertThat(media.getStreams(0).hasSampleEntry()).isFalse();
    assertThat(media.getContainer().hasMajorBrand()).isFalse();
  }

  // A one-second 64x36 picture track, encoded with the given codec and written with the given
  // muxer arguments.
  private static List<String> videoSourceArguments(String codec, List<String> muxerArguments) {
    var arguments =
        new ArrayList<>(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x36:rate=24:duration=1",
                "-c:v",
                codec,
                "-preset",
                "ultrafast",
                "-pix_fmt",
                "yuv420p"));
    if ("libx265".equals(codec)) {
      arguments.addAll(List.of("-x265-params", "log-level=error"));
    }

    arguments.addAll(muxerArguments);
    return arguments;
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "mp4-bframes-editlist.mp4",
        "mkv-libavformat.mkv",
        EMPTY_EDIT_SOURCE,
        TRIMMED_START_SOURCE,
        FRACTIONAL_START_SOURCE,
        NEGATIVE_OFFSETS_SOURCE,
        NEGATIVE_OFFSETS_EMPTY_EDIT_SOURCE
      })
  @DisplayName(
      "Should report the keyframes that ffprobe reads from the packets when the worker reads a"
          + " container index")
  void shouldReportKeyframesThatFfprobeReadsFromPacketsWhenWorkerReadsContainerIndex(String fixture)
      throws Exception {
    var source = keyframeSource(fixture);

    var report = probeExecutor().probe(source, keyframeRequest());

    var positions = report.getResult().getMedia().getKeyframes().getPositions();
    var packetKeyframes = packetKeyframes(source, positions);
    assertThat(positions.getKeyframeCount()).isEqualTo(packetKeyframes.size());
    assertThat(keyframeTimes(report)).isEqualTo(packetKeyframes);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "mpegts.ts, KEYFRAME_PACKET_SCAN_REASON_NO_CONTAINER_INDEX",
    "avi.avi, KEYFRAME_PACKET_SCAN_REASON_NO_CONTAINER_INDEX",
    "mkv-pipe.mkv, KEYFRAME_PACKET_SCAN_REASON_NO_CONTAINER_INDEX",
    "mp4-fragmented.mp4, KEYFRAME_PACKET_SCAN_REASON_NO_CONTAINER_INDEX",
    "mp4-truncated.mp4, KEYFRAME_PACKET_SCAN_REASON_UNREADABLE_LAST_INDEXED_KEYFRAME",
    "mkv-truncated-cues-front.mkv, KEYFRAME_PACKET_SCAN_REASON_UNREADABLE_LAST_INDEXED_KEYFRAME"
  })
  @DisplayName("Should require a packet scan when real ffprobe finds no usable container index")
  void shouldRequirePacketScanWhenRealFfprobeFindsNoUsableContainerIndex(
      String fixture, KeyframePacketScanReason reason) throws Exception {
    var result = keyframeProbe(keyframeSource(fixture));

    assertThat(result.getMedia().getKeyframes().getPacketScanRequired()).isEqualTo(reason);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "mp4-bframes-editlist.mp4",
        MOV_SOURCE,
        "mkv-libavformat.mkv",
        EMPTY_EDIT_SOURCE,
        TRIMMED_START_SOURCE,
        FRACTIONAL_START_SOURCE,
        NEGATIVE_OFFSETS_SOURCE,
        NEGATIVE_OFFSETS_EMPTY_EDIT_SOURCE
      })
  @DisplayName(
      "Should report the container index's keyframe positions when a packet scan reads a source"
          + " with an index")
  void shouldReportContainerIndexKeyframePositionsWhenPacketScanReadsSourceWithIndex(String fixture)
      throws Exception {
    var source = keyframeSource(fixture);
    var ffprobe = probeExecutor();

    var index = ffprobe.probe(source, keyframeRequest());
    var scan = ffprobe.probe(source, packetScanRequest());

    var indexPositions = index.getResult().getMedia().getKeyframes().getPositions();
    var scanPositions = scan.getResult().getMedia().getKeyframes().getPositions();
    assertThat(scanPositions.getSource())
        .isEqualTo(KeyframePositionSource.KEYFRAME_POSITION_SOURCE_PACKET_SCAN);
    assertThat(scanPositions.toBuilder().setSource(indexPositions.getSource()).build())
        .isEqualTo(indexPositions);
    assertThat(keyframeTimes(scan)).isNotEmpty().isEqualTo(keyframeTimes(index));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "mpegts.ts",
        "avi.avi",
        "mkv-pipe.mkv",
        "mp4-fragmented.mp4",
        "mp4-truncated.mp4",
        "mkv-truncated-cues-front.mkv",
        LATE_AUDIO_SOURCE
      })
  @DisplayName(
      "Should report the keyframes that FFmpeg passes to a muxer when a packet scan reads a source"
          + " without a usable index")
  void shouldReportKeyframesThatFfmpegPassesToMuxerWhenPacketScanReadsSourceWithoutUsableIndex(
      String fixture) throws Exception {
    var source = keyframeSource(fixture);

    var report = probeExecutor().probe(source, packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes().hasPositions())
        .as("whether the scan reports keyframe positions")
        .isTrue();
    var positions = report.getResult().getMedia().getKeyframes().getPositions();
    var packetKeyframes = packetKeyframes(source, positions);
    assertThat(positions.getKeyframeCount()).isEqualTo(packetKeyframes.size()).isPositive();
    assertThat(keyframeTimes(report)).isEqualTo(packetKeyframes);
  }

  // The two truncated sources end before the duration that their headers state. The oracle is
  // ffprobe's own list of each stream's packets, which the scan's FFmpeg command does not print.
  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "mpegts.ts",
        "avi.avi",
        "mkv-pipe.mkv",
        "mp4-fragmented.mp4",
        "mp4-truncated.mp4",
        "mkv-truncated-cues-front.mkv",
        "mp4-h264-aac-ac3.mp4",
        LATE_AUDIO_SOURCE
      })
  @DisplayName(
      "Should end the video stream and each audio stream where ffprobe lists the stream's last"
          + " packet end when a packet scan reads the source")
  void shouldEndTheVideoStreamAndEachAudioStreamWhereFfprobeListsItsLastPacketEnd(String fixture)
      throws Exception {
    var source = keyframeSource(fixture);

    var report = probeExecutor().probe(source, packetScanRequest());

    var listedEnds = listedStreamEnds(source, OptionalInt.empty());
    assertThat(listedEnds)
        .as("the video stream and at least one audio stream")
        .hasSizeGreaterThanOrEqualTo(2)
        .containsKey(report.getResult().getMedia().getKeyframes().getPositions().getStreamIndex());
    assertThat(scannedEnds(report)).isEqualTo(listedEnds);
  }

  // FFmpeg's MPEG-TS demuxer gives a packet neither time when its PES header carries none. FFmpeg's
  // stream copy then fills the packet's decode time from the packets before it and passes the
  // packet on without a presentation time, and the fMP4 muxer writes it at its decode time. The
  // oracle is ffprobe's packet list of the whole fixture, with that one packet counted at its
  // decode time. Video packet 40 presents in the middle of the stream and packet 95 presents last.
  @ParameterizedTest(name = "video packet {0}")
  @ValueSource(ints = {40, 95})
  @DisplayName(
      "Should end each stream where a copy of it ends when a packet scan reads an MPEG-TS source"
          + " in which one video packet has no presentation time")
  void shouldEndEachStreamWhereACopyOfItEndsWhenOneVideoPacketOfAnMpegTsSourceHasNoPresentationTime(
      int packetWithoutTimes) throws Exception {
    var whole = keyframeSource("mpegts.ts");
    var source = root.resolve("without-times.ts");
    Files.write(source, withoutTimesOnVideoPacket(Files.readAllBytes(whole), packetWithoutTimes));
    var listedTimes =
        ffprobe(List.of("-select_streams", "0", "-show_entries", "packet=pts,dts"), source);
    assertThat(listedTimes.lines().toList().get(packetWithoutTimes))
        .as("the times that ffprobe lists for the changed packet")
        .startsWith("N/A,N/A");

    var report = probeExecutor().probe(source, packetScanRequest());

    assertThat(scannedEnds(report))
        .hasSize(2)
        .isEqualTo(listedStreamEnds(whole, OptionalInt.of(packetWithoutTimes)));
  }

  // The source's 4.1 s of sine at 44.1 kHz holds 180,810 samples from time zero, so its samples end
  // at 4.100 s. The FLAC encoder writes 4,608 samples a frame. Matroska states each frame's
  // duration in whole milliseconds, so the last frame, which holds 1,098 samples, states 24 ms
  // from 4.075 s, and the packet ends 1 ms before the samples do. Matroska written to a pipe states
  // no duration, so nothing else tells the server where the audio ends. Counted at the stream's
  // longest packet duration, plus 2 ms, the end lies at most one frame and 2 ms after the last
  // sample (ADR 0032, probe version 9).
  @Test
  @DisplayName(
      "Should end a Matroska audio stream no earlier than its last decoded sample when the stream's"
          + " last packet states less time than its samples last")
  void shouldEndAMatroskaAudioStreamNoEarlierThanItsLastDecodedSampleWhenItsLastPacketStatesLess()
      throws Exception {
    var source = root.resolve("flac-pipe.mkv");
    runToCompletion(
        List.of(
            "sh",
            "-c",
            "ffmpeg -nostdin -v error -f lavfi -i testsrc=size=64x36:rate=24:duration=4"
                + " -f lavfi -i sine=r=44100:d=4.1 -map 0:v -map 1:a -c:v libx264"
                + " -preset ultrafast -c:a flac -frame_size 4608 -f matroska - > '"
                + source
                + "'"),
        source);
    assertThat(ffprobe(List.of("-show_entries", "format=duration"), source))
        .as("the duration that the Matroska file states")
        .isEqualToIgnoringWhitespace("N/A");
    assertThat(decodedSampleCount(source, "a:0"))
        .as("the samples that the FLAC track decodes to")
        .isEqualTo(180_810);
    var lastSampleEnd = Duration.ofMillis(4_100);
    var oneFrame = Duration.ofNanos(4_608 * 1_000_000_000L / 44_100);

    var report = probeExecutor().probe(source, packetScanRequest());

    assertThat(scannedEnds(report))
        .hasEntrySatisfying(
            1,
            end ->
                assertThat(end)
                    .isBetween(lastSampleEnd, lastSampleEnd.plus(oneFrame).plusMillis(2)));
  }

  @Test
  @DisplayName(
      "Should keep the scanned audio end after the last decoded sample when timestamp and duration"
          + " rounding together exceed one millisecond")
  void
      shouldKeepTheScannedAudioEndAfterTheLastDecodedSampleWhenBothRoundingErrorsExceedOneMillisecond()
          throws Exception {
    var source = root.resolve("rounded-audio.mkv");
    runToCompletion(
        List.of(
            "sh",
            "-c",
            "ffmpeg -nostdin -v error -f lavfi -i testsrc=size=64x36:rate=24:duration=4"
                + " -f lavfi -i 'sine=r=44100,atrim=end_sample=192512'"
                + " -map 0:v -map 1:a -c:v libx264 -preset ultrafast -c:a flac"
                + " -frame_size 4096 -f matroska - > '"
                + source
                + "'"),
        source);
    assertThat(decodedSampleCount(source, "a:0")).isEqualTo(192_512);
    var lastSampleEnd = Duration.ofNanos(192_512 * 1_000_000_000L / 44_100);

    var result = packetScanThroughWorker(source).getResult();

    assertThat(result.getMedia().getStreamEndsList())
        .filteredOn(end -> end.getStreamIndex() == 1)
        .extracting(
            end -> Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()))
        .singleElement()
        .satisfies(end -> assertThat(end).isBetween(lastSampleEnd, lastSampleEnd.plusMillis(2)));
  }

  @Test
  @DisplayName(
      "Should end scanned audio on its source timeline when its presentation times differ from its decode times")
  void shouldEndScannedAudioOnItsSourceTimelineWhenItsPresentationTimesDifferFromItsDecodeTimes()
      throws Exception {
    var source = root.resolve("audio-composition-offset.mp4");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=64x36:rate=24:duration=2",
            "-f",
            "lavfi",
            "-i",
            "sine=r=48000:d=2",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-g",
            "24",
            "-c:a",
            "aac",
            "-bsf:a",
            "setts=pts=PTS+3072",
            "-movflags",
            "frag_keyframe+empty_moov+default_base_moof"),
        source);
    assertThat(
            ffprobe(List.of("-select_streams", "a:0", "-show_entries", "packet=pts,dts"), source))
        .startsWith("3072,0\n4096,1024\n");
    var expectedEnds = listedStreamEnds(source, OptionalInt.empty());

    var result = packetScanThroughWorker(source).getResult();

    assertThat(result.getMedia().getStreamEndsList())
        .filteredOn(end -> end.getStreamIndex() == 1)
        .extracting(
            end -> Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()))
        .containsExactly(expectedEnds.get(1));
  }

  @Test
  @DisplayName(
      "Should leave the scanned audio end unknown when a short track holds only one packet")
  void shouldLeaveTheScannedAudioEndUnknownWhenAShortTrackHoldsOnlyOnePacket() throws Exception {
    var source = root.resolve("single-audio-packet.mkv");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=64x36:rate=24:duration=0.1",
            "-f",
            "lavfi",
            "-i",
            "sine=r=48000:d=0.015",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-c:a",
            "ac3",
            "-f",
            "matroska"),
        source);
    assertThat(
            ffprobe(
                List.of(
                    "-select_streams",
                    "a:0",
                    "-count_packets",
                    "-show_entries",
                    "stream=nb_read_packets"),
                source))
        .isEqualToIgnoringWhitespace("1");

    var result = packetScanThroughWorker(source).getResult();

    assertThat(result.getMedia().getKeyframes().getPositions().getKeyframeCount()).isPositive();
    assertThat(result.getMedia().getStreamEndsList())
        .extracting(end -> end.getStreamIndex())
        .containsExactly(0);
  }

  @Test
  @DisplayName(
      "Should measure audio in its source presentation intervals when the audio presents after it decodes")
  void shouldMeasureAudioInItsSourcePresentationIntervalsWhenTheAudioPresentsAfterItDecodes()
      throws Exception {
    var source = measuredSource(AUDIO_COMPOSITION_OFFSETS_SOURCE);
    var offsets =
        ffprobe(List.of("-select_streams", "a:0", "-show_entries", "packet=pts,dts"), source)
            .lines()
            .map(line -> line.split(","))
            .map(times -> Long.parseLong(times[0]) - Long.parseLong(times[1]));
    assertThat(offsets).isNotEmpty().containsOnly(3072L);

    var report = packetScanThroughWorker(source);

    assertThat(report.getResult().getMedia().getStreamMeasurements().getSource())
        .isEqualTo(StreamMeasurementSource.STREAM_MEASUREMENT_SOURCE_KEYFRAME_PACKET_SCAN);
    assertThat(reportedMeasurements(report))
        .hasSize(3)
        .isEqualTo(
            listedMeasurements(source, report.getResult().getMedia().getChosenVideoStreamIndex()));
  }

  // ADR 0054: a keyframe packet scan measures the chosen video stream and every audio stream in the
  // read that finds the keyframes. The oracle is ffprobe's list of every packet of the whole file,
  // counted by the ADR's rules, which the scan's FFmpeg command does not print.
  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        MPEG2_TS_SOURCE,
        MPEG2_TS_INSIDE_GROUP_SOURCE,
        SPARSE_CUES_SOURCE,
        MPEG4_AVI_SOURCE,
        "mkv-pipe.mkv",
        "mp4-fragmented.mp4",
        "mp4-truncated.mp4",
        "mkv-truncated-cues-front.mkv"
      })
  @DisplayName(
      "Should measure each video and audio stream as ffprobe lists the whole file's packets when a"
          + " keyframe packet scan reads a source that a copy keeps")
  void shouldMeasureEachStreamAsFfprobeListsWholeFileWhenKeyframePacketScanReadsSourceThatCopyKeeps(
      String fixture) throws Exception {
    var source = measuredSource(fixture);

    var report = probeExecutor().probe(source, packetScanRequest());

    var positions = report.getResult().getMedia().getKeyframes().getPositions();
    assertThat(keyframeTimes(report)).isNotEmpty().isEqualTo(packetKeyframes(source, positions));
    assertThat(report.getResult().getMedia().getStreamMeasurements().getSource())
        .isEqualTo(StreamMeasurementSource.STREAM_MEASUREMENT_SOURCE_KEYFRAME_PACKET_SCAN);
    assertThat(reportedMeasurements(report))
        .isEqualTo(listedMeasurements(source, positions.getStreamIndex()));
  }

  // ADR 0054, unchanged packets: H.264 in Annex B form, as MPEG-TS and AVI carry it, and AAC in
  // ADTS frames change in a copy, so the scan reports the keyframes and no measurement.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"mpegts.ts", "avi.avi"})
  @DisplayName(
      "Should report the keyframes without a measurement when a keyframe packet scan reads a source"
          + " whose copy changes its packets")
  void shouldReportKeyframesWithoutMeasurementWhenKeyframePacketScanReadsSourceWhoseCopyChangesIt(
      String fixture) throws Exception {
    var source = keyframeSource(fixture);

    var report = probeExecutor().probe(source, packetScanRequest());

    var positions = report.getResult().getMedia().getKeyframes().getPositions();
    assertThat(keyframeTimes(report)).isNotEmpty().isEqualTo(packetKeyframes(source, positions));
    assertThat(report.getResult().getMedia().hasStreamMeasurements()).isFalse();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  // ADR 0054: a measurement counts the source's packets. FFmpeg's stream copy raises the decode
  // time of an audio packet that decodes before the packet that the file holds before it, and
  // prints the raised time. In the source with one block 1 tick early, the raise moves that
  // block's packet into the next keyframe interval. FFmpeg logs a raise of at most 2 ticks only at
  // its debug level.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {MOVED_AUDIO_BLOCK_SOURCE, AUDIO_BLOCK_ONE_TICK_EARLY_SOURCE})
  @DisplayName(
      "Should report the keyframes without a measurement when FFmpeg changes the times of the"
          + " packets that a keyframe packet scan copies")
  void shouldReportKeyframesWithoutMeasurementWhenFfmpegChangesTimesOfPacketsThatScanCopies(
      String fixture) throws Exception {
    var source = measuredSource(fixture);

    var report = probeExecutor().probe(source, packetScanRequest());

    var positions = report.getResult().getMedia().getKeyframes().getPositions();
    assertThat(keyframeTimes(report)).isNotEmpty().isEqualTo(packetKeyframes(source, positions));
    assertThat(report.getResult().getMedia().hasStreamMeasurements()).isFalse();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  // The sparse Cues are what make the probe ask for a keyframe packet scan of this source.
  @Test
  @DisplayName(
      "Should require a packet scan when a Matroska file from an unknown writer lists only some"
          + " keyframes in its Cues")
  void shouldRequirePacketScanWhenMatroskaFileFromUnknownWriterListsOnlySomeKeyframesInItsCues()
      throws Exception {
    var result = keyframeProbe(measuredSource(SPARSE_CUES_SOURCE));

    assertThat(result.getMedia().getKeyframes().getPacketScanRequired())
        .isEqualTo(KeyframePacketScanReason.KEYFRAME_PACKET_SCAN_REASON_INCOMPLETE_CONTAINER_INDEX);
  }

  @Test
  @DisplayName(
      "Should report the keyframes unavailable when a packet scan reads an AVI whose video reorders"
          + " frames")
  void shouldReportKeyframesUnavailableWhenPacketScanReadsAviWhoseVideoReordersFrames()
      throws Exception {
    // AVI stores no presentation times. With B-frames, a keyframe's presentation time differs from
    // its decode time, and FFmpeg's copy into MP4 presents every frame at its decode time.
    var source = keyframeSource(REORDERED_AVI_SOURCE);

    var report = probeExecutor().probe(source, packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setUnavailable(
                    KeyframesUnavailable.newBuilder()
                        .setReason(
                            KeyframesUnavailableReason
                                .KEYFRAMES_UNAVAILABLE_REASON_KEYFRAME_WITHOUT_TIMESTAMP))
                .build());
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report an execution failure when the source stops being readable after a packet scan"
          + " has read keyframes")
  void shouldReportExecutionFailureWhenSourceStopsBeingReadableAfterPacketScanHasReadKeyframes()
      throws Exception {
    var fixture = getClass().getResource("/keyframes/mpegts.ts");
    assertThat(fixture).isNotNull();
    Files.copy(Path.of(fixture.toURI()), root.resolve("readable.ts"));
    // The concat demuxer delivers every packet of the readable file and then fails to open the
    // missing one, as a read error from network storage would stop the scan partway.
    var source =
        Files.writeString(
            root.resolve("unreadable-after-keyframes.ffconcat"),
            """
            ffconcat version 1.0
            file 'readable.ts'
            file 'missing.ts'
            """);

    var report = probeExecutor().probe(source, packetScanRequest());

    assertThat(report.getResult().getFailure())
        .isEqualTo(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end as cancelled and stop FFmpeg when a packet scan is cancelled while the source"
          + " blocks reads")
  void shouldEndAsCancelledAndStopFfmpegWhenPacketScanIsCancelledWhileSourceBlocksReads()
      throws Exception {
    var fixture = getClass().getResource("/keyframes/mpegts.ts");
    assertThat(fixture).isNotNull();
    var source = root.resolve("blocked.ts");
    var mkfifo = new ProcessBuilder("mkfifo", source.toString()).start();
    assertThat(mkfifo.waitFor()).isZero();
    // The writer serves each ffprobe read. When the packet scan opens the FIFO, the writer holds it
    // open and writes nothing, as a stalled read from network storage would block the scan.
    var media = Files.readAllBytes(Path.of(fixture.toURI()));
    var scanReady = new CompletableFuture<ProcessHandle>();
    var writer =
        Thread.ofVirtual().start(() -> serveUntilThePacketScanOpens(source, media, scanReady));
    var thrown = new CompletableFuture<Throwable>();
    var probe =
        Thread.ofVirtual()
            .start(
                () ->
                    thrown.complete(
                        catchThrowable(() -> probeExecutor().probe(source, packetScanRequest()))));

    try {
      var scan = scanReady.get(30, TimeUnit.SECONDS);
      probe.interrupt();

      assertThat(thrown.get(10, TimeUnit.SECONDS)).isInstanceOf(CancellationException.class);
      assertThat(scan.isAlive()).isFalse();
    } finally {
      probe.interrupt();
      writer.interrupt();
      packetScanProcess(source).ifPresent(ProcessHandle::destroyForcibly);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should upload every advertised segment through the pipe when a worker executes a real"
          + " media job")
  void shouldUploadEveryAdvertisedSegmentThroughThePipeWhenAWorkerExecutesARealMediaJob(
      TranscodeMode mode) throws Exception {
    copyMedia();
    var job = variantJobBuilder(mode);
    withVideo(job, h264VideoFor(mode, FIXTURE));
    job.getVariantBuilder().setWidth(160).setHeight(90).setBitrateBitsPerSecond(500_000);
    job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);

    var uploads = execute(engine(realCapabilities()), root, job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(FIXTURE_SEGMENT_COUNT));
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(video(media))
        .satisfies(
            video -> {
              assertThat(video.getCodec()).isEqualTo("h264");
              var expectedHeight = mode == TranscodeMode.TRANSCODE_MODE_REMUX ? 180 : 90;
              assertThat(video.getHeight()).isEqualTo(expectedHeight);
              assertThat(video.getWidth()).isEqualTo(expectedHeight * 16 / 9);
            });
  }

  @Test
  @DisplayName(
      "Should upload every advertised segment when a worker copies an MPEG-TS source with AAC"
          + " audio")
  void shouldUploadEveryAdvertisedSegmentWhenAWorkerCopiesAnMpegTsSourceWithAacAudio()
      throws Exception {
    copyMedia();
    runFfmpeg(
        List.of("-i", root.resolve("movie.mkv").toString(), "-c", "copy", "-f", "mpegts"),
        root.resolve("movie.ts"));
    var job = variantJobBuilder();
    withVideo(job, copiedVideo(FIXTURE.codecString()));
    job.getSourceBuilder().setRelativeKey("movie.ts");
    job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);
    job.getDecisionBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_COPY)
        .setCodec("aac");

    var uploads = execute(engine(realCapabilities()), root, job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(FIXTURE_SEGMENT_COUNT));
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(streams(media))
        .filteredOn(stream -> "audio".equals(stream.getCodecType()))
        .singleElement()
        .satisfies(audio -> assertThat(audio.getCodec()).isEqualTo("aac"));
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName("Should upload the chosen video stream when cover art and audio precede it")
  void shouldUploadTheChosenVideoStreamWhenCoverArtAndAudioPrecedeIt(TranscodeMode mode)
      throws Exception {
    var source = sourceWithCoverArtBeforeVideo();
    var probe = probeExecutor().probe(source, requestBuilder().build()).getResult().getMedia();
    assertThat(probe.getChosenVideoStreamIndex()).isEqualTo(2);
    assertThat(probe.getStreamsList())
        .extracting(ProbeStreamInfo::getCodec)
        .containsExactly("png", "aac", "h264");
    var job = variantJobBuilder(mode);
    withVideo(job, h264VideoFor(mode, FIXTURE).setStreamIndex(2));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(500_000);
    job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);

    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(FIXTURE_SEGMENT_COUNT));
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(video(media))
        .satisfies(
            video -> {
              assertThat(video.getCodec()).isEqualTo("h264");
              assertThat(video.getWidth()).isEqualTo(320);
              assertThat(video.getHeight()).isEqualTo(180);
            });
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_UNSPECIFIED", "UNRECOGNIZED"},
      mode = EnumSource.Mode.EXCLUDE)
  @DisplayName("Should upload the second audio track when the job names it")
  void shouldUploadTheSecondAudioTrackWhenTheJobNamesIt(TranscodeMode mode) throws Exception {
    var source = sourceWithTwoAudioTracks();
    var probe = probeExecutor().probe(source, requestBuilder().build()).getResult().getMedia();
    assertThat(probe.getStreamsList())
        .extracting(ProbeStreamInfo::getCodec, ProbeStreamInfo::getSampleRateHz)
        .containsExactly(tuple("h264", 0), tuple("aac", 48_000), tuple("ac3", 44_100));
    var audioCodec = audioModeOf(mode) == AudioMode.AUDIO_MODE_COPY ? "ac3" : "aac";
    var job = variantJobBuilder(mode);
    withVideo(job, h264VideoFor(mode, FIXTURE));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(audioModeOf(mode))
        .setCodec(audioCodec)
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000)
        .setStreamIndex(2);
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(500_000);
    job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);

    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(FIXTURE_SEGMENT_COUNT));
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    // Only the second track holds 44.1 kHz audio, and the AAC encoder keeps the source's rate.
    assertThat(streams(media))
        .filteredOn(stream -> "audio".equals(stream.getCodecType()))
        .singleElement()
        .satisfies(
            audio -> {
              assertThat(audio.getCodec()).isEqualTo(audioCodec);
              assertThat(audio.getSampleRateHz()).isEqualTo(44_100);
            });
  }

  // The source's audio tracks are AAC at 48 kHz, tagged eng, and AC-3 at 44.1 kHz, tagged jpn.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_VIDEO_TRANSCODE"})
  @DisplayName(
      "Should upload the video alone in the variant's segments and each copied track in its own"
          + " rendition's segments when a job of a real source names two copied renditions")
  void shouldUploadTheVideoAloneAndEachCopiedTrackInItsOwnRenditionWhenAJobNamesTwoCopiedRenditions(
      TranscodeMode mode) throws Exception {
    var source = sourceWithTwoAudioTracks();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, copiedRendition("ac3"))
            .setDefaultTrackStreamIndex(1);

    var uploads =
        execute(engine(softwareCapabilities()), root, renditionJob(mode, source, renditions));

    assertThat(uploads.names())
        .containsExactlyInAnyOrderElementsOf(namesOfTheVariantAndRenditions(1, 2));
    var variant = playable(uploads.contentOf(uploadNames(FIXTURE_SEGMENT_COUNT)));
    assertDecodes(variant);
    assertThat(streams(variant)).extracting(ProbeStreamInfo::getCodecType).containsExactly("video");
    assertThat(renditionOf(uploads, 1)).containsExactly("aac,audio,48000,2");
    assertThat(renditionOf(uploads, 2)).containsExactly("ac3,audio,44100,2");
  }

  // The worker reads the second track with ffprobe before FFmpeg starts, as its encode names a
  // layout. Only that track holds 44.1 kHz audio, and the AAC encoder keeps the source's rate.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_AUDIO_TRANSCODE", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should upload a copied rendition beside a rendition encoded in a named layout when a job of"
          + " a real source names both")
  void shouldUploadACopiedRenditionBesideOneEncodedInANamedLayoutWhenAJobNamesBoth(
      TranscodeMode mode) throws Exception {
    var source = sourceWithTwoAudioTracks();
    var stereoAac =
        AudioDecision.newBuilder()
            .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
            .setCodec("aac")
            .setChannels(2)
            .setBitrateBitsPerSecond(128_000)
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(
                2, AudioRendition.newBuilder().setDecision(stereoAac).build())
            .setDefaultTrackStreamIndex(1);

    var uploads =
        execute(engine(softwareCapabilities()), root, renditionJob(mode, source, renditions));

    assertThat(uploads.names())
        .containsExactlyInAnyOrderElementsOf(namesOfTheVariantAndRenditions(1, 2));
    var variant = playable(uploads.contentOf(uploadNames(FIXTURE_SEGMENT_COUNT)));
    assertDecodes(variant);
    assertThat(streams(variant)).extracting(ProbeStreamInfo::getCodecType).containsExactly("video");
    assertThat(renditionOf(uploads, 1)).containsExactly("aac,audio,48000,2");
    assertThat(renditionOf(uploads, 2)).containsExactly("aac,audio,44100,2");
  }

  // The job copies the source's AAC track as the default track and encodes its AC-3 track to AAC.
  // FFmpeg lists the av01 brand in the ftyp box of an output that holds AV1 video, and each
  // rendition's initialization segment must leave that brand out. The scripted control plane keeps
  // only the last upload under a name, so the test also checks that each attempt uploads each
  // rendition's initialization segment once.
  @Test
  @DisplayName(
      "Should upload each rendition's initialization segment once with the same bytes when attempts"
          + " copy the video, encode H.264 at two sizes or AV1, or start at segment 1")
  void
      shouldUploadEachRenditionsInitializationSegmentOnceWithTheSameBytesWhenAttemptsCopyOrEncodeTheVideoOrStartLater()
          throws Exception {
    var source = sourceWithTwoAudioTracks();
    var stereoAac =
        encodedTo("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, renditionWith(stereoAac))
            .setDefaultTrackStreamIndex(1);
    var copy = renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, source, renditions);
    var h264 = renditionJob(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, source, renditions);
    var smallerH264 = h264.toBuilder().setJobAttemptId(toProto(UUID.randomUUID()));
    smallerH264.getVariantBuilder().setWidth(256).setHeight(144).setBitrateBitsPerSecond(300_000);
    var av1 = h264.toBuilder().setJobAttemptId(toProto(UUID.randomUUID()));
    withVideo(av1, forcedSoftwareEncode("av1", TINY_VARIANT_LEVELS.get("av1")));
    av1.getDecisionBuilder().setVideoCodecFamily("av1");
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());

    var fromTheCopy = execute(engine(softwareCapabilities()), root, copy);
    var fromTheOthers =
        Map.of(
            "H.264 at 320x180",
            execute(engine(softwareCapabilities()), root, h264),
            "H.264 at 256x144",
            execute(engine(softwareCapabilities()), root, smallerH264.build()),
            "AV1 at 320x180",
            execute(engine(softwareCapabilities(), launcher), root, av1.build()),
            "H.264 at 320x180 from segment 1",
            execute(engine(softwareCapabilities()), root, attemptFromSegment(h264, 1)));

    assertThat(brandsOf(launcher.outputOf(fromProto(av1.getJobAttemptId()))))
        .as("the brands of FFmpeg's output that holds AV1 video")
        .contains("av01");
    for (var streamIndex : List.of(1, 2)) {
      var name = streamIndex + "/init.mp4";
      var initialization = fromTheCopy.segments().get(name);
      assertThat(fromTheCopy.names()).as("the uploads of the copy").containsOnlyOnce(name);
      assertThat(brandsOf(initialization)).as("the brands of %s", name).doesNotContain("av01");
      fromTheOthers.forEach(
          (variant, uploads) -> {
            assertThat(uploads.names())
                .as("the uploads of the attempt that writes %s", variant)
                .containsOnlyOnce(name);
            assertThat(uploads.segments())
                .as("%s of the attempt that writes %s", name, variant)
                .containsEntry(name, initialization);
          });
    }
  }

  // Returns the major brand and the compatible brands of the ftyp box that opens the media.
  private static List<String> brandsOf(byte[] media) {
    assertThat(new String(media, 4, 4, StandardCharsets.US_ASCII)).isEqualTo("ftyp");
    var size = ByteBuffer.wrap(media, 0, 4).getInt();
    var brands = new ArrayList<>(List.of(new String(media, 8, 4, StandardCharsets.US_ASCII)));
    for (var position = 16; position < size; position += 4) {
      brands.add(new String(media, position, 4, StandardCharsets.US_ASCII));
    }

    return brands;
  }

  @Test
  @DisplayName(
      "Should declare the undetermined language on every rendition's track when the source tags"
          + " its audio tracks with languages")
  void shouldDeclareTheUndeterminedLanguageOnEveryRenditionsTrackWhenTheSourceTagsItsAudioTracks()
      throws Exception {
    var source = sourceWithTwoAudioTracks();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, copiedRendition("ac3"))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, source, renditions);

    var uploads = execute(engine(softwareCapabilities()), root, job);

    assertThat(audioLanguagesOf(source)).containsExactly("eng", "jpn");
    for (var streamIndex : List.of(1, 2)) {
      var rendition = playable(uploads.contentOf(renditionNames(streamIndex)));
      assertThat(audioLanguagesOf(rendition)).containsExactly("und");
    }
  }

  // The first track's tone lasts 7 s and the second's 4 s, beside the fixture's 10 s of video. An
  // AAC frame of 48 kHz lasts 21.3 ms, and Matroska writes a packet's time in whole milliseconds.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_AUDIO_TRANSCODE", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should report where each rendition's track ends, and not where its silence ends, when a job"
          + " of a real source copies one rendition and encodes and pads another")
  void shouldReportWhereEachRenditionsTrackEndsWhenAJobCopiesOneRenditionAndEncodesAndPadsAnother(
      TranscodeMode mode) throws Exception {
    var source = sourceWithAacTracksLasting(7, 4);
    var paddedAac =
        AudioDecision.newBuilder()
            .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
            .setCodec("aac")
            .setChannels(2)
            .setBitrateBitsPerSecond(128_000)
            .setPadWithSilenceToAdvertisedEnd(true);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, renditionWith(paddedAac))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(mode, source, renditions).toBuilder();
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(FIXTURE_SECONDS);

    var completion = executeToCompletion(engine(softwareCapabilities()), root, job.build());

    assertThat(completion.report().getStreamEndsList())
        .extracting(SourceStreamEnd::getStreamIndex)
        .containsExactly(0, 1, 2);
    assertThat(streamEnd(completion, 1))
        .as("the end of the copied track's 7 s")
        .isBetween(Duration.ofMillis(6_999), Duration.ofMillis(7_022));
    assertThat(streamEnd(completion, 2))
        .as("the end of the encoded track's 4 s, before the silence up to 10 s")
        .isBetween(Duration.ofMillis(3_999), Duration.ofMillis(4_022));
  }

  // The video's 10 s end in the variant's segment 1, of four advertised segments of 6 s. The first
  // track's tone ends at 4 s, inside segment 0, and the second's at 20 s, inside segment 3.
  @ParameterizedTest(name = "{0}")
  @MethodSource("renditionsOfATrackThatOutlastsTheVideo")
  @DisplayName(
      "Should list after the variant's last segment the rendition whose track runs on, and not the"
          + " one whose track ended before, when a copy's video ends before the advertised end")
  void shouldListAfterTheLastSegmentTheRenditionWhoseTrackRunsOnWhenACopysVideoEndsEarly(
      TranscodeMode mode, AudioRendition outlasting) throws Exception {
    var source = sourceWithAacTracksLasting(4, 20);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, outlasting)
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(mode, source, renditions).toBuilder();
    job.getExecutionBuilder().setMediaSegmentCount(4);

    var completion = executeToCompletion(engine(softwareCapabilities()), root, job.build());

    assertThat(completion.report().getSourceEndedEarly())
        .isEqualTo(
            SourceEndedEarly.newBuilder()
                .setLastSegmentWithSourceMedia(1)
                .addStreamIndexesWithMediaAfterLastSegment(2)
                .build());
    assertThat(streamEnd(completion, 1))
        .as("the end of the first track's 4 s")
        .isBetween(Duration.ofMillis(3_999), Duration.ofMillis(4_022));
    assertThat(streamEnd(completion, 2))
        .as("the end of the second track's 20 s")
        .isBetween(Duration.ofMillis(19_999), Duration.ofMillis(20_022));
    assertThat(completion.uploads().names())
        .as("each rendition's media segments end with its own track")
        .contains("1/segment0.m4s", "2/segment3.m4s")
        .doesNotContain("1/segment1.m4s", "segment2.m4s");
  }

  // The first track's tone ends at 4 s, inside segment 0, and the second's at 10 s, with the video.
  // The attempt starts at segment 1, at 6 s. A copy reads the source from 6 s, and an encode of the
  // audio reads it from one 6 s period earlier. Neither delivers a sample of the first track from
  // 6 s on.
  @ParameterizedTest(name = "{0}")
  @MethodSource("unpaddedRenditionsOfAShortTrack")
  @DisplayName(
      "Should fail the attempt as a stream without samples, naming the rendition's stream and the"
          + " first segment's start, when an attempt starts after the end of a track that its"
          + " rendition does not pad")
  void shouldFailAsAStreamWithoutSamplesWhenAnAttemptStartsAfterAnUnpaddedRenditionsTrackEnds(
      String name, TranscodeMode mode, AudioRendition first) throws Exception {
    var source = sourceWithAacTracksLasting(4, 10);

    var failed =
        executeProbedJobExpectingFailure(
            engine(softwareCapabilities()), root, fromSegment1(mode, source, first));

    assertThat(failed.failure().getFailure())
        .as(name)
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES);
    assertThat(failed.failure().getStreamsWithoutSamplesList())
        .as(name)
        .containsExactly(streamWithoutSamples(1, Duration.ofSeconds(6)));
  }

  static Stream<Arguments> unpaddedRenditionsOfAShortTrack() {
    return Stream.of(
        Arguments.of(
            "a copied rendition", TranscodeMode.TRANSCODE_MODE_REMUX, copiedRendition("aac")),
        Arguments.of(
            "an AAC rendition that reads the source from one period earlier",
            TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE,
            renditionWith(encodedTo("aac"))));
  }

  @Test
  @DisplayName(
      "Should complete and list the rendition's stream without samples from the first segment's"
          + " start when an attempt starts after the end of a track that its rendition pads")
  void shouldCompleteAndListTheRenditionsStreamWhenAnAttemptStartsAfterAPaddedRenditionsTrackEnds()
      throws Exception {
    var source = sourceWithAacTracksLasting(4, 10);
    var padded = renditionWith(encodedTo("aac").setPadWithSilenceToAdvertisedEnd(true));
    var job = fromSegment1(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, source, padded);

    var completion = executeToCompletion(engine(softwareCapabilities()), root, job);

    assertThat(completion.report().getStreamsWithoutSamplesList())
        .containsExactly(streamWithoutSamples(1, Duration.ofSeconds(6)));
    assertThat(completion.uploads().names())
        .as("the padded rendition's silence in the attempt's segment")
        .contains("1/segment1.m4s");
  }

  // The audio ends at 10 s and the video at 90 s. The attempt starts at segment 5, at 30 s, where
  // an attempt that copies the video seeks. The audio's last packet lies before 30 s.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_AUDIO_TRANSCODE"})
  @DisplayName(
      "Should fail the attempt as a stream without samples, naming the audio's stream and the"
          + " first segment's start, when an attempt starts after the end of a variant's own audio"
          + " that the job does not pad")
  void shouldFailAsAStreamWithoutSamplesWhenAnAttemptStartsAfterTheVariantsUnpaddedAudioEnds(
      TranscodeMode mode) throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var job = seekableSourceJob(source, mode);
    job.getExecutionBuilder()
        .setMediaSegmentCount(AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT)
        .setStartSequenceNumber(AFTER_THE_AUDIOS_END_SEQUENCE_NUMBER);
    job.getDecisionBuilder().getAudioBuilder().setStreamIndex(1);

    var failed =
        executeProbedJobExpectingFailure(
            engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(failed.failure().getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES);
    assertThat(failed.failure().getStreamsWithoutSamplesList())
        .containsExactly(streamWithoutSamples(1, Duration.ofSeconds(30)));
  }

  // The audio ends at 10 s and the video at 90 s. The attempt reads both from its first segment's
  // start, at 0 s, and the worker stops FFmpeg at the advertised end, at 42 s.
  @Test
  @DisplayName(
      "Should complete listing no stream when the worker stops FFmpeg at the advertised end and the"
          + " attempt read every stream from its first segment's start")
  void shouldCompleteListingNoStreamWhenTheWorkerStopsFfmpegAtTheAdvertisedEnd() throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var job = stoppedAtTheAdvertisedEnd(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    var ffmpegs = new CopyOnWriteArrayList<Process>();

    var completion =
        executeToCompletion(
            engine(softwareCapabilities(), capturingTheFfmpegThatReadsTheSource(ffmpegs)),
            source.getParent(),
            job.build());

    assertThat(completion.report().getStreamsWithoutSamplesList()).isEmpty();
    assertThat(completion.report().getStreamEndsList()).isEmpty();
    assertThat(completion.uploads().names())
        .containsExactlyElementsOf(uploadNames(SEGMENTS_BEFORE_THE_STOP));
    assertTheWorkerEndedFfmpegWithSigterm(ffmpegs);
  }

  // The audio ends at 10 s and the video at 90 s. The attempt starts at segment 5, at 30 s, where a
  // copy seeks, and the worker stops FFmpeg at the advertised end, at 42 s. The audio's last packet
  // lies before 30 s.
  @Test
  @DisplayName(
      "Should fail the attempt as a stream without samples when the worker stops FFmpeg at the"
          + " advertised end and the attempt read no sample of its unpadded audio from its first"
          + " segment's start")
  void shouldFailAsAStreamWithoutSamplesWhenTheWorkerStopsFfmpegWithoutASampleOfUnpaddedAudio()
      throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var job = stoppedAtTheAdvertisedEnd(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    job.getExecutionBuilder().setStartSequenceNumber(AFTER_THE_AUDIOS_END_SEQUENCE_NUMBER);
    var ffmpegs = new CopyOnWriteArrayList<Process>();

    var failed =
        executeProbedJobExpectingFailure(
            engine(softwareCapabilities(), capturingTheFfmpegThatReadsTheSource(ffmpegs)),
            source.getParent(),
            job.build());

    assertThat(failed.failure().getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES);
    assertThat(failed.failure().getStreamsWithoutSamplesList())
        .containsExactly(streamWithoutSamples(1, Duration.ofSeconds(30)));
    assertTheWorkerEndedFfmpegWithSigterm(ffmpegs);
  }

  // The attempt starts at segment 2, at 12 s. Its encode reads the audio from one 6 s period
  // earlier, decodes the audio's last 4 s, and pads the audio with silence to the advertised end,
  // at 42 s, where the worker stops FFmpeg.
  @Test
  @DisplayName(
      "Should complete and list the audio's stream when the worker stops FFmpeg at the advertised"
          + " end and the attempt read no sample of its padded audio from its first segment's"
          + " start")
  void shouldCompleteAndListThePaddedAudioWhenTheWorkerStopsFfmpegWithoutASampleOfIt()
      throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var job = stoppedAtTheAdvertisedEnd(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getExecutionBuilder().setStartSequenceNumber(2);
    job.getDecisionBuilder().getAudioBuilder().setPadWithSilenceToAdvertisedEnd(true);
    var ffmpegs = new CopyOnWriteArrayList<Process>();

    var completion =
        executeToCompletion(
            engine(softwareCapabilities(), capturingTheFfmpegThatReadsTheSource(ffmpegs)),
            source.getParent(),
            job.build());

    assertThat(completion.report().getStreamsWithoutSamplesList())
        .containsExactly(streamWithoutSamples(1, Duration.ofSeconds(12)));
    assertThat(completion.report().getStreamEndsList()).isEmpty();
    assertThat(completion.uploads().names()).contains("segment6.m4s");
    assertTheWorkerEndedFfmpegWithSigterm(ffmpegs);
  }

  // A job of the two-track source that names the first track in a rendition, and copies the second
  // as the default track. Its attempt starts at segment 1, of two advertised segments of 6 s.
  private static VariantJob fromSegment1(
      TranscodeMode mode, Path source, AudioRendition firstTrack) {
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, firstTrack)
            .putRenditionsByStreamIndex(2, copiedRendition("aac"))
            .setDefaultTrackStreamIndex(2);
    var job = renditionJob(mode, source, renditions).toBuilder();
    job.getExecutionBuilder().setStartSequenceNumber(1);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(12);
    return job.build();
  }

  static Stream<Arguments> renditionsOfATrackThatOutlastsTheVideo() {
    var encoded =
        AudioDecision.newBuilder()
            .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
            .setCodec("aac")
            .setChannels(2)
            .setBitrateBitsPerSecond(128_000);
    return Stream.of(
        Arguments.of(TranscodeMode.TRANSCODE_MODE_REMUX, copiedRendition("aac")),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditionWith(encoded)));
  }

  // ADR 0094: the server holds the last frame of every video encode that has an advertised end.
  // The fixture's 10 s of video end inside segment 1 of four advertised segments of 6 s, and both
  // tracks' tones last 20 s, into segment 3. Holding the frame must not change either rendition.
  @Test
  @DisplayName(
      "Should deliver every advertised segment, and each rendition's audio as an encode that holds"
          + " no frame delivers it, when an encode that holds its last frame encodes one rendition"
          + " and copies another")
  void shouldDeliverEveryAdvertisedSegmentWhenAnEncodeThatHoldsItsLastFrameEncodesARendition()
      throws Exception {
    var source = sourceWithAacTracksLasting(20, 20);
    var paddedStereoAac =
        encodedTo("aac")
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)
            .setPadWithSilenceToAdvertisedEnd(true);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, renditionWith(paddedStereoAac))
            .setDefaultTrackStreamIndex(1);
    var job =
        renditionJob(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, source, renditions).toBuilder();
    job.getExecutionBuilder().setMediaSegmentCount(4);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(24);
    var held = job.clone();
    held.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);

    var heldUploads = execute(engine(softwareCapabilities()), root, held.build());
    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    assertThat(heldUploads.names())
        .as("the held pictures up to the advertised end")
        .containsAll(uploadNames(4));
    for (var streamIndex : List.of(1, 2)) {
      var names = uploadNames(4).stream().map(name -> streamIndex + "/" + name).toList();
      assertThat(decodedAudio(heldUploads.contentOf(names)))
          .as("the decoded audio of the held encode's rendition of stream %d", streamIndex)
          .isNotEmpty()
          .isEqualTo(decodedAudio(uploads.contentOf(names)));
    }
  }

  // The first segment after the video's end needs one period of held pictures and of each
  // rendition's audio, so FFmpeg must not encode the audio after that segment first. The order of
  // the fragments that FFmpeg wrote shows how far FFmpeg had encoded the audio when it wrote that
  // segment's first picture, at any pace of the worker's uploads. The fixture's 10 s of video end
  // inside segment 1, and both tracks' tones last 120 s.
  @ParameterizedTest(name = "{0}")
  @MethodSource("renditionsBesideAnEncodeThatNamesNoLayout")
  @DisplayName(
      "Should write the first picture of the segment after the video's end before encoding the"
          + " audio after it when an encode that holds its last frame encodes a rendition that"
          + " names no layout")
  void shouldWriteTheFirstHeldSegmentsPictureBeforeTheAudioAfterItWhenAHeldEncodeNamesNoLayout(
      AudioRendition firstTrack) throws Exception {
    var source = sourceWithAacTracksLasting(120, 120);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, firstTrack)
            .putRenditionsByStreamIndex(2, renditionWith(encodedTo("aac")))
            .setDefaultTrackStreamIndex(1);
    var job =
        renditionJob(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, source, renditions).toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getExecutionBuilder().setMediaSegmentCount(20);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(120);
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());

    execute(engine(softwareCapabilities(), launcher), root, job.build());

    var written = Mp4Samples.read(launcher.outputOf(fromProto(job.getJobAttemptId())));
    assertThat(audioEndWrittenWithTheFirstPictureFrom(written, Duration.ofSeconds(12)))
        .as("the end of the audio that FFmpeg wrote up to segment 2's first picture, of 120 s")
        .hasValueSatisfying(end -> assertThat(end).isLessThan(Duration.ofSeconds(60)));
  }

  static Stream<Arguments> renditionsBesideAnEncodeThatNamesNoLayout() {
    return Stream.of(
        Arguments.of(Named.of("beside a copy", copiedRendition("aac"))),
        Arguments.of(Named.of("beside an encode in a named layout", renditionWith(stereo("aac")))));
  }

  // ADR 0094: an attempt that starts at a later segment, as after a seek, holds the last frame as
  // the attempt from segment 0 does. The source's video ends inside segment 10, and both of its
  // tracks run on through segment 13, the last, so the source has media in every segment.
  @ParameterizedTest(name = "from segment {0}")
  @ValueSource(
      ints = {
        VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT,
        VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + 1
      })
  @DisplayName(
      "Should upload every advertised segment from the attempt's first, each opening at a keyframe"
          + " with one period of video and each rendition's with only its own interval's audio,"
          + " and report no early end, when an encode that holds its last frame encodes renditions"
          + " from a later segment")
  void shouldUploadEverySegmentAndReportNoEarlyEndWhenAHeldEncodeEncodesRenditionsFromALaterSegment(
      int startSequenceNumber) throws Exception {
    var source = videoEndsBeforeTwoAudioTracksSource();
    var segmentCount = VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT;
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(
                1, renditionWith(stereo("aac").setPadWithSilenceToAdvertisedEnd(true)))
            .putRenditionsByStreamIndex(
                2, renditionWith(stereo("ac3").setPadWithSilenceToAdvertisedEnd(true)))
            .setDefaultTrackStreamIndex(1);
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().setAudioRenditions(renditions);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getExecutionBuilder()
        .setMediaSegmentCount(segmentCount)
        .setStartSequenceNumber(startSequenceNumber)
        .getAdvertisedEndBuilder()
        .setSeconds(segmentCount * 6L);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().hasSourceEndedEarly()).isFalse();
    var uploads = completion.uploads();
    var delivered =
        uploadNames(segmentCount).stream()
            .filter(name -> !name.startsWith("segment") || numberOf(name) >= startSequenceNumber)
            .toList();
    assertThat(uploads.names())
        .containsExactlyInAnyOrderElementsOf(
            Stream.of("", "1/", "2/")
                .flatMap(track -> delivered.stream().map(name -> track + name))
                .toList());
    for (var number = startSequenceNumber; number < segmentCount; number++) {
      var movie = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", segmentName(number))));
      var video = movie.samplesOf(movie.videoTrack());
      assertThat(video).as("segment %d's video", number).hasSize(FRAMES_IN_A_PERIOD);
      assertThat(video.getFirst().isSync()).as("segment %d opens at a keyframe", number).isTrue();
      assertTheHeldSegmentsAudioOf(uploads, 1, number);
      assertTheHeldSegmentsAudioOf(uploads, 2, number);
    }
  }

  // The rendition's audio of a held segment starts inside the segment's interval, and after the
  // video's end the segment holds one period of it.
  private static void assertTheHeldSegmentsAudioOf(
      MediaUploads uploads, int streamIndex, int number) {
    var track = streamIndex + "/";
    var movie =
        Mp4Samples.read(
            uploads.contentOf(List.of(track + "init.mp4", track + segmentName(number))));
    var audio = movie.samplesOf(movie.audioTrack());
    var interval = AudioInterval.ofDeliveredSegment(number, SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS);
    assertThat(audio)
        .as("stream %d's audio of segment %d starts inside its interval", streamIndex, number)
        .isNotEmpty()
        .allMatch(sample -> interval.holds(sample.presentationTime()));
    if (number <= VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT) {
      return;
    }

    assertThat(audio.stream().mapToLong(Mp4Samples.Sample::duration).sum())
        .as("stream %d's segment %d holds one period of audio", streamIndex, number)
        .isGreaterThan(SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS - LONGEST_AUDIO_FRAME_TICKS)
        .isLessThanOrEqualTo(SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS + LONGEST_AUDIO_FRAME_TICKS);
  }

  // The latest end among the audio samples of the fragments that FFmpeg wrote up to the first
  // fragment that holds a picture presented at or after the time, that fragment included. Empty
  // when FFmpeg wrote no such picture, or no audio up to it.
  private static Optional<Duration> audioEndWrittenWithTheFirstPictureFrom(
      Mp4Samples.Movie output, Duration time) {
    var written = new ArrayList<Mp4Samples.Sample>();
    for (var fragment : output.fragments()) {
      written.addAll(fragment.samples());
      var holdsThePicture =
          fragment.samples().stream()
              .filter(sample -> trackOf(output, sample).isVideo())
              .anyMatch(sample -> startOf(output, sample).compareTo(time) >= 0);
      if (holdsThePicture) {
        return written.stream()
            .filter(sample -> trackOf(output, sample).isAudio())
            .map(sample -> endOf(output, sample))
            .max(Comparator.naturalOrder());
      }
    }

    return Optional.empty();
  }

  private static Duration startOf(Mp4Samples.Movie output, Mp4Samples.Sample sample) {
    return timeOf(sample.presentationTime(), trackOf(output, sample));
  }

  private static Duration endOf(Mp4Samples.Movie output, Mp4Samples.Sample sample) {
    return timeOf(sample.presentationTime() + sample.duration(), trackOf(output, sample));
  }

  private static Mp4Samples.Track trackOf(Mp4Samples.Movie output, Mp4Samples.Sample sample) {
    return output.tracks().get(sample.trackId());
  }

  private static Duration timeOf(long ticks, Mp4Samples.Track track) {
    return Duration.ofNanos(
        Math.multiplyExact(ticks, Duration.ofSeconds(1).toNanos()) / track.timescale());
  }

  // The video and eleven tracks are twelve streams, so the framecrc names its last two streams by
  // an index of two digits. The tone of the track at stream index n lasts n seconds.
  @Test
  @DisplayName(
      "Should report where each of eleven renditions' tracks ends when the framecrc of a real"
          + " source's job holds more than ten streams")
  void shouldReportWhereEachOfElevenRenditionsTracksEndsWhenTheFramecrcHoldsMoreThanTenStreams()
      throws Exception {
    var source = sourceWithAacTracksLasting(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
    var renditions = AudioRenditions.newBuilder().setDefaultTrackStreamIndex(1);
    IntStream.rangeClosed(1, 11)
        .forEach(
            streamIndex ->
                renditions.putRenditionsByStreamIndex(streamIndex, copiedRendition("aac")));
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, source, renditions);

    var completion = executeToCompletion(engine(softwareCapabilities()), root, job);

    assertThat(completion.report().getStreamEndsList())
        .extracting(SourceStreamEnd::getStreamIndex)
        .containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
    for (var streamIndex = 1; streamIndex <= 11; streamIndex++) {
      assertThat(streamEnd(completion, streamIndex))
          .as("the end of the track at stream index %d", streamIndex)
          .isBetween(
              Duration.ofMillis(streamIndex * 1_000L - 1),
              Duration.ofMillis(streamIndex * 1_000L + 22));
    }
  }

  @Test
  @DisplayName(
      "Should give each copied rendition's samples the decode times of the attempt from segment 0,"
          + " on the grid that counts from the track's first packet, when a second attempt starts"
          + " at a later segment")
  void shouldGiveEachCopiedRenditionsSamplesTheFirstAttemptsDecodeTimesWhenAnAttemptStartsLater()
      throws Exception {
    var source = sourceWithTwoAudioTracksOnMillisecondTimes();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, copiedRendition("ac3"))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, source, renditions);
    var uploads = execute(engine(softwareCapabilities()), root, job);
    var replacement = job.toBuilder().setJobAttemptId(toProto(UUID.randomUUID()));
    replacement.getExecutionBuilder().setStartSequenceNumber(1);

    var replacementUploads = execute(engine(softwareCapabilities()), root, replacement.build());

    for (var streamIndex : List.of(1, 2)) {
      assertThat(renditionSamplesOf(replacementUploads, streamIndex, 1))
          .as("stream %d's samples of segment 1", streamIndex)
          .isNotEmpty()
          .containsExactlyElementsOf(renditionSamplesOf(uploads, streamIndex, 1));
    }

    var firstAacSample = firstSampleOf(source, 1, 48_000);
    assertThat(Math.floorMod(firstAacSample, 1_024))
        .as("the AAC track's first packet lies off the grid of 1,024 samples that counts from zero")
        .isNotZero();
    assertThat(renditionSamplesOf(uploads, 1, 0))
        .as("the AAC samples count whole frames of 1,024 samples from the first packet")
        .isNotEmpty()
        .allMatch(sample -> Math.floorMod(sample.decodeTime() - firstAacSample, 1_024) == 0);
    var firstAc3Sample = firstSampleOf(source, 2, 44_100);
    assertThat(renditionSamplesOf(uploads, 2, 0))
        .as("the AC-3 samples count whole frames of 1,536 samples from the first packet")
        .isNotEmpty()
        .allMatch(sample -> Math.floorMod(sample.decodeTime() - firstAc3Sample, 1_536) == 0);
  }

  // FFmpeg starts an MPEG-TS input's timeline at the earliest start among the streams that its
  // command uses, not at the container's start time. The job uses the video and stream 1.
  @Test
  @DisplayName(
      "Should leave a copied rendition's samples where FFmpeg writes them when an unused stream of"
          + " an MPEG-TS source starts before the streams that the job uses")
  void shouldLeaveACopiedRenditionsSamplesWhereFfmpegWritesThemWhenAnUnusedStreamStartsFirst()
      throws Exception {
    var source = mpegTsWhoseUnusedAudioStartsFirst();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, source, renditions);

    var uploads = execute(engine(softwareCapabilities()), root, job);

    var written = firstAudioSampleThatFfmpegWrites(source);
    var fromTheContainersStart =
        firstSampleOf(source, 1, 48_000) - containerStartOf(source, 48_000);
    assertThat(Math.floorMod(written - fromTheContainersStart, 1_024))
        .as("the first packet's time from the container's start lies off the samples FFmpeg writes")
        .isNotZero();
    assertThat(renditionSamplesOf(uploads, 1, 0))
        .as("the samples count whole frames of 1,024 samples from the first sample FFmpeg writes")
        .isNotEmpty()
        .allMatch(sample -> Math.floorMod(sample.decodeTime() - written, 1_024) == 0);
  }

  // Stream 2's tone starts at zero and holds 44.1 kHz audio, which every encoder here keeps but
  // libopus, whose output holds 48 kHz. A frame length counts samples of the encoder's output, and
  // a FLAC frame lasts a twentieth of a second. A rendition drops the frames that start before
  // zero. The attempt from segment 2 seeks its audio to 3 s.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"aac, 1024", "ac3, 1536", "eac3, 1536", "flac, 2205", "alac, 4096", "libopus, 960"})
  @DisplayName(
      "Should start every frame of an encoded rendition on the copied default track's grid when an"
          + " attempt starts at segment 0 or later")
  void
      shouldStartEveryFrameOfAnEncodedRenditionOnTheCopiedDefaultTracksGridWhenAnAttemptStartsAtSegment0OrLater(
          String codec, int frameSamples) throws Exception {
    var source = sourceWithTwoAudioTracksOnMillisecondTimes();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, renditionWith(encodedTo(codec)))
            .setDefaultTrackStreamIndex(1);
    var job =
        inSegmentsOf3Seconds(
            renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, source, renditions));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    var rate = renditionRateOf(uploads, 2);
    var grid = new FrameGrid(firstKeptAacSampleOf(source, rate), frameSamples);
    assertThat(Math.floorMod(grid.origin(), frameSamples))
        .as("the default track's first kept packet lies off the grid that counts from zero")
        .isNotZero();
    assertEveryFrameStartsOnTheGrid(uploads, 2, grid);
    assertThat(renditionSamplesOf(uploads, 2, 0))
        .as("each frame of segment 0 lasts the encoder's frame length")
        .allMatch(sample -> sample.duration() == frameSamples);
    assertThat(frameStartsOf(laterUploads, 2, 2))
        .as("the frames of segment 2 that the attempt from segment 2 writes")
        .isNotEmpty()
        .containsExactlyElementsOf(frameStartsOf(uploads, 2, 2));
    assertThat(frameStartsOf(uploads, 2, 0).getFirst())
        .as("the first frame that a rendition keeps starts at the first grid point from zero on")
        .isEqualTo(grid.firstPointAtOrAfter(0));
  }

  // The job uses every stream of the MPEG-TS source, so FFmpeg starts the source's timeline at
  // the start of stream 2, which starts first. Stream 1, the default track, starts 120 ms later.
  @Test
  @DisplayName(
      "Should start every encoded rendition's frames on the grid of the default track's probed"
          + " start when a job encodes the default track")
  void
      shouldStartEveryEncodedRenditionsFramesOnTheGridOfTheDefaultTracksProbedStartWhenAJobEncodesTheDefaultTrack()
          throws Exception {
    var source = mpegTsWhoseUnusedAudioStartsFirst();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, renditionWith(encodedTo("aac")))
            .putRenditionsByStreamIndex(2, renditionWith(encodedTo("ac3")))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, source, renditions);
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 1));

    var origin = probedStartOf(source, 1, 48_000);
    assertThat(Math.floorMod(origin, 1_024))
        .as("the default track's probed start lies off the grid that counts from zero")
        .isNotZero();
    assertThat(frameStartsOf(uploads, 1, 0))
        .as("a frame of the default track's encode starts at the track's probed start")
        .contains(origin);
    assertEveryFrameStartsOnTheGrid(uploads, 1, new FrameGrid(origin, 1_024));
    assertEveryFrameStartsOnTheGrid(uploads, 2, new FrameGrid(origin, 1_536));
    for (var streamIndex : List.of(1, 2)) {
      assertThat(frameStartsOf(laterUploads, streamIndex, 1))
          .as("stream %d's frames of segment 1 that the attempt from segment 1 writes", streamIndex)
          .isNotEmpty()
          .containsExactlyElementsOf(frameStartsOf(uploads, streamIndex, 1));
    }
  }

  // The second track is the counted source's audio, 0.5 s late: its sample n holds n + 1, and
  // digital silence is 0. A FLAC encode in a named layout codes 2,400 samples a frame at 48 kHz
  // and keeps every sample's value. FLAC codes the source's 4,608 samples a frame, 96 ms, so
  // Matroska's whole milliseconds hold every packet's time exactly.
  @Test
  @DisplayName(
      "Should deliver silence and then every source sample at its own time when an encoded"
          + " rendition's track starts between two grid points")
  void
      shouldDeliverSilenceAndThenEverySourceSampleAtItsOwnTimeWhenAnEncodedRenditionsTrackStartsBetweenTwoGridPoints()
          throws Exception {
    var source =
        sourceWhoseSecondTrackStartsLate(
            countedAudioInput(LATE_TRACK_SAMPLES),
            List.of("-c:a:1", "flac", "-sample_fmt:a:1", "s32"));
    var job = inSegmentsOf3Seconds(lateTrackJob(source, monoFlac()));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    var grid =
        new FrameGrid(
            firstKeptAacSampleOf(source, COUNTED_AUDIO_SAMPLE_RATE), FLAC_FRAME_SAMPLES_AT_48_KHZ);
    var trackStart = Math.toIntExact(probedStartOf(source, 2, COUNTED_AUDIO_SAMPLE_RATE));
    var firstFrame = Math.toIntExact(grid.lastPointAtOrBefore(trackStart));
    assertThat(firstFrame).as("the grid point before the track's start").isLessThan(trackStart);
    assertEveryFrameStartsOnTheGrid(uploads, 2, grid);
    var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploadsOfRendition(uploads, 2))));
    assertThat(delivered.firstTime()).as("the first delivered sample").isEqualTo(firstFrame);
    assertThat(delivered.silentSamples(firstFrame, trackStart))
        .as("the samples from the first frame's start to the track's start")
        .isEqualTo(new SilentSamples(trackStart - firstFrame, 0, 0));
    assertThat(delivered.startingAt(trackStart).sourceSamples(0, LATE_TRACK_SAMPLES))
        .as("the source's samples, counted from the track's start")
        .isEqualTo(new SourceSamples(LATE_TRACK_SAMPLES, 0, 0));
    assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();

    assertThat(frameStartsOf(laterUploads, 2, 2))
        .as("the frames of segment 2 that the attempt from segment 2 writes")
        .isNotEmpty()
        .containsExactlyElementsOf(frameStartsOf(uploads, 2, 2));
    var laterDelivered =
        DeliveredAudio.of(playable(laterUploads.contentOf(uploadsOfRendition(laterUploads, 2))))
            .startingAt(trackStart);
    assertThat(laterDelivered.sourceSamples(laterDelivered.firstTime(), LATE_TRACK_SAMPLES))
        .as("the source's samples that the attempt from segment 2 delivers")
        .isEqualTo(new SourceSamples(LATE_TRACK_SAMPLES - laterDelivered.firstTime(), 0, 0));
  }

  // The second track is the counted source's audio over the fixture's 10 s, as 32-bit FLAC: its
  // sample n holds n + 1. FFmpeg's Matroska muxer writes the copied AAC default track's first
  // packet, which holds the AAC encoder's priming, 21 ms before zero. Every attempt drops that
  // packet, so the AAC rendition's first kept packet starts 16 samples after zero. A FLAC encode in
  // a named layout codes 2,400 samples a frame at 48 kHz. The attempts from segments 1, 2 and 3
  // seek to 0 s, 3 s and 6 s.
  @Test
  @DisplayName(
      "Should deliver every source sample from the copied default track's first kept packet on, in"
          + " every attempt, when an encoded rendition's track starts with the source")
  void
      shouldDeliverEverySourceSampleFromTheDefaultTracksFirstKeptPacketOnWhenAnEncodedTrackStartsWithTheSource()
          throws Exception {
    var source =
        sourceWhoseSecondTrackTakesTimes(
            "PTS",
            countedAudioInput(FIXTURE_SAMPLES),
            List.of("-c:a:1", "flac", "-sample_fmt:a:1", "s32"));
    var job = inSegmentsOf3Seconds(lateTrackJob(source, monoFlac()));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var firstKept = Math.toIntExact(firstKeptAacSampleOf(source, COUNTED_AUDIO_SAMPLE_RATE));
    assertThat(firstSampleOf(source, 1, COUNTED_AUDIO_SAMPLE_RATE))
        .as("the copied track's first packet")
        .isNegative();
    assertThat(renditionSamplesOf(uploads, 1, 0).getFirst().decodeTime())
        .as("the copied rendition's first packet")
        .isEqualTo(firstKept);
    var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploadsOfRendition(uploads, 2))));
    assertThat(delivered.sourceSamples(0, FIXTURE_SAMPLES))
        .as("the source's samples that the attempt from the start delivers")
        .isEqualTo(new SourceSamples(FIXTURE_SAMPLES - firstKept, firstKept, 0));
    assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();
    for (var sequenceNumber : List.of(1, 2, 3)) {
      var later =
          execute(engine(softwareCapabilities()), root, attemptFromSegment(job, sequenceNumber));
      var joined = DeliveredAudio.of(playable(joinedAt(uploads, later, sequenceNumber)));
      assertThat(joined.sourceSamples(0, FIXTURE_SAMPLES))
          .as("the source's samples after the attempt from segment %d", sequenceNumber)
          .isEqualTo(new SourceSamples(FIXTURE_SAMPLES - firstKept, firstKept, 0));
      assertThat(joined.deliveredTwice())
          .as("times that two samples share after the attempt from segment %d", sequenceNumber)
          .isZero();
    }
  }

  // FFmpeg's E-AC-3 encoder codes one audio block, 256 samples, a frame at 6,144 kb/s, and its
  // first frame starts one block before zero. Matroska keeps that time as -5 ms. FFmpeg's MP4 muxer
  // groups six such frames into each sample of the copy. Every attempt drops the copy's first
  // sample, which starts before zero, so the copy's first kept sample starts 1,536 samples after
  // the copy's first frame.
  @Test
  @DisplayName(
      "Should start every frame of an encoded rendition on the grid from the copied default track's"
          + " first kept sample when the copied track is E-AC-3 in frames of one audio block")
  void
      shouldStartEveryFrameOfAnEncodeOnTheGridFromTheCopiesFirstKeptSampleWhenTheCopiedDefaultIsEac3InFramesOfOneBlock()
          throws Exception {
    var source = sourceWithAnEac3DefaultTrackInFramesOfOneBlock();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("eac3"))
            .putRenditionsByStreamIndex(2, renditionWith(encodedTo("aac")))
            .setDefaultTrackStreamIndex(1);
    var job =
        inSegmentsOf3Seconds(
            renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, source, renditions));

    var uploads = execute(engine(softwareCapabilities()), root, job);

    var firstKept = renditionSamplesOf(uploads, 1, 0).getFirst().decodeTime();
    assertThat(firstKept)
        .as("the copy's first kept sample, one sample of six blocks after the copy's first frame")
        .isEqualTo(firstSampleOf(source, 1, 48_000) + 1_536);
    var grid = new FrameGrid(firstKept, 1_024);
    assertThat(Math.floorMod(grid.origin(), 1_024))
        .as("the copy's first kept sample lies off the grid that counts from zero")
        .isNotZero();
    assertEveryFrameStartsOnTheGrid(uploads, 2, grid);
  }

  // Returns a source with the fixture's video, a 48 kHz stereo tone as E-AC-3 at 6,144 kb/s, and a
  // 660 Hz tone as FLAC.
  private Path sourceWithAnEac3DefaultTrackInFramesOfOneBlock() throws Exception {
    copyMedia();
    var source = root.resolve("eac3-in-frames-of-one-block.mkv");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=10",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=660:sample_rate=48000:duration=10",
            "-map",
            "0:v:0",
            "-map",
            "1:a:0",
            "-map",
            "2:a:0",
            "-c:v",
            "copy",
            "-c:a:0",
            "eac3",
            "-ac:a:0",
            "2",
            "-b:a:0",
            "6144k",
            "-c:a:1",
            "flac"),
        source);
    return source;
  }

  // Returns stream 2's rendition as the server serves it after a replacement attempt: the first
  // attempt's initialization segment and media segments up to the replacement's first segment,
  // and then the replacement's media segments.
  private static byte[] joinedAt(MediaUploads first, MediaUploads replacement, int sequenceNumber) {
    var before =
        Stream.concat(
                Stream.of("2/init.mp4"),
                IntStream.range(0, sequenceNumber)
                    .mapToObj(number -> "2/segment" + number + ".m4s"))
            .toList();
    var after =
        uploadsOfRendition(replacement, 2).stream()
            .filter(name -> !name.endsWith("/init.mp4"))
            .toList();
    var joined = new ByteArrayOutputStream();
    joined.writeBytes(first.contentOf(before));
    joined.writeBytes(replacement.contentOf(after));
    return joined.toByteArray();
  }

  // The second track is a 660 Hz tone, late by the case's offset, in the case's codec. AAC codes
  // without perceptual noise substitution, whose decoder draws noise that differs from one FFmpeg
  // process to the next. Matroska's whole milliseconds hold the times of only some of the track's
  // frames exactly. The attempt from segment 2 seeks to 3 s, and FFmpeg's decode of the track from
  // there ends a frame where its decode from the start ends none.
  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksWhosePacketTimesTheSourceRounds")
  @DisplayName(
      "Should deliver each sample of a track at the time that the attempt from the start delivers"
          + " it when a later attempt seeks to a packet whose time the source rounds")
  void
      shouldDeliverEachSampleOfATrackWhereTheAttemptFromTheStartDoesWhenALaterAttemptSeeksToARoundedPacket(
          String name, String lateBy, List<String> codec) throws Exception {
    var source =
        sourceWhoseSecondTrackTakesTimes(
            "PTS+" + lateBy + "/TB", toneInput(COUNTED_AUDIO_SAMPLE_RATE), codec);
    var job = inSegmentsOf3Seconds(lateTrackJob(source, monoFlac()));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    var decodedFromTheStart = frameEndsOfTheLateTracksDecode(source, List.of());
    assertThat(frameEndsOfTheLateTracksDecode(source, List.of("-ss", "3")))
        .as("%s: the frame ends of the track's decode after a seek to 3 s", name)
        .isNotEmpty()
        .anyMatch(end -> !decodedFromTheStart.contains(end));
    var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploadsOfRendition(uploads, 2))));
    var laterDelivered =
        DeliveredAudio.of(playable(laterUploads.contentOf(uploadsOfRendition(laterUploads, 2))));
    var from = laterDelivered.firstTime();
    var until = laterDelivered.endTime();
    assertThat(laterDelivered.samplesBeside(delivered, from, until))
        .as(
            "%s: the samples of the attempt from segment 2 beside those of the attempt from the"
                + " start",
            name)
        .isEqualTo(new AttemptSamples(until - from, 0, 0));
  }

  // A track 0.5123 s late starts between two of Matroska's milliseconds. Opus's first frame lacks
  // the 312 samples of the encoder's delay. An Opus track that starts with the source holds its
  // first packet 6.5 ms before zero, and a seek to 3 s then decodes every frame 48 samples off the
  // decode from the start. A seek decodes a later Opus track's frames where the decode from the
  // start does.
  private static Stream<Arguments> tracksWhosePacketTimesTheSourceRounds() {
    var aac = List.of("-c:a:1", "aac", "-aac_pns:a:1", "0");
    return Stream.of(
        Arguments.of("AAC", "0.5", aac),
        Arguments.of("AAC that starts between two ticks", "0.5123", aac),
        Arguments.of("Opus that starts with the source", "0", List.of("-c:a:1", "libopus")),
        Arguments.of("16-bit PCM", "0.5", List.of("-c:a:1", "pcm_s16le")),
        Arguments.of("DTS", "0.5", List.of("-c:a:1", "dca", "-strict:a:1", "-2")));
  }

  // The source's second track is a 660 Hz tone that libopus coded, and the job copies the track.
  // libopus primes 312 samples, so the track's first packet starts 312 samples before the tone. A
  // track that starts with the source holds that packet before zero, where every attempt drops the
  // packet. A track that starts 0.5 s late holds the packet in segment 0.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"starts with the source, 0, 0", "starts 0.5 s late, 0.5, 312"})
  @DisplayName(
      "Should start the decode after the first kept packet's priming, and write the same"
          + " initialization segment in a later attempt, when a rendition copies Opus")
  void
      shouldStartTheDecodeAfterTheFirstKeptPacketsPrimingAndWriteOneInitializationSegmentWhenARenditionCopiesOpus(
          String name, String lateBy, int primingSamples) throws Exception {
    var source =
        sourceWhoseSecondTrackTakesTimes(
            "PTS+" + lateBy + "/TB",
            toneInput(COUNTED_AUDIO_SAMPLE_RATE),
            List.of("-c:a:1", "libopus"));
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, copiedRendition("opus"))
            .setDefaultTrackStreamIndex(1);
    var job =
        inSegmentsOf3Seconds(renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, source, renditions));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    var firstPacket = renditionSamplesOf(uploads, 2, 0).getFirst().decodeTime();
    assertThat(firstDecodedSampleOf(playable(uploads.contentOf(uploadsOfRendition(uploads, 2)))))
        .as("%s: the time of the first decoded sample", name)
        .isEqualTo(firstPacket + primingSamples);
    assertThat(laterUploads.contentOf(List.of("2/init.mp4")))
        .as("%s: the initialization segment of the attempt from segment 2", name)
        .isEqualTo(uploads.contentOf(List.of("2/init.mp4")));
  }

  // Each source's Opus track starts with packets before zero. Every attempt drops those packets,
  // and the copy keeps the rest of the PreSkip. The test reads the source's decode from the Ogg
  // stream that it muxed, because Matroska keeps the packets' times in whole milliseconds.
  @ParameterizedTest(name = "{0}")
  @MethodSource("opusTracksFromBeforeZero")
  @DisplayName(
      "Should start the decode where the source's decode starts when a copied Opus track's first"
          + " packets start before zero")
  void
      shouldStartTheDecodeWhereTheSourcesDecodeStartsWhenACopiedOpusTracksFirstPacketsStartBeforeZero(
          String name, OggOpusRewrite rewrite, long firstPacket, long decodeStart)
          throws Exception {
    var source = sourceWithOpusTrackRewrittenAs(rewrite);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, copiedRendition("opus"))
            .setDefaultTrackStreamIndex(1);
    var job =
        inSegmentsOf3Seconds(renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, source, renditions));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    assertThat(firstSampleOf(source, 2, 48_000))
        .as("%s: the source's first Opus packet", name)
        .isEqualTo(firstPacket);
    assertThat(firstDecodedSampleOf(root.resolve("tone.ogg")))
        .as("%s: the time of the source's first decoded Opus sample", name)
        .isEqualTo(decodeStart);
    assertThat(firstDecodedSampleOf(playable(uploads.contentOf(uploadsOfRendition(uploads, 2)))))
        .as("%s: the time of the rendition's first decoded sample", name)
        .isEqualTo(decodeStart);
    assertThat(laterUploads.contentOf(List.of("2/init.mp4")))
        .as("%s: the initialization segment of the attempt from segment 2", name)
        .isEqualTo(uploads.contentOf(List.of("2/init.mp4")));
  }

  // FFmpeg times an Ogg packet by its granule position less the PreSkip. libopus codes the tone in
  // packets of 960 samples. A granule shift of 2,880 or 4,800 then starts the first packet at -960.
  // The third source's first packet holds 240 samples, 720 fewer, and its granule positions fall by
  // 648 samples. Its first packet then starts at 72 - 312 = -240.
  private static Stream<Arguments> opusTracksFromBeforeZero() {
    return Stream.of(
        Arguments.of(
            "a PreSkip of 3,840 that outlasts the first packet",
            new OggOpusRewrite(3_840, 2_880, false),
            -960,
            2_880),
        Arguments.of(
            "a PreSkip of 5,760 that outlasts the first 6 packets",
            new OggOpusRewrite(5_760, 4_800, false),
            -960,
            4_800),
        Arguments.of(
            "a first packet of 240 samples before packets of 960",
            new OggOpusRewrite(312, -648, true),
            -240,
            72));
  }

  // Returns the time of the media's first decoded audio sample, in samples at 48 kHz. The decoder
  // gives its first frame the time of the first sample that it keeps after the track's pre-skip.
  private static long firstDecodedSampleOf(Path media) throws Exception {
    assertThat(
            ffprobe(List.of("-select_streams", "a:0", "-show_entries", "stream=time_base"), media))
        .as("the time base of the media's audio")
        .isEqualTo("1/48000");
    var frames = ffprobe(List.of("-select_streams", "a:0", "-show_entries", "frame=pts"), media);
    return Long.parseLong(frames.lines().findFirst().orElseThrow().split(",")[0]);
  }

  // The second track is the counted source's audio, 0.5 s late, as 24-bit ALAC. ALAC codes 4,096
  // samples a frame, 85 1/3 ms at 48 kHz, so Matroska's whole milliseconds hold only every third
  // packet's time exactly. The attempt from segment 3 seeks to 6 s, and the first packet of the
  // track that it reads holds a time that Matroska rounded.
  @Test
  @DisplayName(
      "Should deliver every source sample at its own time when an attempt seeks to a packet whose"
          + " time the source rounds")
  void
      shouldDeliverEverySourceSampleAtItsOwnTimeWhenAnAttemptSeeksToAPacketWhoseTimeTheSourceRounds()
          throws Exception {
    var source =
        sourceWhoseSecondTrackStartsLate(
            countedAudioInput(LATE_TRACK_SAMPLES),
            List.of("-c:a:1", "alac", "-sample_fmt:a:1", "s32p"));
    var job = inSegmentsOf3Seconds(lateTrackJob(source, monoFlac()));

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 3));

    var trackStart = probedStartOf(source, 2, COUNTED_AUDIO_SAMPLE_RATE);
    assertThat(
            Math.floorMod(firstLateTrackPacketReadFrom(source, 6) - trackStart, ALAC_FRAME_SAMPLES))
        .as(
            "how far the first packet of the track that a seek to 6 s reads lies off its frame grid")
        .isNotZero();
    var laterDelivered =
        DeliveredAudio.of(playable(laterUploads.contentOf(uploadsOfRendition(laterUploads, 2))))
            .startingAt(Math.toIntExact(trackStart));
    assertThat(laterDelivered.sourceSamples(laterDelivered.firstTime(), LATE_TRACK_SAMPLES))
        .as("the source's samples that the attempt from segment 3 delivers")
        .isEqualTo(new SourceSamples(LATE_TRACK_SAMPLES - laterDelivered.firstTime(), 0, 0));
  }

  // The second track is the counted source's audio, 0.5 s late, as FLAC. Matroska's whole
  // milliseconds hold the time of each FLAC frame of 4,608 samples, 96 ms, exactly. The track's
  // times jump 20 ms at the start of its ninth frame, past the eight frames that the worker reads.
  // The frames after the jump start 960 samples off the frames that the worker read, farther than
  // a tick and a sample.
  @Test
  @DisplayName(
      "Should deliver every source sample at its own time when the track's times jump farther than"
          + " a tick and a sample off the frames that the worker read")
  void
      shouldDeliverEverySourceSampleAtItsOwnTimeWhenTheTracksTimesJumpOffTheFramesThatTheWorkerRead()
          throws Exception {
    var jump =
        "'PTS+0.5/TB+if(gte(N,%d),%d/SR/TB,0)'".formatted(SAMPLES_BEFORE_THE_JUMP, JUMP_SAMPLES);
    var source =
        sourceWhoseSecondTrackTakesTimes(
            jump,
            countedAudioInput(LATE_TRACK_SAMPLES),
            List.of("-c:a:1", "flac", "-sample_fmt:a:1", "s32"));
    var job = inSegmentsOf3Seconds(lateTrackJob(source, monoFlac()));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    var trackStart = Math.toIntExact(probedStartOf(source, 2, COUNTED_AUDIO_SAMPLE_RATE));
    var jumpStart = trackStart + SAMPLES_BEFORE_THE_JUMP;
    var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploadsOfRendition(uploads, 2))));
    assertThat(delivered.startingAt(trackStart).sourceSamples(0, SAMPLES_BEFORE_THE_JUMP))
        .as("the source's samples before the jump, counted from the track's start")
        .isEqualTo(new SourceSamples(SAMPLES_BEFORE_THE_JUMP, 0, 0));
    assertThat(delivered.silentSamples(jumpStart, jumpStart + JUMP_SAMPLES))
        .as("the samples that the jump skips")
        .isEqualTo(new SilentSamples(JUMP_SAMPLES, 0, 0));
    assertThat(
            delivered
                .startingAt(trackStart + JUMP_SAMPLES)
                .sourceSamples(SAMPLES_BEFORE_THE_JUMP, LATE_TRACK_SAMPLES))
        .as("the source's samples after the jump, counted from the jump's length after the start")
        .isEqualTo(new SourceSamples(LATE_TRACK_SAMPLES - SAMPLES_BEFORE_THE_JUMP, 0, 0));
    var laterDelivered =
        DeliveredAudio.of(playable(laterUploads.contentOf(uploadsOfRendition(laterUploads, 2))))
            .startingAt(trackStart + JUMP_SAMPLES);
    assertThat(laterDelivered.sourceSamples(laterDelivered.firstTime(), LATE_TRACK_SAMPLES))
        .as("the source's samples that the attempt from segment 2 delivers")
        .isEqualTo(new SourceSamples(LATE_TRACK_SAMPLES - laterDelivered.firstTime(), 0, 0));
  }

  @ParameterizedTest(name = "{0} Hz")
  @CsvSource({"44100, 2205", "96000, 4800"})
  @DisplayName(
      "Should encode FLAC frames of a twentieth of a second on the rendition's grid when a named"
          + " layout's encode keeps the track's rate")
  void
      shouldEncodeFlacFramesOfATwentiethOfASecondOnTheRenditionsGridWhenANamedLayoutsEncodeKeepsTheTracksRate(
          int rate, int frameSamples) throws Exception {
    var source = sourceWhoseSecondTrackStartsLate(toneInput(rate), List.of("-c:a:1", "flac"));
    var job = inSegmentsOf3Seconds(lateTrackJob(source, monoFlac()));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    assertThat(renditionRateOf(uploads, 2)).isEqualTo(rate);
    assertThat(renditionSamplesOf(uploads, 2, 0))
        .as("each frame of segment 0 lasts a twentieth of a second")
        .isNotEmpty()
        .allMatch(sample -> sample.duration() == frameSamples);
    assertEveryFrameStartsOnTheGrid(
        uploads, 2, new FrameGrid(firstKeptAacSampleOf(source, rate), frameSamples));
    assertThat(frameStartsOf(laterUploads, 2, 2))
        .as("the frames of segment 2 that the attempt from segment 2 writes")
        .isNotEmpty()
        .containsExactlyElementsOf(frameStartsOf(uploads, 2, 2));
  }

  // The attempt from segment 2 seeks its audio to 3 s, and reads ALAC packets whose times Matroska
  // rounded.
  @Test
  @DisplayName(
      "Should keep a copied ALAC rendition's frames on the grid of its first packet when an attempt"
          + " starts at segment 0 or later")
  void
      shouldKeepACopiedAlacRenditionsFramesOnTheGridOfItsFirstPacketWhenAnAttemptStartsAtSegment0OrLater()
          throws Exception {
    var source = sourceWithALateStereoAlacTrack();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, copiedRendition("alac"))
            .setDefaultTrackStreamIndex(1);
    var job =
        inSegmentsOf3Seconds(renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, source, renditions));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    assertThat(renditionOf(uploads, 2)).containsExactly("alac,audio,44100,2");
    assertEveryFrameStartsOnTheGrid(
        uploads, 2, new FrameGrid(firstSampleOf(source, 2, 44_100), ALAC_FRAME_SAMPLES));
    assertThat(renditionSamplesOf(laterUploads, 2, 2))
        .as("the samples of segment 2 that the attempt from segment 2 writes")
        .isNotEmpty()
        .containsExactlyElementsOf(renditionSamplesOf(uploads, 2, 2));
  }

  // Each encode names the stereo layout, so the worker reads the ALAC track's first frames before
  // FFmpeg starts. The attempt from segment 2 seeks its audio to 3 s, and reads ALAC packets whose
  // times Matroska rounded.
  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesOfTheAlacTrack")
  @DisplayName(
      "Should start every frame of an ALAC track's encoded rendition on the copied default track's"
          + " grid when an attempt starts at segment 0 or later")
  void
      shouldStartEveryFrameOfAnAlacTracksEncodedRenditionOnTheCopiedDefaultTracksGridWhenAnAttemptStartsAtSegment0OrLater(
          AlacTrackEncode encode) throws Exception {
    var source = sourceWithALateStereoAlacTrack();
    var job = inSegmentsOf3Seconds(lateTrackJob(source, stereo(encode.encoder())));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    assertThat(renditionOf(uploads, 2))
        .containsExactly("%s,audio,%d,2".formatted(encode.codec(), encode.rate()));
    assertEveryFrameStartsOnTheGrid(
        uploads,
        2,
        new FrameGrid(firstKeptAacSampleOf(source, encode.rate()), encode.frameSamples()));
    assertThat(frameStartsOf(laterUploads, 2, 2))
        .as("the frames of segment 2 that the attempt from segment 2 writes")
        .isNotEmpty()
        .containsExactlyElementsOf(frameStartsOf(uploads, 2, 2));
  }

  @Builder
  record AlacTrackEncode(String encoder, String codec, int rate, int frameSamples) {

    @Override
    public String toString() {
      return encoder;
    }
  }

  // Every encoder here keeps the track's 44.1 kHz but libopus, whose output holds 48 kHz.
  static Stream<AlacTrackEncode> encodesOfTheAlacTrack() {
    return Stream.of(
        keepingTheTracksRate("aac").frameSamples(1_024).build(),
        keepingTheTracksRate("ac3").frameSamples(1_536).build(),
        keepingTheTracksRate("eac3").frameSamples(1_536).build(),
        keepingTheTracksRate("flac").frameSamples(2_205).build(),
        keepingTheTracksRate("alac").frameSamples(ALAC_FRAME_SAMPLES).build(),
        AlacTrackEncode.builder()
            .encoder("libopus")
            .codec("opus")
            .rate(48_000)
            .frameSamples(960)
            .build());
  }

  private static AlacTrackEncode.AlacTrackEncodeBuilder keepingTheTracksRate(String codec) {
    return AlacTrackEncode.builder().encoder(codec).codec(codec).rate(44_100);
  }

  // FLAC and ALAC keep every sample of the ALAC track, and each sample holds 24 bits. Each encode
  // names the stereo layout, so the worker reads the track's first frames and places each decoded
  // frame on those frames. The attempt from segment 2 seeks its audio to 3 s, and FFmpeg's decoder
  // gives the first frame that the seek reads its packet's rounded time.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"flac", "alac"})
  @DisplayName(
      "Should decode segment 2 of an ALAC track's lossless encode to the same samples when an"
          + " attempt starts at segment 2")
  void shouldDecodeSegment2OfAnAlacTracksLosslessEncodeToTheSameSamplesWhenAnAttemptStartsThere(
      String encoder) throws Exception {
    var source = sourceWithALateStereoAlacTrack();
    var job = inSegmentsOf3Seconds(lateTrackJob(source, stereo(encoder)));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    var segment2 = List.of("2/init.mp4", "2/segment2.m4s");
    var fromSegment0 = decodedChannels(playable(uploads.contentOf(segment2)), 2);
    assertThat(fromSegment0[0]).as("the decoded samples of segment 2's first channel").isNotEmpty();
    assertThat(decodedChannels(playable(laterUploads.contentOf(segment2)), 2))
        .as("segment 2's 32-bit samples from the attempt that starts at segment 2")
        .isDeepEqualTo(fromSegment0);
  }

  // A stream session's audio renditions all hold the session's codec, so the job encodes each
  // track to mono FLAC, and each encode keeps its track's rate. The worker sets each FLAC frame to
  // a twentieth of a second. A player that switches renditions at a segment's start plays the old
  // rendition to the end of the previous segment, then the new rendition from the start of its
  // segment. When each rendition opens each segment within one of its own frames after the
  // segment's start, the switch skips less than one frame of the new rendition and repeats less
  // than one frame of the old rendition.
  @Test
  @DisplayName(
      "Should open each FLAC rendition's media segments within one of its frames after each"
          + " segment's start when the renditions run at 44.1, 48 and 96 kHz")
  void
      shouldOpenEachFlacRenditionsMediaSegmentsWithinOneOfItsFramesAfterEachSegmentsStartWhenTheRenditionsRunAtThreeRates()
          throws Exception {
    var source = sourceWithTracksAtThreeRates();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, renditionWith(monoFlac()))
            .putRenditionsByStreamIndex(2, renditionWith(monoFlac()))
            .putRenditionsByStreamIndex(3, renditionWith(monoFlac()))
            .setDefaultTrackStreamIndex(1);
    var job =
        inSegmentsOf3Seconds(
            renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, source, renditions));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    var renditionsAtThreeRates =
        List.of(
            new FlacRendition(1, 48_000, 2_400),
            new FlacRendition(2, 44_100, 2_205),
            new FlacRendition(3, 96_000, 4_800));
    for (var rendition : renditionsAtThreeRates) {
      var streamIndex = rendition.streamIndex();
      assertThat(renditionRateOf(uploads, streamIndex))
          .as("stream %d's rate", streamIndex)
          .isEqualTo(rendition.rate());
      assertThat(renditionSamplesOf(uploads, streamIndex, 1))
          .as("the lengths of stream %d's frames in segment 1", streamIndex)
          .extracting(PlacedSample::duration)
          .containsOnly((long) rendition.frameSamples());
      for (var sequenceNumber = 1; sequenceNumber < 4; sequenceNumber++) {
        var segmentStart = 3L * sequenceNumber * rendition.rate();
        var start = frameStartsOf(uploads, streamIndex, sequenceNumber).getFirst();
        assertThat(start)
            .as("the start of stream %d's segment %d", streamIndex, sequenceNumber)
            .isBetween(segmentStart, segmentStart + rendition.frameSamples() - 1);
        assertThat(endOfRenditionSegment(uploads, streamIndex, sequenceNumber - 1))
            .as("the end of stream %d's segment %d", streamIndex, sequenceNumber - 1)
            .isEqualTo(start);
      }

      assertThat(frameStartsOf(laterUploads, streamIndex, 2).getFirst())
          .as("the start of stream %d's segment 2 in the attempt from segment 2", streamIndex)
          .isEqualTo(endOfRenditionSegment(uploads, streamIndex, 1));
    }
  }

  @ParameterizedTest
  @CsvSource({"mp4,alac,aac", "mp4,alac,libopus", "mov,pcm_s16le,aac", "mkv,pcm_s16le,aac"})
  @DisplayName("Should measure playback samples when commentary has priming")
  void shouldMeasurePlaybackSamplesWhenCommentaryHasPriming(
      String container, String main, String commentary) throws Exception {
    var file = root.resolve("priming." + container);
    var offset = container.equals("mov") ? "-itsoffset 0.127" : "";
    var origin = container.equals("mov") ? "-output_ts_offset 2" : "";
    var inputs =
        """
        -f lavfi -i testsrc2=s=160x90:r=25:d=15.32
        %s -f lavfi -i sine=f=407:r=48000:d=15.3
        -f lavfi -i sine=f=610:r=48000:d=15.12
        -map 0 -map 1 -map 2 -c:v libx264 -g 23 -sc_threshold 0 -c:a:0 %s -c:a:1 %s %s
        """
            .formatted(offset, main, commentary, origin);
    runFfmpeg(List.of(inputs.strip().split("\\s+")), file);
    var renditions =
        soleRendition(monoFlac()).putRenditionsByStreamIndex(2, renditionWith(monoFlac()));
    var job = seekableRenditionJob(file, renditions).toBuilder();
    withVideo(job, h264VideoFor(job.getDecision().getMode(), new H264Source("avc1.64000B", 11)));
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(18);
    var uploads = execute(engine(softwareCapabilities()), root, job.build());
    var grid = BitrateScanChunks.Positions.of(packetScanThroughWorker(file));
    var output =
        FlacEncodeOutput.newBuilder()
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO)
            .setBitDepth(16)
            .setSampleRateHz(48000)
            .build();
    var last = grid.keyframes().size();
    for (var scan :
        List.of(grid.chunk(0, last), grid.chunk(0, 6), grid.chunk(6, 12), grid.chunk(12, last))) {
      scan.clearMeasuredStreamIndexes()
          .setMeasurementVersion(3)
          .putFlacOutputsByStreamIndex(1, output)
          .putFlacOutputsByStreamIndex(2, output);
      var report =
          BitrateScanChunks.throughWorker(file, BitrateScanChunks.request(scan), probeExecutor());
      var streams = report.getResult().getBitrateScanChunk().getMeasured().getStreamsList();
      assertThat(streams).as("%s", report.getResult()).hasSize(2);
      // Only the MP4 fixtures start both tracks on the same playback grid.
      streams.stream()
          .limit(container.equals("mp4") ? 2 : 1)
          .forEach(stream -> assertPlaybackFrames(uploads, scan.build(), stream));
    }
  }

  private static void assertPlaybackFrames(
      MediaUploads uploads, BitrateScanChunk scan, BitrateScanChunkStream stream) {
    var start = scan.getFirstChunk() ? 0 : scan.getPresentationTimeDeltas(0);
    var end = scan.hasEndPresentationTime() ? scan.getEndPresentationTime() : Long.MAX_VALUE;
    var movie =
        Mp4Samples.read(uploads.contentOf(uploadsOfRendition(uploads, stream.getStreamIndex())));
    var frames =
        movie.samplesOf(movie.audioTrack()).stream()
            .filter(
                sample -> {
                  var time =
                      sample.presentationTime()
                          * scan.getTimeBaseDenominator()
                          / (48000L * scan.getTimeBaseNumerator());
                  return time >= start && time < end;
                })
            .toList();
    assertThat(stream.getFirstPresentationTime()).isEqualTo(frames.getFirst().presentationTime());
    assertThat(stream.getEndTime())
        .as("stream %d, chunk from %d", stream.getStreamIndex(), start)
        .isEqualTo(frames.getLast().end());
    assertThat(stream.getPacketCount()).isEqualTo(frames.size());
    if (scan.getFirstChunk() && !scan.hasEndPresentationTime() && stream.getStreamIndex() == 1) {
      assertThat(stream.getMeasuredBytes())
          .isEqualTo(frames.stream().mapToLong(Mp4Samples.Sample::size).sum());
    }
  }

  private record FlacRendition(int streamIndex, int rate, int frameSamples) {}

  // The MPEG-TS source's second track starts 12 s after the source's start. Within its own read
  // limits, ffprobe reads no packet of the track and names no sample rate for it. The source's
  // start time differs from one run of FFmpeg to the next, so the grid counts from the default
  // track's first packet on the timeline that starts there.
  @Test
  @DisplayName(
      "Should encode FLAC frames of a twentieth of a second on the rendition's grid when ffprobe"
          + " names no sample rate for the track within its own read limits")
  void
      shouldEncodeFlacFramesOfATwentiethOfASecondWhenFfprobeNamesNoSampleRateWithinItsOwnReadLimits()
          throws Exception {
    var source = mpegTsWhoseSecondTrackStartsAfter12Seconds();
    var ratesWithinFfprobesOwnLimits =
        List.of("-select_streams", "2", "-show_entries", "stream=sample_rate");
    assertThat(firstValueOf(ffprobe(ratesWithinFfprobesOwnLimits, source)))
        .as("the sample rate that ffprobe names for stream 2 within its own read limits")
        .isZero();
    var job = lateTrackJob(source, encodedTo("flac")).toBuilder();
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(3).setMediaSegmentCount(6);

    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    assertThat(renditionRateOf(uploads, 2)).isEqualTo(44_100);
    assertThat(renditionSamplesOf(uploads, 2, 0))
        .as("each frame of segment 0 lasts a twentieth of a second")
        .isNotEmpty()
        .allMatch(sample -> sample.duration() == 2_205);
    var firstDefaultSample = firstSampleOf(source, 1, 44_100) - containerStartOf(source, 44_100);
    assertEveryFrameStartsOnTheGrid(uploads, 2, new FrameGrid(firstDefaultSample, 2_205));
  }

  // The stereo encode of a 5.1 track limits the downmix, and the limiter holds its first frame
  // back while it looks ahead.
  @Test
  @DisplayName(
      "Should start a downmixed rendition on its grid when the surround track of a named stereo"
          + " encode starts late")
  void shouldStartADownmixedRenditionOnItsGridWhenTheSurroundTrackOfANamedStereoEncodeStartsLate()
      throws Exception {
    var source =
        sourceWhoseSecondTrackStartsLate(
            toneInput(48_000), List.of("-c:a:1", "ac3", "-ac:a:1", "6"));
    var stereoAac =
        encodedTo("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    var job = inSegmentsOf3Seconds(lateTrackJob(source, stereoAac));
    var uploads = execute(engine(softwareCapabilities()), root, job);

    var laterUploads = execute(engine(softwareCapabilities()), root, attemptFromSegment(job, 2));

    assertThat(renditionOf(uploads, 2)).containsExactly("aac,audio,48000,2");
    assertEveryFrameStartsOnTheGrid(
        uploads, 2, new FrameGrid(firstKeptAacSampleOf(source, 48_000), 1_024));
    var trackStart = probedStartOf(source, 2, 48_000);
    assertThat(frameStartsOf(uploads, 2, 0).getFirst())
        .as("the first frame starts less than two frames before the track's probed start")
        .isGreaterThan(trackStart - 2L * 1_024)
        .isLessThanOrEqualTo(trackStart);
    assertThat(frameStartsOf(laterUploads, 2, 2))
        .as("the frames of segment 2 that the attempt from segment 2 writes")
        .isNotEmpty()
        .containsExactlyElementsOf(frameStartsOf(uploads, 2, 2));
  }

  // The second track's counted samples last 2 s from 0.5 s, so the track ends before 3 s, where
  // the attempt from segment 2 seeks its audio, and that attempt reads no sample of the track. The
  // padded track and the default track reach the advertised end at 10 s, in segment 3.
  @Test
  @DisplayName(
      "Should pad an encoded rendition with silence on its grid to the advertised end when an"
          + " attempt starts after the track's last sample")
  void
      shouldPadAnEncodedRenditionWithSilenceOnItsGridToTheAdvertisedEndWhenAnAttemptStartsAfterTheTracksLastSample()
          throws Exception {
    var source =
        sourceWhoseSecondTrackStartsLate(
            countedAudioInput(SHORT_TRACK_SAMPLES),
            List.of("-c:a:1", "flac", "-sample_fmt:a:1", "s32"));
    var padded = monoFlac().setPadWithSilenceToAdvertisedEnd(true);
    var job = inSegmentsOf3Seconds(lateTrackJob(source, padded)).toBuilder();
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(FIXTURE_SECONDS);
    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    var laterUploads =
        execute(engine(softwareCapabilities()), root, attemptFromSegment(job.build(), 2));

    var grid =
        new FrameGrid(
            firstKeptAacSampleOf(source, COUNTED_AUDIO_SAMPLE_RATE), FLAC_FRAME_SAMPLES_AT_48_KHZ);
    var trackStart = Math.toIntExact(probedStartOf(source, 2, COUNTED_AUDIO_SAMPLE_RATE));
    var trackEnd = trackStart + SHORT_TRACK_SAMPLES;
    var advertisedEnd = FIXTURE_SECONDS * COUNTED_AUDIO_SAMPLE_RATE;
    assertEveryFrameStartsOnTheGrid(uploads, 2, grid);
    var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploadsOfRendition(uploads, 2))));
    assertThat(delivered.startingAt(trackStart).sourceSamples(0, SHORT_TRACK_SAMPLES))
        .as("the source's samples, counted from the track's start")
        .isEqualTo(new SourceSamples(SHORT_TRACK_SAMPLES, 0, 0));
    assertThat(delivered.silentSamples(trackEnd, advertisedEnd))
        .as("the samples from the track's end to the advertised end")
        .isEqualTo(new SilentSamples(advertisedEnd - trackEnd, 0, 0));

    for (var sequenceNumber : List.of(2, 3)) {
      assertThat(frameStartsOf(laterUploads, 2, sequenceNumber))
          .as("the frames of segment %d that the attempt from segment 2 writes", sequenceNumber)
          .isNotEmpty()
          .containsExactlyElementsOf(frameStartsOf(uploads, 2, sequenceNumber));
    }

    var laterDelivered =
        DeliveredAudio.of(playable(laterUploads.contentOf(uploadsOfRendition(laterUploads, 2))));
    assertThat(laterDelivered.silentSamples(laterDelivered.firstTime(), advertisedEnd))
        .as("the samples that the attempt from segment 2 delivers up to the advertised end")
        .isEqualTo(new SilentSamples(advertisedEnd - laterDelivered.firstTime(), 0, 0));
  }

  private static final int FIXTURE_SECONDS = 10;
  private static final int FIXTURE_SAMPLES = FIXTURE_SECONDS * COUNTED_AUDIO_SAMPLE_RATE;
  private static final int SHORT_TRACK_SAMPLES = 2 * COUNTED_AUDIO_SAMPLE_RATE;

  // The late track's 9 s end at 9.5 s, inside the fixture's 10 s and inside segment 3 of 3 s.
  private static final int LATE_TRACK_SAMPLES = 9 * COUNTED_AUDIO_SAMPLE_RATE;

  private static final int ALAC_FRAME_SAMPLES = 4_096;

  // The late track's FLAC frames of 4,608 samples, and the source's reads of 1,024, both end at
  // its sample 36,864: the jump survives FFmpeg's regrouping of the samples into frames.
  private static final int SAMPLES_BEFORE_THE_JUMP = 36_864;

  private static final int JUMP_SAMPLES = 960;

  // Returns the time of the first packet of the late-track source's second track that FFmpeg reads
  // after a seek to the second. The time counts samples at 48 kHz from the source's start.
  private static long firstLateTrackPacketReadFrom(Path source, int second) throws Exception {
    var framecrc = Files.createTempFile(seekableSources, "first-audio-packet", ".framecrc");
    runFfmpeg(
        List.of(
            "-copyts",
            "-ss",
            String.valueOf(second),
            "-i",
            source.toString(),
            "-map",
            "0:2",
            "-c",
            "copy",
            "-frames:a",
            "1",
            "-f",
            "framecrc"),
        framecrc);
    var lines = Files.readAllLines(framecrc);
    assertThat(lines).as("the track's time base").contains("#tb 0: 1/1000");
    var milliseconds =
        lines.stream()
            .filter(line -> line.startsWith("0,"))
            .map(line -> Long.parseLong(line.split(",")[1].strip()))
            .findFirst()
            .orElseThrow();
    return milliseconds * COUNTED_AUDIO_SAMPLE_RATE / 1_000;
  }

  // Returns the end of each frame of FFmpeg's decode of the late-track source's second track after
  // the seek options. Each end counts samples at 48 kHz on the source's timeline.
  private static Set<Long> frameEndsOfTheLateTracksDecode(Path source, List<String> seek)
      throws Exception {
    var framecrc = Files.createTempFile(seekableSources, "late-track-decode", ".framecrc");
    runFfmpeg(
        Stream.of(
                List.of("-copyts"),
                seek,
                List.of(
                    "-i", source.toString(), "-map", "0:2", "-c:a", "pcm_s32le", "-f", "framecrc"))
            .flatMap(List::stream)
            .toList(),
        framecrc);
    var lines = Files.readAllLines(framecrc);
    assertThat(lines).as("the decode's time base").contains("#tb 0: 1/48000");
    return lines.stream()
        .filter(line -> line.startsWith("0,"))
        .map(line -> line.split(","))
        .map(fields -> Long.parseLong(fields[2].strip()) + Long.parseLong(fields[3].strip()))
        .collect(Collectors.toSet());
  }

  // An audio frame grid: the frames' length, and the origin that their starts count from, in
  // samples of the rendition's rate.
  private record FrameGrid(long origin, int frameSamples) {

    boolean holds(long time) {
      return Math.floorMod(time - origin, frameSamples) == 0;
    }

    long lastPointAtOrBefore(long time) {
      return time - Math.floorMod(time - origin, frameSamples);
    }

    long firstPointAtOrAfter(long time) {
      return time + Math.floorMod(origin - time, frameSamples);
    }
  }

  // The rendition holds frames in each media segment that the variant holds.
  private static void assertEveryFrameStartsOnTheGrid(
      MediaUploads uploads, int streamIndex, FrameGrid grid) {
    var segmentCount = uploads.names().stream().filter(name -> name.startsWith("segment")).count();
    assertThat(segmentCount).as("the variant's media segments").isPositive();
    for (var sequenceNumber = 0; sequenceNumber < segmentCount; sequenceNumber++) {
      assertThat(frameStartsOf(uploads, streamIndex, sequenceNumber))
          .as("the starts of stream %d's frames of segment %d", streamIndex, sequenceNumber)
          .isNotEmpty()
          .allMatch(grid::holds);
    }
  }

  // The decode time of each sample of the rendition's media segment.
  private static List<Long> frameStartsOf(
      MediaUploads uploads, int streamIndex, int sequenceNumber) {
    return renditionSamplesOf(uploads, streamIndex, sequenceNumber).stream()
        .map(PlacedSample::decodeTime)
        .toList();
  }

  // The rendition's sample rate, which is its track's timescale.
  private static int renditionRateOf(MediaUploads uploads, int streamIndex) {
    var movie = Mp4Samples.read(uploads.contentOf(List.of(streamIndex + "/init.mp4")));
    return Math.toIntExact(movie.audioTrack().timescale());
  }

  // The stream's probed start in samples of the rate, counted from the container's start time.
  // ffprobe prints a stream of an MPEG-TS source under its program as well, after a blank line.
  private static long probedStartOf(Path source, int streamIndex, int rate) throws Exception {
    var streamStart =
        List.of(
            "-select_streams", String.valueOf(streamIndex), "-show_entries", "stream=start_time");
    var start = firstValueOf(ffprobe(streamStart, source));
    var containerStart =
        firstValueOf(ffprobe(List.of("-show_entries", "format=start_time"), source));
    return start
        .subtract(containerStart)
        .multiply(BigDecimal.valueOf(rate))
        .setScale(0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  private static BigDecimal firstValueOf(String csv) {
    var line = csv.lines().filter(Predicate.not(String::isBlank)).findFirst().orElseThrow();
    return new BigDecimal(line.split(",")[0]);
  }

  // The job in four segments of 3 s, which reach past the fixture's 10 s.
  private static VariantJob inSegmentsOf3Seconds(VariantJob job) {
    var shorter = job.toBuilder();
    shorter.getExecutionBuilder().setTargetSegmentDurationSeconds(3).setMediaSegmentCount(4);
    return shorter.build();
  }

  // Returns the job's replacement attempt that starts at the segment. An attempt of a job in
  // segments of 3 s that starts at segment 2, at 6 s, seeks the source one segment period earlier,
  // to 3 s.
  private static VariantJob attemptFromSegment(VariantJob job, int sequenceNumber) {
    var replacement = job.toBuilder().setJobAttemptId(toProto(UUID.randomUUID()));
    replacement.getExecutionBuilder().setStartSequenceNumber(sequenceNumber);
    return replacement.build();
  }

  // The names of the rendition's uploads in upload order: its initialization segment, then its
  // media segments.
  private static List<String> uploadsOfRendition(MediaUploads uploads, int streamIndex) {
    return uploads.names().stream().filter(name -> name.startsWith(streamIndex + "/")).toList();
  }

  private static AudioDecision.Builder encodedTo(String codec) {
    return AudioDecision.newBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec(codec)
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000);
  }

  private static AudioDecision.Builder monoFlac() {
    return encodedTo("flac")
        .setChannels(1)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO);
  }

  private static AudioDecision.Builder stereo(String codec) {
    return encodedTo(codec).setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
  }

  private static AudioRendition renditionWith(AudioDecision.Builder decision) {
    return AudioRendition.newBuilder().setDecision(decision).build();
  }

  // A job that copies the late-track source's AAC default track and encodes its second track.
  private static VariantJob lateTrackJob(Path source, AudioDecision.Builder secondTrack) {
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, renditionWith(secondTrack))
            .setDefaultTrackStreamIndex(1);
    return renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, source, renditions);
  }

  private static List<String> toneInput(int rate) {
    return List.of("-f", "lavfi", "-i", "sine=frequency=660:sample_rate=" + rate + ":duration=9");
  }

  // The second track is a 44.1 kHz tone in stereo as 24-bit ALAC, 0.5 s late. ALAC codes 4,096
  // samples a frame, about 92.9 ms, and Matroska writes each packet's time in whole milliseconds.
  private Path sourceWithALateStereoAlacTrack() throws Exception {
    return sourceWhoseSecondTrackStartsLate(
        toneInput(44_100), List.of("-c:a:1", "alac", "-sample_fmt:a:1", "s32p", "-ac:a:1", "2"));
  }

  // Returns a source that holds the fixture's video, a 48 kHz tone as an AAC track, a 44.1 kHz tone
  // as an AAC track and a 96 kHz tone as a FLAC track.
  private Path sourceWithTracksAtThreeRates() throws Exception {
    copyMedia();
    var source = root.resolve("three-rates.mkv");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=10",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=660:sample_rate=44100:duration=10",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=880:sample_rate=96000:duration=10",
            "-map",
            "0:v:0",
            "-map",
            "1:a:0",
            "-map",
            "2:a:0",
            "-map",
            "3:a:0",
            "-c:v",
            "copy",
            "-c:a:0",
            "aac",
            "-c:a:1",
            "aac",
            "-c:a:2",
            "flac"),
        source);
    return source;
  }

  private static long endOfRenditionSegment(
      MediaUploads uploads, int streamIndex, int sequenceNumber) {
    var last = renditionSamplesOf(uploads, streamIndex, sequenceNumber).getLast();
    return last.decodeTime() + last.duration();
  }

  // The fixture's video, a 48 kHz tone as an AAC track whose first packet starts before zero, and
  // the second input as a track that starts 0.5 s later, in the codec that the options name.
  private Path sourceWhoseSecondTrackStartsLate(List<String> secondInput, List<String> secondCodec)
      throws Exception {
    return sourceWhoseSecondTrackTakesTimes("PTS+0.5/TB", secondInput, secondCodec);
  }

  // Returns a source with the fixture's video, a 48 kHz tone as an AAC track whose first packet
  // starts before zero, and the second input as a track. The asetpts expression gives the second
  // track's times, and the options name its codec. FFmpeg's -itsoffset does not move a raw PCM
  // input, so a filter moves the track's times.
  private Path sourceWhoseSecondTrackTakesTimes(
      String times, List<String> secondInput, List<String> secondCodec) throws Exception {
    copyMedia();
    var source = root.resolve("second-track-starts-late.mkv");
    var arguments =
        Stream.of(
                List.of(
                    "-i",
                    root.resolve("movie.mkv").toString(),
                    "-f",
                    "lavfi",
                    "-i",
                    "sine=frequency=440:sample_rate=48000:duration=10"),
                secondInput,
                List.of("-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0", "-c:v", "copy"),
                List.of("-c:a:0", "aac", "-filter:a:1", "asetpts=" + times),
                secondCodec)
            .flatMap(List::stream)
            .toList();
    runFfmpeg(arguments, source);
    return source;
  }

  // Returns a source with the fixture's video, a 48 kHz tone as an AAC track, and a 660 Hz tone
  // that libopus coded in Ogg, as tone.ogg, with the rewrite. Matroska keeps the times of the Ogg
  // stream's packets.
  private Path sourceWithOpusTrackRewrittenAs(OggOpusRewrite rewrite) throws Exception {
    copyMedia();
    var ogg = root.resolve("tone.ogg");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=660:sample_rate=48000:duration=10",
            "-c:a",
            "libopus"),
        ogg);
    Files.write(ogg, rewrite.of(Files.readAllBytes(ogg)));
    var source = root.resolve("opus-from-before-zero.mkv");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=10",
            "-i",
            ogg.toString(),
            "-map",
            "0:v:0",
            "-map",
            "1:a:0",
            "-map",
            "2:a:0",
            "-c:v",
            "copy",
            "-c:a:0",
            "aac",
            "-c:a:1",
            "copy",
            "-copyts"),
        source);
    return source;
  }

  // Each rewrite gives an Ogg Opus stream's OpusHead the given PreSkip, and moves the granule
  // position of each page that ends an audio packet by the given shift. A rewrite that shortens the
  // first packet changes the packet's TOC byte from one CELT frame of 20 ms to one of 5 ms (RFC
  // 6716, 3.1). The decode keeps none of that packet's samples, which lie within the PreSkip. Each
  // page gets its checksum again.
  private record OggOpusRewrite(int preSkip, long granuleShift, boolean shortensTheFirstPacket) {

    byte[] of(byte[] ogg) {
      var pages = ByteBuffer.wrap(ogg.clone()).order(ByteOrder.LITTLE_ENDIAN);
      if (shortensTheFirstPacket) {
        shortenTheFirstPacket(pages);
      }

      for (var at = 0; at < ogg.length; at = endOfOggPage(pages, at)) {
        rewritePage(pages, at);
      }

      return pages.array();
    }

    // The first page with a granule position holds the first audio packet at the start of its
    // body.
    private static void shortenTheFirstPacket(ByteBuffer pages) {
      var at = 0;
      while (pages.getLong(at + OGG_GRANULE_POSITION) <= 0) {
        at = endOfOggPage(pages, at);
      }

      var toc = at + OGG_SEGMENT_TABLE + Byte.toUnsignedInt(pages.get(at + OGG_SEGMENT_COUNT));
      assertThat(pages.get(toc)).as("the first packet's TOC byte").isEqualTo((byte) 0xF8);
      pages.put(toc, (byte) 0xE8);
    }

    // The OpusHead page and the OpusTags page hold a granule position of 0.
    private void rewritePage(ByteBuffer pages, int at) {
      var end = endOfOggPage(pages, at);
      var head =
          indexOf(
              Arrays.copyOfRange(pages.array(), at, end),
              "OpusHead".getBytes(StandardCharsets.US_ASCII));
      if (head >= 0) {
        pages.putShort(at + head + OPUS_HEAD_PRE_SKIP, (short) preSkip);
      }

      var granule = pages.getLong(at + OGG_GRANULE_POSITION);
      if (granule > 0) {
        pages.putLong(at + OGG_GRANULE_POSITION, granule + granuleShift);
      }

      pages.putInt(at + OGG_CHECKSUM, 0);
      pages.putInt(at + OGG_CHECKSUM, oggChecksumOf(Arrays.copyOfRange(pages.array(), at, end)));
    }
  }

  private static int endOfOggPage(ByteBuffer pages, int at) {
    var segments = Byte.toUnsignedInt(pages.get(at + OGG_SEGMENT_COUNT));
    var body =
        IntStream.range(0, segments)
            .map(segment -> Byte.toUnsignedInt(pages.get(at + OGG_SEGMENT_TABLE + segment)))
            .sum();
    return at + OGG_SEGMENT_TABLE + segments + body;
  }

  // Ogg's CRC-32 uses the polynomial 0x04C11DB7, starts from 0, and reflects neither the input nor
  // the output.
  private static int oggChecksumOf(byte[] page) {
    var crc = 0;
    for (var octet : page) {
      crc ^= Byte.toUnsignedInt(octet) << 24;
      for (var bit = 0; bit < Byte.SIZE; bit++) {
        crc = crc < 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
      }
    }

    return crc;
  }

  // 15 s of the fixture's video, a 48 kHz tone of that length as an AAC track, and a 44.1 kHz tone
  // as an AAC track that starts 12 s later and lasts 3 s.
  private Path mpegTsWhoseSecondTrackStartsAfter12Seconds() throws Exception {
    copyMedia();
    var source = root.resolve("second-track-starts-after-12-seconds.ts");
    runFfmpeg(
        List.of(
            "-stream_loop",
            "1",
            "-i",
            root.resolve("movie.mkv").toString(),
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=15",
            "-itsoffset",
            "12",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=880:sample_rate=44100:duration=3",
            "-map",
            "0:v:0",
            "-map",
            "1:a:0",
            "-map",
            "2:a:0",
            "-c:v",
            "copy",
            "-c:a",
            "aac",
            "-t",
            "15",
            "-f",
            "mpegts"),
        source);
    return source;
  }

  // FFmpeg's own TrueHD encoder writes the source's track, 10 s of a stereo tone. An attempt that
  // encodes the video cuts segments of 2 s, so its later attempts seek to 4 s and to 8 s; a copy
  // of the video cuts at the fixture's keyframes, and its later attempt starts at segment 1.
  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "TRANSCODE_MODE_REMUX, IN_THE_VARIANT",
    "TRANSCODE_MODE_REMUX, AS_A_RENDITION",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, IN_THE_VARIANT",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, AS_A_RENDITION"
  })
  @DisplayName(
      "Should copy every TrueHD packet unchanged under an mlpa sample entry with a dmlp box, and"
          + " write one initialization segment, when attempts of a job that copies a TrueHD track"
          + " start at several segments")
  void
      shouldCopyEveryTrueHdPacketUnchangedUnderAnMlpaSampleEntryAndWriteOneInitializationSegmentWhenAttemptsStartAtSeveralSegments(
          TranscodeMode mode, TrueHdDelivery delivery) throws Exception {
    var source = sourceWithATrueHdTrack();
    var encodesVideo = mode == TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE;
    var job = delivery.jobCopyingStream1(mode, source).toBuilder();
    if (encodesVideo) {
      job.getExecutionBuilder().setTargetSegmentDurationSeconds(2).setMediaSegmentCount(5);
    }

    var laterStarts = encodesVideo ? List.of(2, 4) : List.of(1);
    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    var initialization = uploads.segments().get(delivery.initializationName);
    assertThat(soundSampleEntryOf(initialization)).isEqualTo("mlpa with dmlp");
    var sourcePackets = audioPacketHashes(source);
    var copied = playable(uploads.contentOf(delivery.namesOf(uploads)));
    assertThat(audioPacketHashes(copied))
        .as("the packets of the attempt from segment 0")
        .isEqualTo(sourcePackets);
    assertDecodes(copied);
    for (var start : laterStarts) {
      var later = job.clone().setJobAttemptId(toProto(UUID.randomUUID()));
      later.getExecutionBuilder().setStartSequenceNumber(start);
      var laterUploads = execute(engine(softwareCapabilities()), root, later.build());
      assertThat(laterUploads.segments())
          .as("the initialization segment of the attempt from segment %d", start)
          .containsEntry(delivery.initializationName, initialization);
      var laterCopied = playable(laterUploads.contentOf(delivery.namesOf(laterUploads)));
      var sameSegments = playable(uploads.contentOf(delivery.namesFrom(uploads, start)));
      assertThat(audioPacketHashes(laterCopied))
          .as(
              "the packets of the attempt from segment %d, as the first attempt's from there",
              start)
          .isEqualTo(audioPacketHashes(sameSegments));
    }
  }

  // Where a job delivers the TrueHD track that it copies from stream 1.
  private enum TrueHdDelivery {
    IN_THE_VARIANT("init.mp4"),
    AS_A_RENDITION("1/init.mp4");

    private final String initializationName;

    TrueHdDelivery(String initializationName) {
      this.initializationName = initializationName;
    }

    VariantJob jobCopyingStream1(TranscodeMode mode, Path source) {
      var trueHd =
          AudioDecision.newBuilder()
              .setMode(AudioMode.AUDIO_MODE_COPY)
              .setCodec("truehd")
              .setChannels(2);
      if (this == AS_A_RENDITION) {
        var renditions =
            AudioRenditions.newBuilder()
                .putRenditionsByStreamIndex(
                    1, AudioRendition.newBuilder().setDecision(trueHd).build())
                .setDefaultTrackStreamIndex(1);
        return renditionJob(mode, source, renditions);
      }

      var job = variantJobBuilder(mode);
      withVideo(job, h264VideoFor(mode, FIXTURE));
      job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
      job.getDecisionBuilder().setAudio(trueHd.setStreamIndex(1));
      job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(500_000);
      job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);
      return job.build();
    }

    // The uploads that carry the track, in upload order: the variant's own, or the rendition's.
    List<String> namesOf(MediaUploads uploads) {
      return uploads.names().stream()
          .filter(name -> name.startsWith("1/") == (this == AS_A_RENDITION))
          .toList();
    }

    // The track's initialization segment, and its media segments from the one numbered first.
    List<String> namesFrom(MediaUploads uploads, int first) {
      return namesOf(uploads).stream()
          .filter(
              name -> name.equals(initializationName) || numberOf(mediaSegmentOf(name)) >= first)
          .toList();
    }

    private static String mediaSegmentOf(String uploadName) {
      return uploadName.substring(uploadName.lastIndexOf('/') + 1);
    }
  }

  // The fixture's video and a 48 kHz stereo tone as a TrueHD track. FFmpeg's TrueHD encoder runs
  // only when experimental encoders are allowed.
  private Path sourceWithATrueHdTrack() throws Exception {
    copyMedia();
    var source = root.resolve("truehd.mkv");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=10",
            "-map",
            "0:v:0",
            "-map",
            "1:a:0",
            "-c:v",
            "copy",
            "-c:a",
            "truehd",
            "-ac",
            "2",
            "-strict",
            "experimental"),
        source);
    return source;
  }

  // The type of the initialization segment's sound sample entry, and whether the entry holds a
  // dmlp box. The entry's 8-byte header and the 28 bytes of a sound sample entry's fields come
  // before its child boxes (ISO/IEC 14496-12, 12.2.3).
  private static String soundSampleEntryOf(byte[] initializationSegment) {
    var type = indexOf(initializationSegment, "mlpa".getBytes(StandardCharsets.US_ASCII));
    if (type < 0) {
      return "no mlpa";
    }

    var entry = type - 4;
    var end = entry + ByteBuffer.wrap(initializationSegment, entry, 4).getInt();
    for (var position = entry + 36; position < end; ) {
      var child = new String(initializationSegment, position + 4, 4, StandardCharsets.US_ASCII);
      if (child.equals("dmlp")) {
        return "mlpa with dmlp";
      }

      position += ByteBuffer.wrap(initializationSegment, position, 4).getInt();
    }

    return "mlpa without dmlp";
  }

  // The fixture's video and audio 120 ms late, as streams 0 and 1, then its audio on time, as
  // stream 2: stream 2 starts first, at the container's start time.
  private Path mpegTsWhoseUnusedAudioStartsFirst() throws Exception {
    copyMedia();
    var movie = root.resolve("movie.mkv").toString();
    var source = root.resolve("unused-audio-first.ts");
    runFfmpeg(
        List.of(
            "-i",
            movie,
            "-itsoffset",
            "0.12",
            "-i",
            movie,
            "-map",
            "1:v:0",
            "-map",
            "1:a:0",
            "-map",
            "0:a:0",
            "-c",
            "copy",
            "-f",
            "mpegts"),
        source);
    return source;
  }

  // The decode time that FFmpeg's own copy of the video and stream 1 gives stream 1's first
  // sample, under the worker's timestamp options, in samples of 48 kHz.
  private long firstAudioSampleThatFfmpegWrites(Path source) throws Exception {
    var copy = root.resolve("ffmpegs-own-copy.mp4");
    runFfmpeg(
        List.of(
            "-copyts",
            "-start_at_zero",
            "-i",
            source.toString(),
            "-map",
            "0:0",
            "-map",
            "0:1",
            "-c",
            "copy",
            "-bsf:a",
            "aac_adtstoasc",
            "-avoid_negative_ts",
            "disabled",
            "-movflags",
            "frag_keyframe+empty_moov"),
        copy);
    var firstPacket =
        List.of("-select_streams", "1", "-read_intervals", "%+#1", "-show_entries", "packet=pts");
    return Long.parseLong(
        ffprobe(firstPacket, copy).lines().findFirst().orElseThrow().split(",")[0]);
  }

  private static long containerStartOf(Path source, int sampleRate) throws Exception {
    var seconds = ffprobe(List.of("-show_entries", "format=start_time"), source);
    return new BigDecimal(seconds.lines().findFirst().orElseThrow().split(",")[0])
        .multiply(BigDecimal.valueOf(sampleRate))
        .setScale(0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  // The fixture's video, then a 48 kHz tone as an AAC track and a 44.1 kHz tone as an AC-3 track.
  // Each encoder's first packet starts before zero, and Matroska writes a packet's time in whole
  // milliseconds, so the packets' times lie off the samples that count from zero.
  private Path sourceWithTwoAudioTracksOnMillisecondTimes() throws Exception {
    copyMedia();
    var source = root.resolve("two-tones.mkv");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=10",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=660:sample_rate=44100:duration=10",
            "-map",
            "0:v:0",
            "-map",
            "1:a:0",
            "-map",
            "2:a:0",
            "-c:v",
            "copy",
            "-c:a:0",
            "aac",
            "-c:a:1",
            "ac3"),
        source);
    return source;
  }

  // The decode time, duration and size of each sample of the rendition's media segment.
  private static List<PlacedSample> renditionSamplesOf(
      MediaUploads uploads, int streamIndex, int sequenceNumber) {
    var names =
        List.of(streamIndex + "/init.mp4", streamIndex + "/segment" + sequenceNumber + ".m4s");
    var movie = Mp4Samples.read(uploads.contentOf(names));
    return movie.samplesOf(movie.audioTrack()).stream()
        .map(sample -> new PlacedSample(sample.decodeTime(), sample.duration(), sample.size()))
        .toList();
  }

  private record PlacedSample(long decodeTime, long duration, long size) {}

  // Returns the time of the copied AAC default track's first packet at or after zero, in samples of
  // the given rate. The time rounds to the nearest sample of the rate, as the worker's grid rounds
  // the time.
  private static long firstKeptAacSampleOf(Path source, int sampleRate) throws Exception {
    var first = firstSampleOf(source, 1, AAC_TRACK_RATE);
    var kept = first + Math.max(0, Math.ceilDiv(-first, AAC_FRAME_SAMPLES)) * AAC_FRAME_SAMPLES;
    return BigDecimal.valueOf(kept * sampleRate)
        .divide(BigDecimal.valueOf(AAC_TRACK_RATE), 0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  // The time of the stream's first packet in samples of the stream's rate, on the source's own
  // timeline, which starts at zero.
  private static long firstSampleOf(Path source, int streamIndex, int sampleRate) throws Exception {
    var firstPacket =
        List.of(
            "-select_streams",
            String.valueOf(streamIndex),
            "-read_intervals",
            "%+#1",
            "-show_entries",
            "packet=pts_time");
    var seconds = ffprobe(firstPacket, source).lines().findFirst().orElseThrow().split(",")[0];
    return new BigDecimal(seconds)
        .multiply(BigDecimal.valueOf(sampleRate))
        .setScale(0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  // The language tag of each audio stream, the first field of its line in ffprobe's CSV.
  private static List<String> audioLanguagesOf(Path media) throws Exception {
    var language = List.of("-select_streams", "a", "-show_entries", "stream_tags=language");
    return ffprobe(language, media).lines().map(line -> line.split(",")[0]).toList();
  }

  private static AudioRendition copiedRendition(String codec) {
    return AudioRendition.newBuilder()
        .setDecision(
            AudioDecision.newBuilder()
                .setMode(AudioMode.AUDIO_MODE_COPY)
                .setCodec(codec)
                .setChannels(2))
        .build();
  }

  // A job of the two-track source that delivers its audio as renditions.
  private static VariantJob renditionJob(
      TranscodeMode mode, Path source, AudioRenditions.Builder renditions) {
    var job = variantJobBuilder(mode);
    withVideo(job, h264VideoFor(mode, FIXTURE));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder().setAudioRenditions(renditions);
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(500_000);
    job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);
    return job.build();
  }

  // The codec, type, sample rate and channel count of each stream in the rendition's uploads, which
  // must decode. They are the first four fields of the stream's line in ffprobe's CSV.
  private List<String> renditionOf(MediaUploads uploads, int streamIndex) throws Exception {
    var rendition = playable(uploads.contentOf(renditionNames(streamIndex)));
    assertDecodes(rendition);
    var facts = List.of("-show_entries", "stream=codec_name,codec_type,sample_rate,channels");
    return ffprobe(facts, rendition)
        .lines()
        .map(line -> Stream.of(line.split(",")).limit(4).collect(Collectors.joining(",")))
        .toList();
  }

  // The control plane names a rendition's upload by its source stream index and its segment name.
  private static List<String> renditionNames(int streamIndex) {
    return uploadNames(FIXTURE_SEGMENT_COUNT).stream()
        .map(name -> streamIndex + "/" + name)
        .toList();
  }

  private static List<String> namesOfTheVariantAndRenditions(Integer... streamIndexes) {
    return Stream.concat(
            uploadNames(FIXTURE_SEGMENT_COUNT).stream(),
            Stream.of(streamIndexes).flatMap(streamIndex -> renditionNames(streamIndex).stream()))
        .toList();
  }

  @ParameterizedTest(name = "{0} naming stream {1} with subtitles {2}")
  @CsvSource({
    "TRANSCODE_MODE_REMUX, 0, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_REMUX, 3, SUBTITLE_MODE_HLS",
    "TRANSCODE_MODE_REMUX, 4, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_REMUX, 5, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_REMUX, 9, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 0, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 3, SUBTITLE_MODE_HLS",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 4, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 5, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 9, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_FULL_TRANSCODE, 0, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_FULL_TRANSCODE, 3, SUBTITLE_MODE_HLS",
    "TRANSCODE_MODE_FULL_TRANSCODE, 4, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_FULL_TRANSCODE, 5, SUBTITLE_MODE_EXCLUDE",
    "TRANSCODE_MODE_FULL_TRANSCODE, 9, SUBTITLE_MODE_EXCLUDE"
  })
  @DisplayName(
      "Should report an invalid specification and upload nothing when the stream that the job names"
          + " as its audio is a video, subtitle, attachment or cover art stream, or no stream, of a"
          + " real source")
  void
      shouldReportAnInvalidSpecificationAndUploadNothingWhenTheStreamThatTheJobNamesAsItsAudioIsNotAnAudioStreamOfARealSource(
          TranscodeMode mode, int streamIndex, SubtitleMode subtitleMode) throws Exception {
    var source = sourceWithSubtitleAndAttachment();
    var job = variantJobBuilder(mode);
    withVideo(job, h264VideoFor(mode, FIXTURE));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(audioModeOf(mode))
        .setCodec("aac")
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000)
        .setStreamIndex(streamIndex);
    job.getDecisionBuilder().getSubtitleBuilder().setMode(subtitleMode);
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(500_000);
    job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);

    var failure = executeExpectingFailure(engine(softwareCapabilities()), root, job.build());

    assertThat(failure.failure().getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
    assertThat(failure.uploads().names()).isEmpty();
  }

  // The fixture's video and AAC track, then a SubRip subtitle, a font attachment and cover art,
  // which FFmpeg reads from Matroska as a video stream with the attached picture disposition.
  private Path sourceWithSubtitleAndAttachment() throws Exception {
    copyMedia();
    var subtitles = root.resolve("subtitles.srt");
    Files.writeString(subtitles, "1\n00:00:00,000 --> 00:00:02,000\nHello\n");
    var font = root.resolve("font.ttf");
    Files.write(font, new byte[] {0, 1, 0, 0});
    var cover = root.resolve("cover.png");
    runFfmpeg(List.of("-f", "lavfi", "-i", "color=red:s=64x64", "-frames:v", "1"), cover);
    var source = root.resolve("subtitle-and-attachment.mkv");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-i",
            subtitles.toString(),
            "-map",
            "0:v:0",
            "-map",
            "0:a:0",
            "-map",
            "0:a:0",
            "-map",
            "1:s:0",
            "-c",
            "copy",
            "-c:s",
            "srt",
            "-attach",
            font.toString(),
            "-metadata:s:t:0",
            "mimetype=application/x-truetype-font",
            "-attach",
            cover.toString(),
            "-metadata:s:t:1",
            "mimetype=image/png"),
        source);
    var streams = probeExecutor().probe(source, requestBuilder().build()).getResult().getMedia();
    assertThat(streams.getStreamsList())
        .extracting(ProbeStreamInfo::getCodecType)
        .containsExactly("video", "audio", "audio", "subtitle", "attachment", "video");
    return source;
  }

  // The fixture's video, then one 48 kHz tone as an AAC track for each duration in seconds.
  private Path sourceWithAacTracksLasting(int... seconds) throws Exception {
    copyMedia();
    var source = root.resolve("aac-tracks.mkv");
    var arguments = new ArrayList<>(List.of("-i", root.resolve("movie.mkv").toString()));
    for (var duration : seconds) {
      var tone = "sine=frequency=440:sample_rate=48000:duration=" + duration;
      arguments.addAll(List.of("-f", "lavfi", "-i", tone));
    }

    arguments.addAll(List.of("-map", "0:v:0"));
    for (var input = 1; input <= seconds.length; input++) {
      arguments.addAll(List.of("-map", input + ":a:0"));
    }

    arguments.addAll(List.of("-c:v", "copy", "-c:a", "aac"));
    runFfmpeg(arguments, source);
    return source;
  }

  // The fixture's video and 48 kHz AAC track, then its audio again as a 44.1 kHz AC-3 track.
  private Path sourceWithTwoAudioTracks() throws Exception {
    copyMedia();
    var source = root.resolve("two-audio-tracks.mkv");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-map",
            "0:v:0",
            "-map",
            "0:a:0",
            "-map",
            "0:a:0",
            "-c:v",
            "copy",
            "-c:a:0",
            "copy",
            "-c:a:1",
            "ac3",
            "-ar:a:1",
            "44100",
            "-metadata:s:a:0",
            "language=eng",
            "-metadata:s:a:1",
            "language=jpn"),
        source);
    return source;
  }

  private Path sourceWithCoverArtBeforeVideo() throws Exception {
    copyMedia();
    var cover = root.resolve("cover.png");
    runFfmpeg(List.of("-f", "lavfi", "-i", "color=red:s=64x64", "-frames:v", "1"), cover);
    var source = root.resolve("cover-first.mp4");
    runFfmpeg(
        List.of(
            "-i",
            root.resolve("movie.mkv").toString(),
            "-i",
            cover.toString(),
            "-map",
            "0:a:0",
            "-map",
            "0:v:0",
            "-map",
            "1:v:0",
            "-c",
            "copy",
            "-disposition:v:1",
            "attached_pic"),
        source);
    var bytes = Files.readAllBytes(source);
    var moov =
        TopLevelBoxes.of(bytes).stream()
            .filter(box -> box.type().equals("moov"))
            .findFirst()
            .orElseThrow();
    var body = Arrays.copyOfRange(bytes, moov.start() + 8, moov.end());
    var children = TopLevelBoxes.of(body);
    var reordered = new ByteArrayOutputStream();
    // FFmpeg assigns cover art a stream index when it encounters udta; box sizes stay unchanged.
    Stream.concat(
            children.stream().filter(box -> box.type().equals("udta")),
            children.stream().filter(box -> !box.type().equals("udta")))
        .forEach(box -> reordered.write(body, box.start(), box.size()));
    System.arraycopy(reordered.toByteArray(), 0, bytes, moov.start() + 8, body.length);
    Files.write(source, bytes);
    return source;
  }

  @ParameterizedTest(name = "{0}/{1}")
  @CsvSource({"24000, 1001", "30000, 1001"})
  @DisplayName("Should upload the exact output frame rate when an encoded attempt starts or seeks")
  void shouldUploadTheExactOutputFrameRateWhenAnEncodedAttemptStartsOrSeeks(
      int numerator, int denominator) throws Exception {
    copyMedia();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    withVideo(job, h264VideoFor(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, FIXTURE));
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(500_000);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(3)
        .setMediaSegmentCount(4)
        .setOutputFrameRate(
            Fraction.newBuilder().setNumerator(numerator).setDenominator(denominator));

    var initial = execute(engine(softwareCapabilities()), root, job.build());
    job.getExecutionBuilder().setStartSequenceNumber(2);
    job.setJobAttemptId(toProto(UUID.randomUUID()));
    var replacement = execute(engine(softwareCapabilities()), root, job.build());

    assertThat(replacement.names()).containsExactly("init.mp4", "segment2.m4s", "segment3.m4s");
    assertThat(replacement.segments())
        .containsEntry("init.mp4", initial.segments().get("init.mp4"));
    for (var uploads : List.of(initial, replacement)) {
      var media = playable(uploads.contentOf(uploads.names()));
      assertDecodes(media);
      var frameRate =
          runToCompletion(
              List.of(
                  "ffprobe",
                  "-v",
                  "error",
                  "-select_streams",
                  "v:0",
                  "-show_entries",
                  "stream=r_frame_rate",
                  "-of",
                  "default=noprint_wrappers=1:nokey=1",
                  media.toString()));
      assertThat(frameRate.strip()).isEqualTo(numerator + "/" + denominator);
    }
  }

  @ParameterizedTest(name = "{1}")
  @CsvSource({"FIELD_ORDER_TT, tff", "FIELD_ORDER_BB, bff"})
  @DisplayName(
      "Should upload progressive video with one frame per field in the source's field order when"
          + " an encode deinterlaces an interlaced source")
  void
      shouldUploadProgressiveVideoWithOneFramePerFieldInTheSourcesFieldOrderWhenAnEncodeDeinterlacesAnInterlacedSource(
          FieldOrder fieldOrder, String parity) throws Exception {
    var source = interlacedSource(parity);
    assertThat(idetMultiFrameCounts(source))
        .as("idet's reading of the generated source")
        .containsEntry(parity.toUpperCase(Locale.ROOT), INTERLACED_SOURCE_FRAMES);

    var uploads =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            interlacedSourceJob(source, fieldOrder).build());

    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(videoStreamEntry(media, "r_frame_rate")).isEqualTo("60000/1001");
    assertThat(videoStreamEntry(media, "field_order")).isEqualTo("progressive");
    assertThat(countedFrames(media)).isEqualTo(2 * INTERLACED_SOURCE_FRAMES);
    var againstThePictures = psnrAgainst(media, interlacedSourcePictures(), "");
    assertThat(againstThePictures)
        .as("PSNR against the pictures, over PSNR against the woven frames")
        .isGreaterThan(psnrAgainst(media, source, WOVEN_FRAMES_AT_THE_FIELD_RATE))
        // Deinterlacing with the other field first swaps the two frames of each field pair, so
        // each uploaded frame then resembles its pair partner more than the picture it should
        // show.
        .as("PSNR against the pictures, over PSNR against each picture's pair partner")
        .isGreaterThan(psnrAgainst(media, interlacedSourcePictures(), "shuffleframes=1 0,"));
  }

  @Test
  @DisplayName(
      "Should upload the same initialization segment and output frame rate when a replacement"
          + " attempt deinterlaces from a seek")
  void shouldUploadTheSameInitializationSegmentAndOutputFrameRateWhenAReplacementAttemptSeeks()
      throws Exception {
    var source = interlacedSource("tff");
    var job = interlacedSourceJob(source, FieldOrder.FIELD_ORDER_TT);

    var initial = execute(engine(softwareCapabilities()), source.getParent(), job.build());
    job.getExecutionBuilder().setStartSequenceNumber(INTERLACED_REPLACEMENT_START);
    job.setJobAttemptId(toProto(UUID.randomUUID()));
    var replacement = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(replacement.names()).containsExactly("init.mp4", "segment2.m4s");
    assertThat(replacement.segments())
        .containsEntry("init.mp4", initial.segments().get("init.mp4"));
    var media = playable(replacement.contentOf(replacement.names()));
    assertDecodes(media);
    assertThat(videoStreamEntry(media, "r_frame_rate")).isEqualTo("60000/1001");
    assertThat(videoStreamEntry(media, "field_order")).isEqualTo("progressive");
    // One segment of one frame per field.
    assertThat(countedFrames(media))
        .isEqualTo(2 * INTERLACED_SOURCE_FRAMES / INTERLACED_SOURCE_SEGMENT_COUNT);
    var framesBeforeTheReplacement =
        countedFrames(playable(initial.contentOf(initial.names()))) - countedFrames(media);
    var replacedFrames = "trim=start_frame=" + framesBeforeTheReplacement + ",";
    assertThat(psnrAgainst(media, interlacedSourcePictures(), replacedFrames))
        .as("PSNR against the pictures, over PSNR against the woven frames")
        .isGreaterThan(psnrAgainst(media, source, WOVEN_FRAMES_AT_THE_FIELD_RATE + replacedFrames));
  }

  // Interlaced video at 320x180, written one frame per field at 59.94 fps.
  private static VariantJob.Builder interlacedSourceJob(Path source, FieldOrder fieldOrder) {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    // 320x180 at 59.94 fps needs H.264 level 2.1.
    withVideo(
        job,
        forcedSoftwareEncode("h264", 21)
            .setDeinterlace(
                Deinterlace.newBuilder()
                    .setFieldOrder(fieldOrder)
                    .setOutput(DeinterlaceOutput.DEINTERLACE_OUTPUT_ONE_FRAME_PER_FIELD)));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder().getAudioBuilder().setMode(AudioMode.AUDIO_MODE_NONE);
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(1_000_000);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(3)
        .setMediaSegmentCount(INTERLACED_SOURCE_SEGMENT_COUNT)
        .setOutputFrameRate(Fraction.newBuilder().setNumerator(60000).setDenominator(1001));
    return job;
  }

  // The progressive 59.94 fps pictures whose fields the interlaced sources weave together.
  private static synchronized Path interlacedSourcePictures() throws Exception {
    return buildFixtureOnce(
        interlacedSources.resolve("pictures.mkv"),
        output ->
            runFfmpeg(
                List.of(
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc2=size=320x180:rate=60000/1001",
                    "-frames:v",
                    String.valueOf(2 * INTERLACED_SOURCE_FRAMES),
                    "-c:v",
                    "ffv1"),
                output));
  }

  // libx264 codes the woven frames as field pairs, with the given field first.
  private static synchronized Path interlacedSource(String parity) throws Exception {
    var pictures = interlacedSourcePictures();
    var interleave = parity.equals("tff") ? "interleave_top" : "interleave_bottom";
    return buildFixtureOnce(
        interlacedSources.resolve(parity + ".mp4"),
        output ->
            runFfmpeg(
                List.of(
                    "-i",
                    pictures.toString(),
                    "-vf",
                    "tinterlace=mode=" + interleave + ",setfield=" + parity,
                    "-c:v",
                    "libx264",
                    "-flags",
                    "+ildct+ilme",
                    "-x264opts",
                    parity + "=1",
                    "-qp",
                    "10",
                    "-g",
                    "30",
                    "-pix_fmt",
                    "yuv420p"),
                output));
  }

  private static Map<String, Integer> idetMultiFrameCounts(Path media) throws Exception {
    var output =
        runToCompletion(
            List.of(
                "ffmpeg",
                "-nostdin",
                "-hide_banner",
                "-i",
                media.toString(),
                "-vf",
                "idet",
                "-f",
                "null",
                "-"));
    // FFmpeg configures the filter graph twice and idet reports on each; the last report counts
    // the frames.
    var reports = IDET_MULTI_FRAME.matcher(output).results().toList();
    assertThat(reports).as(output).isNotEmpty();
    var counts = reports.getLast();
    return Map.of(
        "TFF", Integer.parseInt(counts.group(1)),
        "BFF", Integer.parseInt(counts.group(2)),
        "PROGRESSIVE", Integer.parseInt(counts.group(3)));
  }

  private static String videoStreamEntry(Path media, String entry) throws Exception {
    return runToCompletion(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=" + entry,
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                media.toString()))
        .strip();
  }

  private static int countedFrames(Path media) throws Exception {
    return Integer.parseInt(
        runToCompletion(
                List.of(
                    "ffprobe",
                    "-v",
                    "error",
                    "-count_frames",
                    "-select_streams",
                    "v:0",
                    "-show_entries",
                    "stream=nb_read_frames",
                    "-of",
                    "default=noprint_wrappers=1:nokey=1",
                    media.toString()))
            .strip());
  }

  // The average luma and chroma PSNR of the media against the reference after the reference
  // filter, comparing frames by their order.
  private static double psnrAgainst(Path media, Path reference, String referenceFilter)
      throws Exception {
    var output =
        runToCompletion(
            List.of(
                "ffmpeg",
                "-nostdin",
                "-hide_banner",
                "-i",
                media.toString(),
                "-i",
                reference.toString(),
                "-lavfi",
                "[0:v]setpts=N/TB/100[media];[1:v]"
                    + referenceFilter
                    + "setpts=N/TB/100[reference];[media][reference]psnr",
                "-f",
                "null",
                "-"));
    var matcher = PSNR_AVERAGE.matcher(output);
    assertThat(matcher.find()).as(output).isTrue();
    return Double.parseDouble(matcher.group(1));
  }

  @Test
  @DisplayName(
      "Should upload decodable AV1 within the bitrate budget when transcoding an H264 file")
  void shouldUploadDecodableAv1WithinTheBitrateBudgetWhenTranscodingAnH264File() throws Exception {
    copyMedia();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    // 320x180 at 24 fps needs AV1 level 2.0.
    withVideo(job, forcedSoftwareEncode("av1", 20));
    job.getDecisionBuilder()
        .setVideoCodecFamily("av1")
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec("aac")
        .setChannels(1)
        .setBitrateBitsPerSecond(64_000);
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(32_000);
    job.getExecutionBuilder().setMediaSegmentCount(FIXTURE_SEGMENT_COUNT);

    var uploads = execute(engine(realCapabilities()), root, job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(FIXTURE_SEGMENT_COUNT));
    // Six- and four-second segments at 32 kbps video + 64 kbps audio, with 20% HLS headroom.
    assertThat(uploads.segments().get("segment0.m4s")).hasSizeLessThanOrEqualTo(86_400);
    assertThat(uploads.segments().get("segment1.m4s")).hasSizeLessThanOrEqualTo(57_600);
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(video(media))
        .satisfies(
            video -> {
              assertThat(video.getCodec()).isEqualTo("av1");
              assertThat(video.getWidth()).isEqualTo(320);
              assertThat(video.getHeight()).isEqualTo(180);
            });
    assertThat(streams(media))
        .filteredOn(stream -> "audio".equals(stream.getCodecType()))
        .singleElement()
        .satisfies(
            audio -> {
              assertThat(audio.getCodec()).isEqualTo("aac");
              assertThat(audio.getChannels()).isEqualTo(1);
            });
  }

  @Test
  @DisplayName("Should upload 8-bit High profile H.264 when transcoding a 10-bit SDR source")
  void shouldUploadEightBitHighProfileH264WhenTranscodingATenBitSdrSource() throws Exception {
    var source = tenBitSdrSource();

    var uploads =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            tenBitSdrSourceJob(source, "h264").build());

    var configuration = AvcDecoderConfiguration.of(uploads.segments().get("init.mp4"));
    assertThat(configuration.profileIndication()).as("AVCProfileIndication (High)").isEqualTo(100);
    assertThat(configuration.chromaFormatIdc()).as("chroma_format_idc (4:2:0)").isEqualTo(1);
    assertThat(configuration.bitDepthLumaMinus8()).as("bit_depth_luma_minus8").isZero();
    assertThat(configuration.bitDepthChromaMinus8()).as("bit_depth_chroma_minus8").isZero();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"h264", "hevc", "av1"})
  @DisplayName("Should upload 8-bit 4:2:0 video when encoding a 10-bit SDR source")
  void shouldUploadEightBitYuv420pVideoWhenEncodingATenBitSdrSource(String codecFamily)
      throws Exception {
    var source = tenBitSdrSource();

    var uploads =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            tenBitSdrSourceJob(source, codecFamily).build());

    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(video(media).getCodec()).isEqualTo(codecFamily);
    assertThat(pixelFormatOf(media)).isEqualTo("yuv420p");
  }

  @Test
  @DisplayName("Should upload BT.709 limited 8-bit video when a PQ source is encoded to SDR")
  void shouldUploadBt709LimitedEightBitVideoWhenAPqSourceIsEncodedToSdr() throws Exception {
    var source = hdr10SourceWithStaticMetadataOnlyInItsRecord();
    var job = tenBitSdrSourceJob(source, "h264");
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(1).setMediaSegmentCount(2);
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setSourceDynamicRange(
            VideoDynamicRange.newBuilder().setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_PQ))
        .setOutputDynamicRange(
            VideoDynamicRange.newBuilder()
                .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_SDR)
                .setHdr10Plus(Presence.PRESENCE_ABSENT)
                .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance()));

    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertSdrVideo(media);
  }

  @ParameterizedTest(name = "{0} source, {1}")
  @CsvSource({
    "COMPATIBLE_BASE_SDR, h264",
    "COMPATIBLE_BASE_SDR, hevc",
    "COMPATIBLE_BASE_SDR, av1",
    "COMPATIBLE_BASE_UNSPECIFIED, h264",
    "COMPATIBLE_BASE_UNSPECIFIED, hevc",
    "COMPATIBLE_BASE_UNSPECIFIED, av1"
  })
  @DisplayName("Should upload BT.709 limited video when an SDR or unspecified source is encoded")
  void shouldUploadBt709LimitedVideoWhenAnSdrOrUnspecifiedSourceIsEncoded(
      CompatibleBase sourceBase, String codecFamily) throws Exception {
    var source = sdrColorSource(sourceBase);
    var job = tenBitSdrSourceJob(source, codecFamily);
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(1).setMediaSegmentCount(2);
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setSourceDynamicRange(VideoDynamicRange.newBuilder().setCompatibleBase(sourceBase));

    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertSdrVideo(media);
  }

  private Path sdrColorSource(CompatibleBase sourceBase) throws Exception {
    var source = root.resolve("sdr-color.mp4");
    var arguments =
        new ArrayList<>(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x36:rate=24:duration=2",
                "-c:v",
                "libx265",
                "-preset",
                "ultrafast",
                "-pix_fmt",
                "yuv420p10le",
                "-x265-params",
                "keyint=24:min-keyint=24:scenecut=0:log-level=error"));
    if (sourceBase == CompatibleBase.COMPATIBLE_BASE_SDR) {
      arguments.addAll(
          List.of(
              "-vf",
              "scale=in_range=tv:out_range=pc",
              "-color_range",
              "pc",
              "-color_primaries",
              "bt709",
              "-color_trc",
              "bt709",
              "-colorspace",
              "bt709"));
    }

    runFfmpeg(arguments, source);
    return source;
  }

  private static void assertSdrVideo(Path media) throws Exception {
    assertThat(
            videoStreamFields(
                media, "pix_fmt,color_range,color_space,color_transfer,color_primaries"))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "pix_fmt", "yuv420p",
                "color_range", "tv",
                "color_space", "bt709",
                "color_transfer", "bt709",
                "color_primaries", "bt709"));
  }

  @Test
  @DisplayName(
      "Should upload every chroma row of each picture when an encode at the source's height assumes"
          + " the BT.709 matrix of a source that names only its range")
  void shouldUploadEveryChromaRowWhenAnEncodeAtTheSourcesHeightAssumesTheBt709Matrix()
      throws Exception {
    var source = rangeOnlySource();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    withVideo(
        job,
        forcedSoftwareEncode("h264", RANGE_ONLY_VARIANT_LEVEL)
            .setAssumedSourceMatrix(MatrixCoefficients.MATRIX_COEFFICIENTS_BT709));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .setVideoCodecFamily("h264")
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_NONE);
    job.getVariantBuilder()
        .setWidth(RANGE_ONLY_WIDTH)
        .setHeight(RANGE_ONLY_HEIGHT)
        .setBitrateBitsPerSecond(4_000_000);
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(1).setMediaSegmentCount(2);

    var uploads =
        execute(
            engine(softwareCapabilities(), withHostFilterThreads(new ProcessBuilderLauncher())),
            root,
            job.build());

    assertThat(greenChromaRows(playable(uploads.contentOf(uploads.names())))).isEmpty();
  }

  // 2 s of 1280x720 H.264 at 24 fps, keyed every second, whose container names its limited range
  // and no primaries, transfer or matrix.
  private Path rangeOnlySource() throws Exception {
    var source = root.resolve("range-only.mkv");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=%dx%d:rate=24:duration=2".formatted(RANGE_ONLY_WIDTH, RANGE_ONLY_HEIGHT),
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p",
            "-x264-params",
            "keyint=24:min-keyint=24:scenecut=0",
            "-color_range",
            "tv"),
        source);
    return source;
  }

  // FFmpeg slices each filter over min(CPUs + 1, 16) threads unless told otherwise. A CI runner
  // has fewer CPUs, so the encode asks for the 16 that a host with 15 or more CPUs runs.
  private static ProcessLauncher withHostFilterThreads(ProcessLauncher launcher) {
    return (command, jobAttemptId) -> {
      var adjusted = new ArrayList<>(command);
      adjusted.addAll(1, List.of("-filter_threads", String.valueOf(HOST_FILTER_THREADS)));
      return launcher.launch(adjusted, jobAttemptId);
    };
  }

  // Each chroma row of the media's decoded pictures whose every U and V sample is under 40: a
  // green line, which testsrc2 never draws.
  private List<ChromaRow> greenChromaRows(Path media) throws Exception {
    var pictures = Files.createTempFile(root, "pictures", ".yuv");
    runFfmpeg(
        List.of("-i", media.toString(), "-map", "0:v:0", "-pix_fmt", "yuv420p", "-f", "rawvideo"),
        pictures);
    var samples = Files.readAllBytes(pictures);
    var pictureSize = RANGE_ONLY_WIDTH * RANGE_ONLY_HEIGHT * 3 / 2;
    assertThat(samples).as("whole decoded pictures").isNotEmpty();
    assertThat(samples.length % pictureSize).as("whole decoded pictures").isZero();
    return IntStream.range(0, samples.length / pictureSize)
        .boxed()
        .flatMap(
            picture ->
                IntStream.range(0, RANGE_ONLY_HEIGHT / 2)
                    .mapToObj(row -> new ChromaRow(picture, row)))
        .filter(row -> row.isGreenIn(samples))
        .toList();
  }

  private record ChromaRow(int picture, int row) {
    private static final int CHROMA_WIDTH = RANGE_ONLY_WIDTH / 2;
    private static final int CHROMA_PLANE_SIZE = CHROMA_WIDTH * RANGE_ONLY_HEIGHT / 2;
    private static final int GREEN_CHROMA_CEILING = 40;

    private boolean isGreenIn(byte[] samples) {
      var lumaPlaneSize = RANGE_ONLY_WIDTH * RANGE_ONLY_HEIGHT;
      var u =
          picture * (lumaPlaneSize + 2 * CHROMA_PLANE_SIZE) + lumaPlaneSize + row * CHROMA_WIDTH;
      var v = u + CHROMA_PLANE_SIZE;
      return IntStream.range(0, CHROMA_WIDTH)
          .allMatch(
              x ->
                  (samples[u + x] & 0xFF) < GREEN_CHROMA_CEILING
                      && (samples[v + x] & 0xFF) < GREEN_CHROMA_CEILING);
    }
  }

  @ParameterizedTest(name = "{0} source, {1}")
  @CsvSource({
    "COMPATIBLE_BASE_PQ, h264",
    "COMPATIBLE_BASE_PQ, hevc",
    "COMPATIBLE_BASE_PQ, av1",
    "COMPATIBLE_BASE_HLG, h264",
    "COMPATIBLE_BASE_HLG, hevc",
    "COMPATIBLE_BASE_HLG, av1"
  })
  @DisplayName(
      "Should upload matching SDR initialization without HDR metadata when an HDR encode seeks")
  void shouldUploadMatchingSdrInitializationWithoutHdrMetadataWhenAnHdrEncodeSeeks(
      CompatibleBase sourceBase, String codecFamily) throws Exception {
    var source = hdrColorSource(sourceBase);
    addAmbientViewingEnvironment(source);
    assertThat(video(source).getDynamicRange().getCompatibleBase()).isEqualTo(sourceBase);
    assertThat(videoStreamFields(source, "color_primaries,color_space"))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("color_primaries", "bt2020", "color_space", "bt2020nc"));
    assertThat(streamSideData(source)).contains("Ambient viewing environment");
    assertThat(frameSideDataPerFrame(source))
        .isNotEmpty()
        .allSatisfy(sideData -> assertThat(sideData).contains("Ambient viewing environment"));
    if (sourceBase == CompatibleBase.COMPATIBLE_BASE_PQ) {
      assertThat(frameSideDataPerFrame(source))
          .anySatisfy(
              sideData ->
                  assertThat(sideData)
                      .contains("Mastering display metadata", "Content light level metadata"));
    }

    var fromStart = tenBitSdrSourceJob(source, codecFamily);
    fromStart.getExecutionBuilder().setTargetSegmentDurationSeconds(1).setMediaSegmentCount(3);
    fromStart
        .getDecisionBuilder()
        .getVideoBuilder()
        .setSourceDynamicRange(VideoDynamicRange.newBuilder().setCompatibleBase(sourceBase));
    var replacement = fromStart.clone();
    replacement.setJobAttemptId(toProto(UUID.randomUUID()));
    replacement.getExecutionBuilder().setStartSequenceNumber(2);

    var initialUploads = execute(engine(softwareCapabilities()), root, fromStart.build());
    var replacementUploads = execute(engine(softwareCapabilities()), root, replacement.build());

    assertThat(replacementUploads.names()).containsExactly("init.mp4", "segment2.m4s");
    assertThat(replacementUploads.segments())
        .containsEntry("init.mp4", initialUploads.segments().get("init.mp4"));
    assertSdrUploads(initialUploads);
    assertSdrUploads(replacementUploads);
  }

  private Path assertSdrUploads(MediaUploads uploads) throws Exception {
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertSdrVideo(media);
    assertThat(streamSideData(media))
        .doesNotContain(
            "Ambient viewing environment",
            "Mastering display metadata",
            "Content light level metadata");
    assertThat(frameSideDataPerFrame(media))
        .allSatisfy(
            sideData ->
                assertThat(sideData)
                    .doesNotContain(
                        "Ambient viewing environment",
                        "Mastering display metadata",
                        "Content light level metadata"));
    for (var box : List.of("amve", "mdcv", "clli", "dvcC", "dvvC")) {
      assertThat(
              indexOf(uploads.segments().get("init.mp4"), box.getBytes(StandardCharsets.US_ASCII)))
          .as("the SDR initialization segment's %s box", box)
          .isNegative();
    }

    return media;
  }

  private Path hdrColorSource(CompatibleBase sourceBase) throws Exception {
    var source = root.resolve("hdr-color.mp4");
    var transfer =
        switch (sourceBase) {
          case COMPATIBLE_BASE_PQ -> "smpte2084";
          case COMPATIBLE_BASE_HLG -> "arib-std-b67";
          default -> throw new IllegalArgumentException("An HDR fixture requires PQ or HLG");
        };
    var metadata =
        sourceBase == CompatibleBase.COMPATIBLE_BASE_PQ
            ? ":master-display="
                + HDR10_MASTERING_DISPLAY.x265Parameter()
                + ":max-cll="
                + HDR10_CONTENT_LIGHT_LEVEL.x265Parameter()
            : "";
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x36:rate=24:duration=3",
            "-vf",
            "setparams=color_primaries=bt2020:color_trc=" + transfer + ":colorspace=bt2020nc",
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p10le",
            "-color_primaries",
            "bt2020",
            "-color_trc",
            transfer,
            "-colorspace",
            "bt2020nc",
            "-x265-params",
            "keyint=24:min-keyint=24:scenecut=0:log-level=error" + metadata),
        source);
    return source;
  }

  // FFmpeg reads amve but has no option to write it. These generated files have one video track
  // and moov after mdat, so extending the sample entry does not move any media chunk.
  private static void addAmbientViewingEnvironment(Path source) throws Exception {
    var original = Files.readAllBytes(source);
    assertThat(TopLevelBoxes.of(original))
        .extracting(Box::type)
        .containsSubsequence("mdat", "moov");
    var stsd = indexOf(original, "stsd".getBytes(StandardCharsets.US_ASCII));
    assertThat(ByteBuffer.wrap(original).getInt(stsd + 8)).as("sample entry count").isEqualTo(1);
    var entry = sampleEntryTypeIndex(original) - 4;
    var insertAt = entry + ByteBuffer.wrap(original).getInt(entry);
    var ambient =
        ByteBuffer.allocate(16)
            .putInt(16)
            .put("amve".getBytes(StandardCharsets.US_ASCII))
            .putInt(1_000_000)
            .putShort((short) 15635)
            .putShort((short) 16450)
            .array();
    var amended = ByteBuffer.allocate(original.length + ambient.length);
    amended
        .put(original, 0, insertAt)
        .put(ambient)
        .put(original, insertAt, original.length - insertAt);
    for (var type : List.of("moov", "trak", "mdia", "minf", "stbl", "stsd")) {
      var start = indexOf(original, type.getBytes(StandardCharsets.US_ASCII)) - 4;
      assertThat(start).as("the generated source's %s box", type).isNotNegative();
      amended.putInt(start, amended.getInt(start) + ambient.length);
    }

    amended.putInt(entry, amended.getInt(entry) + ambient.length);
    Files.write(source, amended.array());
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"h264", "hevc", "av1"})
  @DisplayName(
      "Should encode the SDR compatible base when a Dolby Vision profile 8.2 source is encoded")
  void shouldEncodeTheSdrCompatibleBaseWhenADolbyVisionProfile82SourceIsEncoded(String codecFamily)
      throws Exception {
    var source = sampleEntryFixture(DOLBY_VISION_FIXTURE, "dvh1");
    assertThat(
            runToCompletion(
                List.of(
                    "ffprobe",
                    "-v",
                    "error",
                    "-select_streams",
                    "v:0",
                    "-show_entries",
                    "stream_side_data=dv_profile,dv_bl_signal_compatibility_id",
                    "-of",
                    "default=noprint_wrappers=1",
                    source.toString())))
        .contains("dv_profile=8", "dv_bl_signal_compatibility_id=2");
    assertThat(frameSideDataPerFrame(source))
        .isNotEmpty()
        .allSatisfy(sideData -> assertThat(sideData).contains("Dolby Vision RPU Data"));
    var job = tenBitSdrSourceJob(source, codecFamily);
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(1).setMediaSegmentCount(2);
    job.getVariantBuilder().setWidth(64).setHeight(64);
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setSourceDynamicRange(
            VideoDynamicRange.newBuilder()
                .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_SDR)
                .setHdr10Plus(Presence.PRESENCE_ABSENT)
                .setDolbyVisionPresent(
                    DolbyVisionPresent.newBuilder()
                        .setDeclared(
                            DolbyVisionConfiguration.newBuilder()
                                .setProfile(8)
                                .setBaseLayerCompatibilityId(2)
                                .setBaseLayer(true)
                                .setRpu(true))
                        .setObservedRpu(Presence.PRESENCE_PRESENT)));

    var uploads = execute(engine(softwareCapabilities()), root, job.build());

    var media = assertSdrUploads(uploads);
    assertThat(streamSideData(media)).doesNotContain("DOVI configuration record");
    assertThat(frameSideDataPerFrame(media))
        .allSatisfy(sideData -> assertThat(sideData).doesNotContain("Dolby Vision RPU Data"));
  }

  @ParameterizedTest(name = "{0}, {1} audio, start {2}")
  @MethodSource("rpuLayoutsAudioCodecsAndStarts")
  @DisplayName(
      "Should upload what one FFmpeg encodes from the source whose RPUs follow their pictures when"
          + " a Dolby Vision profile 5 source's samples start with RPUs")
  void
      shouldUploadWhatOneFfmpegEncodesFromTheSourceWhoseRpusFollowTheirPicturesWhenADolbyVisionProfile5SourcesSamplesStartWithRpus(
          RpuLayout layout, String sourceAudioCodec, int startSequenceNumber) throws Exception {
    var rpusAhead = rpuLayoutSource(layout, sourceAudioCodec);
    var rpusBehind = rpuLayoutSource(RpuLayout.BEHIND_THEIR_PICTURE, sourceAudioCodec);
    var aheadCommands = new CopyOnWriteArrayList<List<String>>();
    var behindCommands = new CopyOnWriteArrayList<List<String>>();

    var fromRpusAhead =
        execute(
            engine(
                softwareCapabilities(),
                capturingCommands(
                    withX264ThreadsOfOne(new ProcessBuilderLauncher()), aheadCommands)),
            rpusAhead.getParent(),
            profile5Job(rpusAhead, layout.placement(), startSequenceNumber).build());
    var fromRpusBehind =
        execute(
            engine(
                softwareCapabilities(),
                capturingCommands(
                    withX264ThreadsOfOne(new ProcessBuilderLauncher()), behindCommands)),
            rpusBehind.getParent(),
            profile5Job(
                    rpusBehind,
                    DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_AFTER_OWN_PICTURE,
                    startSequenceNumber)
                .build());

    assertThat(mediaFfmpegsOf(aheadCommands))
        .as("FFmpegs for the source whose RPUs start samples")
        .hasSize(2);
    assertThat(mediaFfmpegsOf(behindCommands))
        .as("FFmpegs for the source whose RPUs follow pictures")
        .hasSize(1);
    assertThat(fromRpusAhead.names())
        .containsExactlyElementsOf(fromRpusBehind.names())
        .hasSize(PROFILE_5_SEGMENT_COUNT - startSequenceNumber + 1);
    assertThat(fromRpusAhead.segments())
        .containsEntry("init.mp4", fromRpusBehind.segments().get("init.mp4"));
    for (var name : fromRpusBehind.names()) {
      assertThat(samplesByTrackOf(fromRpusAhead, name))
          .as(name)
          .isEqualTo(samplesByTrackOf(fromRpusBehind, name));
    }
  }

  // The copy of a profile 5 source carries only the source's video, so its MP4 muxer writes each
  // packet as it comes. A copy that also carried audio wrote nothing until the audio's first
  // sample, and its first fragment then held every picture that the demuxer read before that
  // sample. The decode time of the keyframe at 20 s, which B-frames follow, lies before its
  // presentation time, so a seek there lands the MP4 demuxer on the keyframe at 10 s: 8 s of
  // pictures, 79.0 MB on the pinned FFmpeg, over the 32 MiB that the mover reads. Without the
  // server's keyframe position, the worker's search reads from the keyframe at 20 s.
  @ParameterizedTest(name = "server's keyframe presented by {0}")
  @NullSource
  @ValueSource(strings = "20.5")
  @DisplayName(
      "Should upload what one FFmpeg encodes when the copy of a profile 5 MP4 source with B-frames"
          + " reads more pictures before its seek than the mover reads in one fragment")
  void
      shouldUploadWhatOneFfmpegEncodesWhenTheCopyOfAProfile5Mp4SourceWithBFramesReadsMorePicturesBeforeItsSeekThanTheMoverReadsInOneFragment(
          BigDecimal keyframePresentedBy) throws Exception {
    var source = largePictureHevcSource();
    var job = largePictureJob(source);
    if (keyframePresentedBy != null) {
      setSeekPosition(
          job.getExecutionBuilder(),
          decodeTimeOfTheLastKeyframePresentedBy(source, keyframePresentedBy));
    }

    assertEncodeOfTheCopyUploadsWhatOneFfmpegEncodes(source, job);
  }

  // A full encode of the large-picture source from segment 7, at 21 s on a 3 s period.
  private static VariantJob.Builder largePictureJob(Path source) {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    withVideo(job, forcedSoftwareEncode("h264", TINY_VARIANT_LEVELS.get("h264")));
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec("aac")
        .setChannels(1)
        .setBitrateBitsPerSecond(64_000);
    job.getVariantBuilder().setWidth(64).setHeight(36).setBitrateBitsPerSecond(100_000);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(SLOT_SECONDS)
        .setMediaSegmentCount(LARGE_PICTURE_SOURCE_SECONDS / SLOT_SECONDS)
        .setStartSequenceNumber(LARGE_PICTURE_REPLACEMENT_START_SEQUENCE_NUMBER);
    return job;
  }

  // 24 s of 512x288 10-bit HEVC at 24 fps whose lossless noise makes each picture about 330 KB,
  // with 3 B-frames and keyframes only at 0, 10 and 20 s, and a 440 Hz tone, in MP4.
  private static synchronized Path largePictureHevcSource() throws Exception {
    return buildFixtureOnce(
        largePictureSources.resolve("large-pictures.mp4"),
        output ->
            runFfmpeg(
                List.of(
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc2=size=512x288:rate=24,noise=alls=100:allf=t+u",
                    "-f",
                    "lavfi",
                    "-i",
                    "sine=frequency=440:sample_rate=48000",
                    "-t",
                    String.valueOf(LARGE_PICTURE_SOURCE_SECONDS),
                    "-pix_fmt",
                    "yuv420p10le",
                    "-c:v",
                    "libx265",
                    "-x265-params",
                    "lossless=1:keyint=100000:min-keyint=1:scenecut=0:bframes=3:log-level=error",
                    "-forced-idr",
                    "1",
                    "-force_key_frames",
                    "0,10,20",
                    "-tag:v",
                    "hvc1",
                    "-c:a",
                    "aac",
                    "-b:a",
                    "96k"),
                output));
  }

  static Stream<Arguments> rpuLayoutsAudioCodecsAndStarts() {
    return Stream.of(RpuLayout.AHEAD_OF_THE_NEXT_PICTURE, RpuLayout.AHEAD_OF_EVERY_PICTURE)
        .flatMap(
            layout ->
                Stream.of("aac", "ac3", "eac3", "flac", "alac", "libopus")
                    .flatMap(
                        codec -> Stream.of(0, 2).map(start -> Arguments.of(layout, codec, start))));
  }

  // The packets of the upload and its initialization segment.
  private List<Packet> packetsOf(MediaUploads uploads, String name) throws Exception {
    return FfprobePackets.of(uploads.contentOf(List.of("init.mp4", name)), root);
  }

  private static VariantJob.Builder profile5Job(
      Path source, DolbyVisionRpuPlacement rpuPlacement, int startSequenceNumber) {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    withVideo(job, forcedSoftwareEncode("h264", TINY_VARIANT_LEVELS.get("h264")));
    withProfile5Source(job, rpuPlacement);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec("aac")
        .setChannels(1)
        .setBitrateBitsPerSecond(64_000);
    job.getVariantBuilder().setWidth(64).setHeight(36).setBitrateBitsPerSecond(100_000);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(PROFILE_5_PERIOD_SECONDS)
        .setMediaSegmentCount(PROFILE_5_SEGMENT_COUNT)
        .setStartSequenceNumber(startSequenceNumber);
    return job;
  }

  // Dolby Vision profile 5 HEVC, whose samples place each picture's RPU as rpuPlacement says, in a
  // container whose packets carry presentation times.
  private static void withProfile5Source(
      VariantJob.Builder job, DolbyVisionRpuPlacement rpuPlacement) {
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setSourceCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
        .setSourcePacketsCarryPresentationTimes(true)
        .setSourceDynamicRange(
            VideoDynamicRange.newBuilder()
                .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_NONE)
                .setHdr10Plus(Presence.PRESENCE_ABSENT)
                .setDolbyVisionPresent(
                    DolbyVisionPresent.newBuilder()
                        .setObservedRpu(Presence.PRESENCE_PRESENT)
                        .setRpuPlacement(rpuPlacement)));
  }

  @ParameterizedTest(name = "{0}, {1}, start {2}")
  @MethodSource("sourceContainersEncodingModesAndStarts")
  @DisplayName(
      "Should upload the packets one FFmpeg encodes from the source when the encode reads the"
          + " source's fragmented MP4 copy")
  void
      shouldUploadThePacketsOneFfmpegEncodesFromTheSourceWhenTheEncodeReadsTheSourcesFragmentedMp4Copy(
          String container, TranscodeMode mode, int startSequenceNumber) throws Exception {
    var source = seekableHevcSource(container);
    var job = seekableSourceJob(source, mode);
    job.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);

    assertEncodeOfTheCopyUploadsWhatOneFfmpegEncodes(source, job);
  }

  @ParameterizedTest(name = "{0}, start {1}")
  @MethodSource("encodingModesAndStarts")
  @DisplayName(
      "Should upload the packets one FFmpeg encodes from the source when the encode reads the"
          + " fragmented MP4 copy of a variable-frame-rate Matroska source whose video reorders"
          + " pictures")
  void
      shouldUploadThePacketsOneFfmpegEncodesFromTheSourceWhenTheEncodeReadsTheFragmentedMp4CopyOfAVariableFrameRateMatroskaSourceWhoseVideoReordersPictures(
          TranscodeMode mode, int startSequenceNumber) throws Exception {
    var source = variableFrameRateHevcSource();
    var job = seekableSourceJob(source, mode);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(PROFILE_5_PERIOD_SECONDS)
        .setMediaSegmentCount(PROFILE_5_SEGMENT_COUNT)
        .setStartSequenceNumber(startSequenceNumber);

    assertEncodeOfTheCopyUploadsWhatOneFfmpegEncodes(source, job);
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("displayChangesAndContainers")
  @DisplayName(
      "Should upload what one FFmpeg encodes, turned and cropped as the source's container says,"
          + " when the encode reads the fragmented MP4 copy of a rotated or cropped source")
  void
      shouldUploadWhatOneFfmpegEncodesTurnedAndCroppedAsTheSourcesContainerSaysWhenTheEncodeReadsTheFragmentedMp4CopyOfARotatedOrCroppedSource(
          DisplayChange change, String container) throws Exception {
    var source = displayChangedSource(change, container);
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getVariantBuilder().setHeight(DISPLAY_SOURCE_HEIGHT / 2);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(PROFILE_5_PERIOD_SECONDS)
        .setMediaSegmentCount(PROFILE_5_SEGMENT_COUNT);

    var fromTheCopy = assertEncodeOfTheCopyUploadsWhatOneFfmpegEncodes(source, job);

    assertThat(dimensionsOf(fromTheCopy)).isEqualTo(change.encodedDimensions());
  }

  // libx264's frame threads under a bitrate cap make its rate control depend on when each frame
  // arrives, which differs between one FFmpeg and the encode of the copy once frames take more than
  // an instant to encode; with one thread, the same frames encode to the same packets.
  private static ProcessLauncher withX264ThreadsOfOne(ProcessLauncher launcher) {
    return (command, jobAttemptId) -> {
      var encoder = command.indexOf("libx264");
      if (encoder < 0) {
        return launcher.launch(command, jobAttemptId);
      }

      var adjusted = new ArrayList<>(command);
      adjusted.addAll(encoder + 1, List.of("-threads:v", "1"));
      return launcher.launch(adjusted, jobAttemptId);
    };
  }

  static Stream<Arguments> displayChangesAndContainers() {
    return Arrays.stream(DisplayChange.values())
        .flatMap(
            change -> Stream.of("mp4", "mkv").map(container -> Arguments.of(change, container)));
  }

  // What the source's container says of its 320x180 pictures, and the size of their encode at half
  // that height, whose width FFmpeg rounds to an even number from the turned and cropped aspect.
  private enum DisplayChange {
    ROTATED(true, false, "50x90"),
    CROPPED(false, true, "144x90"),
    ROTATED_AND_CROPPED(true, true, "56x90");

    private final boolean rotated;
    private final boolean cropped;
    private final String encodedDimensions;

    DisplayChange(boolean rotated, boolean cropped, String encodedDimensions) {
      this.rotated = rotated;
      this.cropped = cropped;
      this.encodedDimensions = encodedDimensions;
    }

    String encodedDimensions() {
      return encodedDimensions;
    }
  }

  private String dimensionsOf(MediaUploads uploads) throws Exception {
    var media = playable(uploads.contentOf(uploads.names()));
    return runToCompletion(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=width,height",
                "-of",
                "csv=p=0:s=x",
                media.toString()))
        .strip();
  }

  // HEVC with noise, in MP4 whose display matrix turns the pictures 90 degrees, or whose clap box
  // crops 32, 96, 20 and 40 pixels from their left, right, top and bottom, to 192x120, or both.
  // The Matroska source carries the MP4 source's streams, with its rotation and cropping.
  private static synchronized Path displayChangedSource(DisplayChange change, String container)
      throws Exception {
    var name = change.name().toLowerCase(Locale.ROOT);
    var source = seekableSources.resolve(name + "." + container);
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var mp4 = seekableSources.resolve(name + ".mp4");
    if (!generatedSeekableSources.contains(mp4)) {
      writeDisplayChangedMp4(change, mp4);
      generatedSeekableSources.add(mp4);
    }

    if (!container.equals("mp4")) {
      runFfmpeg(List.of("-i", mp4.toString(), "-map", "0", "-c", "copy"), source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  private static void writeDisplayChangedMp4(DisplayChange change, Path mp4) throws Exception {
    var input = new ArrayList<String>();
    if (change.rotated) {
      input.addAll(List.of("-display_rotation", "90"));
    }

    input.addAll(List.of("-i", displaySource().toString(), "-c", "copy"));
    runFfmpeg(input, mp4);
    if (change.cropped) {
      cropInPlace(mp4);
    }
  }

  private static synchronized Path displaySource() throws Exception {
    var source = seekableSources.resolve("display.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc2=size=320x" + DISPLAY_SOURCE_HEIGHT + ":rate=24",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE,
              "-t",
              String.valueOf(PROFILE_5_PERIOD_SECONDS * PROFILE_5_SEGMENT_COUNT),
              "-c:v",
              "libx265",
              "-x265-params",
              "keyint=24:min-keyint=24:log-level=error",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // Inserts the clap box into the video sample entry of an MP4 whose moov follows its mdat, so no
  // chunk offset moves, and grows every box that holds the entry by its size.
  private static void cropInPlace(Path mp4) throws IOException {
    var bytes = Files.readAllBytes(mp4);
    var enclosing = new ArrayList<Integer>();
    var position = 0;
    var end = bytes.length;
    for (var type : List.of("moov", "trak", "mdia", "minf", "stbl", "stsd")) {
      position = childOf(bytes, position, end, type);
      enclosing.add(position);
      end = position + ByteBuffer.wrap(bytes, position, 4).getInt();
      position += type.equals("stsd") ? 16 : 8;
    }

    var entry = position;
    enclosing.add(entry);
    var entryEnd = entry + ByteBuffer.wrap(bytes, entry, 4).getInt();
    var width = ByteBuffer.wrap(bytes, entry + 32, 2).getShort();
    var height = ByteBuffer.wrap(bytes, entry + 34, 2).getShort();
    var clap =
        ByteBuffer.allocate(40)
            .putInt(40)
            .put("clap".getBytes(StandardCharsets.US_ASCII))
            .putInt(width - 32 - 96)
            .putInt(1)
            .putInt(height - 20 - 40)
            .putInt(1)
            .putInt(32 - 96)
            .putInt(2)
            .putInt(20 - 40)
            .putInt(2)
            .array();
    var cropped = new ByteArrayOutputStream();
    cropped.write(bytes, 0, entryEnd);
    cropped.writeBytes(clap);
    cropped.write(bytes, entryEnd, bytes.length - entryEnd);
    var result = ByteBuffer.wrap(cropped.toByteArray());
    for (var box : enclosing) {
      result.putInt(box, result.getInt(box) + clap.length);
    }

    Files.write(mp4, result.array());
  }

  // The position of the first child of the type between the positions; the movie holds one video
  // track, its first trak.
  private static int childOf(byte[] bytes, int start, int end, String type) {
    for (var position = start; position < end; ) {
      var size = ByteBuffer.wrap(bytes, position, 4).getInt();
      var found = new String(bytes, position + 4, 4, StandardCharsets.US_ASCII);
      if (found.equals(type)) {
        return position;
      }

      position += size;
    }

    throw new AssertionError("no " + type + " between " + start + " and " + end);
  }

  static Stream<Arguments> encodingModesAndStarts() {
    return Stream.of(
            TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE,
            TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .flatMap(mode -> Stream.of(0, 2).map(start -> Arguments.of(mode, start)));
  }

  // Runs the profile 5 job once as one FFmpeg, whose source's RPUs follow their pictures, and once
  // as the encode of the source's copy, whose RPUs may start samples, each with libx264 on one
  // thread, and compares their initialization segments and the times and bytes of their samples.
  private MediaUploads assertEncodeOfTheCopyUploadsWhatOneFfmpegEncodes(
      Path source, VariantJob.Builder job) throws Exception {
    withProfile5Source(job, DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_AFTER_OWN_PICTURE);
    var oneFfmpeg =
        execute(
            engine(softwareCapabilities(), withX264ThreadsOfOne(new ProcessBuilderLauncher())),
            source.getParent(),
            job.build());
    withProfile5Source(job, DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE);
    job.setJobAttemptId(toProto(UUID.randomUUID()));
    var commands = new CopyOnWriteArrayList<List<String>>();

    var fromTheCopy =
        execute(
            engine(
                softwareCapabilities(),
                capturingCommands(withX264ThreadsOfOne(new ProcessBuilderLauncher()), commands)),
            source.getParent(),
            job.build());

    assertThat(mediaFfmpegsOf(commands))
        .as("the FFmpegs of the attempt that reads the copy")
        .hasSize(2);
    assertThat(fromTheCopy.names()).containsExactlyElementsOf(oneFfmpeg.names());
    assertThat(fromTheCopy.segments())
        .containsEntry("init.mp4", oneFfmpeg.segments().get("init.mp4"));
    for (var name : oneFfmpeg.names()) {
      assertThat(samplesByTrackOf(fromTheCopy, name))
          .as(name)
          .isEqualTo(samplesByTrackOf(oneFfmpeg, name));
    }

    return fromTheCopy;
  }

  static Stream<Arguments> sourceContainersEncodingModesAndStarts() {
    return sourceContainersModesAndStarts()
        .filter(
            arguments ->
                ((TranscodeMode) arguments.get()[1]) == TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE
                    || ((TranscodeMode) arguments.get()[1])
                        == TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
  }

  private enum RpuLayout {
    BEHIND_THEIR_PICTURE(DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_AFTER_OWN_PICTURE),
    AHEAD_OF_THE_NEXT_PICTURE(DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE),
    AHEAD_OF_EVERY_PICTURE(DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE);

    private final DolbyVisionRpuPlacement placement;

    RpuLayout(DolbyVisionRpuPlacement placement) {
      this.placement = placement;
    }

    DolbyVisionRpuPlacement placement() {
      return placement;
    }
  }

  // A 10-bit HEVC source with audio of the codec that holds a stand-in Dolby Vision RPU for each
  // picture: after its picture, or behind the access unit delimiter of the next picture, as
  // mkvmerge wrote it before version 57, or behind the delimiter of every picture, as that layout
  // reads once its start is cut away and as a layout whose RPUs start their own pictures would
  // read. Its stand-in RPUs carry no reshaping, so the decoder applies none whichever layout it
  // reads, and both sources decode to the same pictures.
  private static synchronized Path rpuLayoutSource(RpuLayout layout, String audioCodec)
      throws Exception {
    var layoutName = layout.name().toLowerCase(Locale.ROOT);
    return buildFixtureOnce(
        rpuLayoutSources.resolve(layoutName + "-" + audioCodec + ".mp4"),
        output -> {
          var withRpus = rpuLayoutSources.resolve(layoutName + ".hevc");
          Files.write(withRpus, withStandInRpus(Files.readAllBytes(rpuLayoutPictures()), layout));
          runFfmpeg(
              List.of(
                  "-i",
                  withRpus.toString(),
                  "-f",
                  "lavfi",
                  "-i",
                  "sine=frequency=440:sample_rate=48000",
                  "-map",
                  "0:v",
                  "-map",
                  "1:a",
                  "-c:v",
                  "copy",
                  "-bsf:v",
                  "setts=pts=N*1/24/TB:dts=N*1/24/TB",
                  "-c:a",
                  audioCodec,
                  "-shortest"),
              output);
        });
  }

  private static synchronized Path rpuLayoutPictures() throws Exception {
    return buildFixtureOnce(
        rpuLayoutSources.resolve("pictures.hevc"),
        output ->
            runFfmpeg(
                List.of(
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc2=size=64x36:rate=24",
                    "-t",
                    String.valueOf(PROFILE_5_PERIOD_SECONDS * PROFILE_5_SEGMENT_COUNT),
                    "-pix_fmt",
                    "yuv420p10le",
                    "-c:v",
                    "libx265",
                    "-x265-params",
                    "keyint=24:min-keyint=24:bframes=0:aud=1:log-level=error",
                    "-f",
                    "hevc"),
                output));
  }

  // Each access unit starts at its delimiter. The last picture's RPU has no next picture to
  // precede.
  private static byte[] withStandInRpus(byte[] pictures, RpuLayout layout) {
    var accessUnits = annexBAccessUnits(pictures);
    var withRpus = new ByteArrayOutputStream();
    for (var index = 0; index < accessUnits.size(); index++) {
      var accessUnit = accessUnits.get(index);
      if (layout == RpuLayout.BEHIND_THEIR_PICTURE) {
        withRpus.writeBytes(accessUnit);
        withRpus.writeBytes(STAND_IN_RPU);
        continue;
      }

      var delimiterEnd = accessUnitDelimiterEnd(accessUnit);
      withRpus.write(accessUnit, 0, delimiterEnd);
      if (layout == RpuLayout.AHEAD_OF_EVERY_PICTURE || index > 0) {
        withRpus.writeBytes(STAND_IN_RPU);
      }

      withRpus.write(accessUnit, delimiterEnd, accessUnit.length - delimiterEnd);
    }

    return withRpus.toByteArray();
  }

  private static List<byte[]> annexBAccessUnits(byte[] stream) {
    var starts = new ArrayList<Integer>();
    for (var offset = 0; offset + 4 < stream.length; offset++) {
      var startCode = stream[offset] == 0 && stream[offset + 1] == 0 && stream[offset + 2] == 1;
      if (startCode
          && hevcNalUnitType(Arrays.copyOfRange(stream, offset + 3, offset + 4))
              == ACCESS_UNIT_DELIMITER) {
        starts.add(offset > 0 && stream[offset - 1] == 0 ? offset - 1 : offset);
      }
    }

    assertThat(starts).as("access unit delimiters").isNotEmpty().startsWith(0);
    starts.add(stream.length);
    return IntStream.range(0, starts.size() - 1)
        .mapToObj(index -> Arrays.copyOfRange(stream, starts.get(index), starts.get(index + 1)))
        .toList();
  }

  // The delimiter is a start code, a two-byte NAL unit header and one byte of payload.
  private static int accessUnitDelimiterEnd(byte[] accessUnit) {
    var startCodeLength = accessUnit[2] == 1 ? 3 : 4;
    return startCodeLength + 3;
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"h264, avc1, High, 40", "hevc, hvc1, Main, 120", "av1, av01, Main, 8"})
  @DisplayName(
      "Should write the forced codec profile, level and tier in 8-bit 4:2:0 when a software encoder"
          + " encodes")
  void shouldWriteTheForcedCodecProfileLevelAndTierInEightBitFourTwoZeroWhenASoftwareEncoderEncodes(
      String codecFamily, String sampleEntry, String profile, int probedLevel) throws Exception {
    var source = tenBitSdrSource();
    // Level 4.0, far above the level each encoder chooses for 64x36 on its own.
    var job = tenBitSdrSourceJob(source, codecFamily);
    withVideo(job, forcedSoftwareEncode(codecFamily, 40));

    // ffprobe reports no tier. The tier is checked because the job completes: the producer refuses
    // an initialization segment whose codec string, with its L, M or H tier letter, differs.
    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(videoStreamFields(media, "codec_tag_string,profile,level,pix_fmt"))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "codec_tag_string",
                sampleEntry,
                "profile",
                profile,
                "level",
                String.valueOf(probedLevel),
                "pix_fmt",
                "yuv420p"));
  }

  @Test
  @DisplayName(
      "Should report an output mismatch and upload nothing when a real encode declares another"
          + " level than the job's codec string")
  void
      shouldReportAnOutputMismatchAndUploadNothingWhenARealEncodeDeclaresAnotherLevelThanTheJobsCodecString()
          throws Exception {
    var source = tenBitSdrSource();
    var job = tenBitSdrSourceJob(source, "h264");
    withVideo(job, forcedSoftwareEncode("h264", 40).setCodecString("avc1.64000B"));

    var failure =
        executeExpectingFailure(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(failure.failure().getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
    assertThat(failure.uploads().names()).isEmpty();
  }

  @ParameterizedTest(name = "{0} source")
  @ValueSource(strings = {"mp4", "mkv", "ts"})
  @DisplayName("Should write hvc1 when a worker copies libx265 HEVC from a real source")
  void shouldWriteHvc1WhenAWorkerCopiesLibx265HevcFromARealSource(String container)
      throws Exception {
    // libx265 at 64x36 writes Main at level 1.0. FFmpeg's mp4 muxer writes its own default, hev1,
    // for this MP4 source and for every copy of HEVC from Matroska or MPEG-TS.
    var source = root.resolve("hevc." + container);
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x36:rate=24:duration=" + SAMPLE_ENTRY_SOURCE_SECONDS,
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p",
            "-x265-params",
            "keyint=24:min-keyint=24:scenecut=0:log-level=error"),
        source);

    var media = copiedMedia(source, "hvc1.1.6.L30.90");

    assertThat(videoStreamFields(media, "codec_tag_string"))
        .containsEntry("codec_tag_string", "hvc1");
  }

  // When FFmpeg's DASH muxer flushes each fragment, the mp4 muxer gives a fragment's first sample
  // the previous fragment's end time. After an open-GOP keyframe, that is the time of a leading
  // picture, decoded after the keyframe but shown before it, so two pictures share one
  // presentation time and none shows at the keyframe's. Chromium can then drop the fragment.
  @ParameterizedTest(name = "{0} source")
  @ValueSource(strings = {"mp4", "mkv", "ts"})
  @DisplayName(
      "Should keep every presentation time of the source when a worker copies open-GOP HEVC whose"
          + " keyframes have leading pictures")
  void shouldKeepEveryPresentationTimeOfTheSourceWhenAWorkerCopiesOpenGopHevc(String container)
      throws Exception {
    var source = openGopHevcSource(container);
    var sourcePackets = fromTheFirstKeyframe(videoPackets(source));
    assertThat(keyframesFollowedByLeadingPictures(sourcePackets))
        .as("keyframes after the first whose next picture in decode order shows before them")
        .isPositive();

    var copiedPackets = fromTheFirstKeyframe(videoPackets(copiedMedia(source, "hvc1.1.6.L30.90")));

    assertThat(copiedPackets)
        .extracting(VideoPacket::presentationTime)
        .doesNotHaveDuplicates()
        .usingElementComparator(WITHIN_PRINTED_ROUNDING)
        .containsExactlyElementsOf(presentationTimes(sourcePackets));
    assertThat(presentationTimes(keyframesOf(copiedPackets)))
        .usingElementComparator(WITHIN_PRINTED_ROUNDING)
        .containsExactlyElementsOf(presentationTimes(keyframesOf(sourcePackets)));
  }

  @Test
  @DisplayName(
      "Should decode the last segment when copied open-GOP video ends at a keyframe with leading pictures")
  void shouldDecodeTheLastSegmentWhenCopiedOpenGopVideoEndsAtAKeyframeWithLeadingPictures()
      throws Exception {
    var source = openGopHevcSource("mp4");
    var job = sampleEntryCopyJob(source, "hvc1.1.6.L30.90");
    job.getExecutionBuilder()
        .setMediaSegmentCount(2)
        .addAllSegmentStartTicks(List.of(0L, 30_030L))
        .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(30_000))
        .getAdvertisedEndBuilder()
        .setSeconds(1)
        .setNanos(668_333_333);

    var uploads = execute(engine(realCapabilities()), root, job.build());

    assertThat(uploads.names()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    var content = uploads.contentOf(uploads.names());
    assertDecodes(playable(content));
    var decoded = decodedPictures(content);
    var original = decodedPictures(Files.readAllBytes(source));
    assertThat(decoded).hasSize(46);
    assertThat(decoded.stream().map(DecodedPicture::md5).toList())
        .containsExactlyElementsOf(
            original.subList(0, decoded.size()).stream().map(DecodedPicture::md5).toList());

    var replacement = job.clone().setJobAttemptId(toProto(UUID.randomUUID()));
    replacement.getExecutionBuilder().setStartSequenceNumber(1);
    var replacementUploads = execute(engine(realCapabilities()), root, replacement.build());

    assertThat(replacementUploads.names()).containsExactly("init.mp4", "segment1.m4s");
    var replacementContent = replacementUploads.contentOf(replacementUploads.names());
    assertThat(videoSamplesOf(replacementUploads, "segment1.m4s"))
        .usingRecursiveFieldByFieldElementComparatorIgnoringFields("decodeTime")
        .containsExactlyElementsOf(videoSamplesOf(uploads, "segment1.m4s"));
    assertThat(decodedPictures(replacementContent).stream().map(DecodedPicture::md5).toList())
        .containsExactlyElementsOf(
            original.subList(30, 46).stream().map(DecodedPicture::md5).toList());
    assertDecodes(playable(replacementContent));
  }

  // libx265 at 29.97 fps, whose open GOPs make each keyframe after the first a CRA picture with
  // B-frames as leading pictures.
  private Path openGopHevcSource(String container) throws Exception {
    var source = root.resolve("open-gop-hevc." + container);
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x36:rate=30000/1001:duration=" + SAMPLE_ENTRY_SOURCE_SECONDS,
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p",
            "-x265-params",
            "keyint=10:min-keyint=10:scenecut=0:bframes=4:open-gop=1:log-level=error"),
        source);
    return source;
  }

  // The packets in decode order, timed from the first keyframe: the copy moves its whole timeline
  // by the source's frame reordering, which shifts every picture alike.
  private static List<VideoPacket> fromTheFirstKeyframe(List<VideoPacket> packets) {
    var firstKeyframe = packets.getFirst();
    assertThat(firstKeyframe.keyframe())
        .as("the first packet in decode order is a keyframe")
        .isTrue();
    return packets.stream()
        .map(packet -> packet.onTimelineStartingAt(firstKeyframe.presentationTime()))
        .toList();
  }

  private static long keyframesFollowedByLeadingPictures(List<VideoPacket> packets) {
    return IntStream.range(1, packets.size() - 1)
        .filter(index -> packets.get(index).keyframe())
        .filter(index -> packets.get(index + 1).showsBefore(packets.get(index)))
        .count();
  }

  private static List<VideoPacket> keyframesOf(List<VideoPacket> packets) {
    return packets.stream().filter(VideoPacket::keyframe).toList();
  }

  private static List<BigDecimal> presentationTimes(List<VideoPacket> packets) {
    return packets.stream().map(VideoPacket::presentationTime).toList();
  }

  // Sources whose parameter sets travel only in the samples, under the sample entry that the
  // source names: hev1 and avc3 as GPAC wrote them, and dvhe and dvav renamed from them.
  @ParameterizedTest(name = "{1} source")
  @CsvSource({
    "hev1-parameter-sets-in-samples.mp4, hev1, hvc1.1.6.L30.90, hvc1",
    "hev1-parameter-sets-in-samples.mp4, dvhe, hvc1.1.6.L30.90, hvc1",
    "avc3-parameter-sets-in-samples.mp4, avc3, avc1.42C00A, avc1",
    "avc3-parameter-sets-in-samples.mp4, dvav, avc1.42C00A, avc1"
  })
  @DisplayName(
      "Should move the source's parameter sets into the record of every attempt when the source"
          + " carries them only in its samples")
  void
      shouldMoveTheSourcesParameterSetsIntoTheRecordOfEveryAttemptWhenTheSourceCarriesThemOnlyInItsSamples(
          String fixture, String sourceSampleEntry, String codecString, String sampleEntry)
          throws Exception {
    var source = sampleEntryFixture(fixture, sourceSampleEntry);
    var fromStart = sampleEntryCopyJob(source, codecString);
    var replacement = sampleEntryCopyJob(source, codecString);
    replacement.getExecutionBuilder().setStartSequenceNumber(1);

    // The producer refuses a record that lacks the parameter sets its sample entry promises, so
    // each attempt completes only when FFmpeg moved them into the record.
    var fromStartUploads = execute(engine(realCapabilities()), root, fromStart.build());
    var replacementUploads = execute(engine(realCapabilities()), root, replacement.build());

    var media = playable(fromStartUploads.contentOf(fromStartUploads.names()));
    assertDecodes(media);
    assertThat(videoStreamFields(media, "codec_tag_string"))
        .containsEntry("codec_tag_string", sampleEntry);
    assertThat(replacementUploads.segments())
        .as("the replacement attempt's initialization segment")
        .containsEntry("init.mp4", fromStartUploads.segments().get("init.mp4"));
  }

  @Test
  @DisplayName(
      "Should upload the same initialization segment from every attempt when the SEI messages of"
          + " a source's keyframes differ")
  void
      shouldUploadTheSameInitializationSegmentFromEveryAttemptWhenTheSeiMessagesOfASourcesKeyframesDiffer()
          throws Exception {
    // Each keyframe of the fixture repeats libx265's version message, a user-data SEI message,
    // before its parameter sets. The second keyframe's copy now names another build.
    var source = sampleEntryFixture("hev1-parameter-sets-in-samples.mp4", "hev1");
    var bytes = Files.readAllBytes(source);
    var version = "x265 (build 216)".getBytes(StandardCharsets.US_ASCII);
    var first = indexOf(bytes, version);
    var second = indexOf(Arrays.copyOfRange(bytes, first + 1, bytes.length), version) + first + 1;
    assertThat(second).as("the second keyframe's version message").isGreaterThan(first);
    bytes[second + version.length - 2] = '7';
    Files.write(source, bytes);
    var fromStart = sampleEntryCopyJob(source, "hvc1.1.6.L30.90");
    var replacement = sampleEntryCopyJob(source, "hvc1.1.6.L30.90");
    replacement.getExecutionBuilder().setStartSequenceNumber(1);

    var fromStartUploads = execute(engine(realCapabilities()), root, fromStart.build());
    var replacementUploads = execute(engine(realCapabilities()), root, replacement.build());

    assertDecodes(playable(replacementUploads.contentOf(replacementUploads.names())));
    assertThat(replacementUploads.segments())
        .as("the replacement attempt's initialization segment")
        .containsEntry("init.mp4", fromStartUploads.segments().get("init.mp4"));
    var changedVersion = "x265 (build 217)".getBytes(StandardCharsets.US_ASCII);
    assertThat(indexOf(replacementUploads.segments().get("segment1.m4s"), changedVersion))
        .as("the version message in the first keyframe of the replacement attempt")
        .isNotNegative();
  }

  // FFmpeg's raw HEVC reader keeps the first zero of a four-byte start code in the NAL unit before
  // it, and its mp4 muxer writes those units into the record, though a NAL unit never ends in a
  // zero byte (ITU-T H.265 7.4.2). The samples' own parameter sets pass through the copy.
  @ParameterizedTest(name = "keeps every packet's bytes: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should deliver the source's parameter sets without trailing zero bytes in the record, and in"
          + " every keyframe sample, when a worker copies HEVC that FFmpeg muxed from four-byte"
          + " start codes")
  void shouldDeliverTheParameterSetsWithoutTrailingZerosWhenAWorkerCopiesHevcFromFourByteStartCodes(
      boolean keepsPacketBytes) throws Exception {
    var source = hvc1MuxedFromRawStream();
    var job = sampleEntryCopyJob(source.path(), "hvc1.1.6.L30.90");
    job.getDecisionBuilder().getVideoBuilder().setCopyKeepsPacketBytes(keepsPacketBytes);

    var uploads = execute(engine(realCapabilities()), root, job.build());

    var delivered = uploads.contentOf(uploads.names());
    assertDecodes(playable(delivered));
    assertThat(completeParameterSetArraysOf(uploads.segments().get("init.mp4")))
        .as("the complete parameter set arrays of the delivered record")
        .containsExactlyElementsOf(source.parameterSets());
    assertThat(videoSamples(delivered))
        .as("the delivered video samples")
        .hasSize(SAMPLE_ENTRY_SOURCE_SECONDS * SAMPLE_ENTRY_SOURCE_FRAME_RATE)
        .filteredOn(Mp4Samples.Sample::isSync)
        .hasSize(SAMPLE_ENTRY_SOURCE_SECONDS)
        .allSatisfy(
            keyframe ->
                assertThat(inBandParameterSetsOf(keyframe))
                    .as("the parameter sets of a delivered keyframe sample")
                    .containsAll(source.parameterSets()));
  }

  // hevc_mp4toannexb inserts the source's record in front of each keyframe, not the record that the
  // worker delivers, and the mp4 muxer leaves a unit the zero that ends it in front of a four-byte
  // start code. The in-band copies of the record's parameter sets therefore keep the trailing zero
  // that the delivered record drops: the copy passes in-band parameter sets through as FFmpeg
  // wrote them, and removing it would mean rewriting every keyframe sample.
  @Test
  @DisplayName(
      "Should deliver the source record's parameter sets with their trailing zero in front of every"
          + " keyframe when the Annex B filter inserts them")
  void shouldDeliverTheSourceRecordsParameterSetsWithTheirTrailingZeroInFrontOfEveryKeyframe()
      throws Exception {
    var source = hvc1MuxedFromRawStream();
    var sourceRecord =
        hexOf(parameterSetsInOrder(hevcRecordNalUnits(Files.readAllBytes(source.path()))));

    var uploads =
        execute(
            engine(realCapabilities()),
            root,
            sampleEntryCopyJob(source.path(), "hvc1.1.6.L30.90").build());

    assertThat(sourceRecord)
        .as("the parameter sets of the source's record")
        .anyMatch(unit -> unit.endsWith("00"));
    assertThat(videoSamples(uploads.contentOf(uploads.names())))
        .filteredOn(Mp4Samples.Sample::isSync)
        .hasSize(SAMPLE_ENTRY_SOURCE_SECONDS)
        .allSatisfy(
            keyframe ->
                assertThat(hexOf(parameterSetsInOrder(lengthPrefixedNalUnitsOf(keyframe.data()))))
                    .as("the parameter sets of a delivered keyframe sample, as delivered")
                    .startsWith(sourceRecord.toArray(String[]::new)));
  }

  /** A written source and its parameter sets in the order of their types, in upper-case hex. */
  private record WrittenHevcSource(Path path, List<String> parameterSets) {}

  // libx265 repeats the parameter sets at every keyframe of the raw stream. Each NAL unit then
  // follows a four-byte start code, as a stream that a tool assembles unit by unit does, and FFmpeg
  // muxes the stream under hvc1.
  private WrittenHevcSource hvc1MuxedFromRawStream() throws Exception {
    var units = annexBNalUnitsOf(rawHevcStream("in-band-parameter-sets.hevc", "aud=1"));
    var fourByteStartCodes = root.resolve("in-band-parameter-sets-4.hevc");
    Files.write(fourByteStartCodes, withFourByteStartCodes(units));
    var source = root.resolve("in-band-parameter-sets.mp4");
    muxHevc(fourByteStartCodes, source);
    var sourceBytes = Files.readAllBytes(source);
    assertThat(parameterSetsOf(hevcRecordNalUnits(sourceBytes)))
        .as("the parameter sets of the source's record")
        .anyMatch(unit -> unit.endsWith("00"));
    assertThat(nalUnitsOfFirstPicture(sourceBytes, firstChunkOffset(sourceBytes)))
        .as("the NAL units of the source's first keyframe sample")
        .extracting(WorkerMediaSmokeTest::hevcNalUnitType)
        .contains(HEVC_VPS, HEVC_SPS, HEVC_PPS);
    return new WrittenHevcSource(source, parameterSetsOf(units));
  }

  // A stream whose parameter sets change keeps the new ones only in its samples, and the pictures
  // after them refer to them. The copy passes every in-band parameter set through, whether it runs
  // the Annex B filter or keeps every packet's bytes, so its samples hold the bytes of FFmpeg's own
  // copy's and its pictures decode as theirs do.
  @ParameterizedTest(name = "keeps every packet's bytes: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should deliver the samples and pictures of FFmpeg's own copy when a worker copies HEVC whose"
          + " samples change its PPS and change it back")
  void shouldDeliverPicturesThatDecodeAsFfmpegsOwnCopyWhenAWorkerCopiesHevcThatChangesItsPpsAndBack(
      boolean keepsPacketBytes) throws Exception {
    var source = changingPpsSource();

    var uploads =
        execute(
            engine(realCapabilities()), root, changingPpsCopyJob(source, keepsPacketBytes).build());

    var delivered = uploads.contentOf(uploads.names());
    var ffmpegsCopy = source.ffmpegsCopy(keepsPacketBytes);
    assertThat(decodedPictureHashes(ffmpegsCopy))
        .as("FFmpeg's own copy, decoded")
        .containsExactlyElementsOf(decodedPictureHashes(source.path()));
    assertThat(videoSampleBytesOf(delivered))
        .as("the bytes of the delivered video samples")
        .hasSize(CHANGING_PPS_PICTURES)
        .containsExactlyElementsOf(videoSampleBytesOf(Files.readAllBytes(ffmpegsCopy)));
    assertThat(decodedPictureHashes(playable(delivered)))
        .hasSize(CHANGING_PPS_PICTURES)
        .containsExactlyElementsOf(decodedPictureHashes(ffmpegsCopy));
    assertThat(videoSamples(delivered))
        .flatExtracting(WorkerMediaSmokeTest::inBandParameterSetsOf)
        .as("the parameter sets that the delivered samples carry")
        .contains(source.changedPps());
  }

  // A player that seeks starts a segment's decoder from the initialization segment's record, which
  // holds the first PPS; each segment of the changed stretch carries the changed PPS itself.
  @ParameterizedTest(name = "keeps every packet's bytes: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should deliver segments that each decode alone as the same pictures of FFmpeg's own copy"
          + " when a worker copies HEVC whose samples change its PPS and change it back")
  void
      shouldDeliverSegmentsThatEachDecodeAloneAsFfmpegsOwnCopyWhenAWorkerCopiesHevcThatChangesItsPps(
          boolean keepsPacketBytes) throws Exception {
    var source = changingPpsSource();

    var uploads =
        execute(
            engine(realCapabilities()), root, changingPpsCopyJob(source, keepsPacketBytes).build());

    assertEachSegmentDecodesAloneAs(
        uploads, decodedPictureHashes(source.ffmpegsCopy(keepsPacketBytes)));
  }

  // hevc_mp4toannexb puts the record's parameter sets in front of a keyframe sample's first unit
  // when that unit is a parameter set, so the sample's own parameter sets follow the record's and
  // replace them in the decoder.
  @Test
  @DisplayName(
      "Should deliver the record's parameter sets and then the sample's own in the keyframe sample"
          + " that changes the PPS when a worker copies HEVC whose samples change its PPS")
  void shouldDeliverTheRecordsParameterSetsAndThenTheSamplesOwnInTheKeyframeThatChangesThePps()
      throws Exception {
    var source = changingPpsSource();

    var uploads =
        execute(engine(realCapabilities()), root, changingPpsCopyJob(source, false).build());

    var changingSegment =
        uploads.contentOf(List.of("init.mp4", segmentName(SAMPLE_ENTRY_SOURCE_SECONDS)));
    var expected = new ArrayList<>(source.recordParameterSets());
    expected.addAll(source.changedParameterSets());
    assertThat(inBandParameterSetsOf(videoSamples(changingSegment).getFirst()))
        .as("the parameter sets of the keyframe sample that opens the changed stretch")
        .containsExactlyElementsOf(expected);
  }

  // A raw HEVC elementary stream in MPEG-TS reaches the mp4 muxer as Annex B, which the muxer
  // converts to length-prefixed units itself, and the Annex B filter leaves it as it is. Upstream
  // FFmpeg's muxer drops every parameter set of an hvc1 sample there (filter_ps); the pinned fork
  // keeps them, so the changed PPS stays in band and each segment decodes alone as the source does.
  @Test
  @DisplayName(
      "Should deliver the changed PPS in band and segments that each decode alone as the source when"
          + " a worker copies HEVC from MPEG-TS whose samples change its PPS")
  void shouldDeliverTheChangedPpsInBandWhenAWorkerCopiesHevcFromMpegTsWhoseSamplesChangeItsPps()
      throws Exception {
    var first = rawHevcStream("ts-first-pps.hevc", "cbqpoffs=0");
    var second = rawHevcStream("ts-second-pps.hevc", "cbqpoffs=2");
    var changedPps = parameterSetsOf(annexBNalUnitsOf(second)).getLast();
    var joined = root.resolve("ts-changing-pps.hevc");
    Files.write(joined, concat(first, second));
    var source = root.resolve("changing-pps.ts");
    runFfmpeg(
        List.of(
            "-f",
            "hevc",
            "-framerate",
            String.valueOf(SAMPLE_ENTRY_SOURCE_FRAME_RATE),
            "-i",
            joined.toString(),
            "-c",
            "copy",
            "-f",
            "mpegts"),
        source);
    var job = sampleEntryCopyJob(source, "hvc1.1.6.L30.90");
    job.getExecutionBuilder().setMediaSegmentCount(2 * SAMPLE_ENTRY_SOURCE_SECONDS);

    var uploads = execute(engine(realCapabilities()), root, job.build());

    var delivered = uploads.contentOf(uploads.names());
    assertThat(videoSamples(delivered))
        .flatExtracting(WorkerMediaSmokeTest::inBandParameterSetsOf)
        .as("the parameter sets that the delivered samples carry")
        .contains(changedPps);
    var decoded = decodedPictureHashes(source);
    assertThat(decodedPictureHashes(playable(delivered)))
        .hasSize(2 * SAMPLE_ENTRY_SOURCE_SECONDS * SAMPLE_ENTRY_SOURCE_FRAME_RATE)
        .containsExactlyElementsOf(decoded);
    assertEachSegmentDecodesAloneAs(uploads, decoded);
  }

  // Each media segment, after the initialization segment alone, decodes as its second of the
  // pictures.
  private void assertEachSegmentDecodesAloneAs(MediaUploads uploads, List<String> pictures)
      throws Exception {
    var segments = pictures.size() / SAMPLE_ENTRY_SOURCE_FRAME_RATE;
    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(segments));
    for (var number = 0; number < segments; number++) {
      var alone = playable(uploads.contentOf(List.of("init.mp4", segmentName(number))));
      assertThat(decodedPictureHashes(alone))
          .as("the pictures of segment %d decoded alone", number)
          .containsExactlyElementsOf(
              pictures.subList(
                  number * SAMPLE_ENTRY_SOURCE_FRAME_RATE,
                  (number + 1) * SAMPLE_ENTRY_SOURCE_FRAME_RATE));
    }
  }

  /**
   * An hvc1 source of three libx265 stretches, the second with another PPS, and FFmpeg's own
   * fragmented copies of it.
   *
   * @param filteredCopy FFmpeg's copy through the Annex B filter
   * @param keptCopy FFmpeg's copy that keeps every packet's bytes
   * @param recordParameterSets the parameter sets of the first stretch, which the record holds
   * @param changedParameterSets the parameter sets of the second stretch
   */
  @Builder
  private record ChangingPpsSource(
      Path path,
      Path filteredCopy,
      Path keptCopy,
      List<String> recordParameterSets,
      List<String> changedParameterSets) {

    String changedPps() {
      return changedParameterSets.getLast();
    }

    Path ffmpegsCopy(boolean keepsPacketBytes) {
      return keepsPacketBytes ? keptCopy : filteredCopy;
    }
  }

  private ChangingPpsSource changingPpsSource() throws Exception {
    var first = rawHevcStream("first-pps.hevc", "cbqpoffs=0");
    var second = rawHevcStream("second-pps.hevc", "cbqpoffs=2");
    var recordParameterSets = parameterSetsOf(annexBNalUnitsOf(first));
    var changedParameterSets = parameterSetsOf(annexBNalUnitsOf(second));
    assertThat(changedParameterSets.getLast())
        .as("the PPS of the second stretch")
        .isNotEqualTo(recordParameterSets.getLast());
    var joined = root.resolve("changing-pps.hevc");
    Files.write(joined, concat(first, second, first));
    var source = root.resolve("changing-pps.mp4");
    muxHevc(joined, source);
    var filteredCopy = root.resolve("changing-pps-filtered-copy.mp4");
    fragmentedCopy(source, List.of("-bsf:v", "hevc_mp4toannexb"), filteredCopy);
    var keptCopy = root.resolve("changing-pps-kept-copy.mp4");
    fragmentedCopy(source, List.of(), keptCopy);
    return ChangingPpsSource.builder()
        .path(source)
        .filteredCopy(filteredCopy)
        .keptCopy(keptCopy)
        .recordParameterSets(recordParameterSets)
        .changedParameterSets(changedParameterSets)
        .build();
  }

  private static VariantJob.Builder changingPpsCopyJob(
      ChangingPpsSource source, boolean keepsPacketBytes) {
    var job = sampleEntryCopyJob(source.path(), "hvc1.1.6.L30.90");
    job.getDecisionBuilder().getVideoBuilder().setCopyKeepsPacketBytes(keepsPacketBytes);
    job.getExecutionBuilder()
        .setMediaSegmentCount(CHANGING_PPS_STRETCHES * SAMPLE_ENTRY_SOURCE_SECONDS);
    return job;
  }

  // FFmpeg's own fragmented hvc1 copy of the source's video, with the extra arguments.
  private static void fragmentedCopy(Path source, List<String> arguments, Path copy)
      throws Exception {
    var command = new ArrayList<>(List.of("-i", source.toString(), "-map", "0:v", "-c", "copy"));
    command.addAll(arguments);
    command.addAll(
        List.of(
            "-tag:v",
            "hvc1",
            "-movflags",
            "frag_keyframe+empty_moov+default_base_moof",
            "-f",
            "mp4"));
    runFfmpeg(command, copy);
  }

  // The bytes of each video sample, in decode order, in upper-case hex.
  private static List<String> videoSampleBytesOf(byte[] media) {
    return videoSamples(media).stream()
        .map(sample -> lengthPrefixedNalUnitsOf(sample.data()))
        .map(
            units ->
                units.stream()
                    .map(unit -> HexFormat.of().withUpperCase().formatHex(unit))
                    .collect(Collectors.joining(" ")))
        .toList();
  }

  // Muxes a raw HEVC stream under hvc1 with FFmpeg.
  private static void muxHevc(Path stream, Path mp4) throws Exception {
    runFfmpeg(
        List.of(
            "-f",
            "hevc",
            "-framerate",
            String.valueOf(SAMPLE_ENTRY_SOURCE_FRAME_RATE),
            "-i",
            stream.toString(),
            "-c",
            "copy",
            "-tag:v",
            "hvc1",
            "-f",
            "mp4"),
        mp4);
  }

  // The parameter sets that the video sample carries, in order, each in upper-case hex without its
  // trailing zero bytes. The in-band copies of the record's parameter sets that hevc_mp4toannexb
  // inserts keep a trailing zero that the source's own do not; the tests that use this compare
  // which parameter sets a sample carries, and the changing-PPS copy also compares its samples'
  // bytes exactly.
  private static List<String> inBandParameterSetsOf(Mp4Samples.Sample sample) {
    return lengthPrefixedNalUnitsOf(sample.data()).stream()
        .filter(unit -> HEVC_PARAMETER_SET_TYPES.contains(hevcNalUnitType(unit)))
        .map(WorkerMediaSmokeTest::hexWithoutTrailingZeroBytes)
        .toList();
  }

  // The MD5 of each decoded picture of the media's video, in output order.
  private static List<String> decodedPictureHashes(Path media) throws Exception {
    var hashes = Files.createTempFile(longSources, "pictures", ".framemd5");
    runFfmpeg(List.of("-i", media.toString(), "-map", "0:v", "-f", "framemd5"), hashes);
    return Files.readAllLines(hashes).stream()
        .filter(line -> !line.startsWith("#"))
        .map(line -> line.substring(line.lastIndexOf(',') + 1).trim())
        .toList();
  }

  // A NAL unit in upper-case hex without the zero bytes that end it, which belong to the byte
  // stream (ITU-T H.265 7.4.2).
  private static String hexWithoutTrailingZeroBytes(byte[] unit) {
    var end = unit.length;
    while (end > 2 && unit[end - 1] == 0) {
      end--;
    }

    return HexFormat.of().withUpperCase().formatHex(unit, 0, end);
  }

  // A raw libx265 stream of SAMPLE_ENTRY_SOURCE_SECONDS that repeats its parameter sets at every
  // keyframe, encoded with the extra x265 parameter.
  private byte[] rawHevcStream(String name, String x265Parameter) throws Exception {
    var encoded = root.resolve(name);
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x64:rate=%d:duration=%d"
                .formatted(SAMPLE_ENTRY_SOURCE_FRAME_RATE, SAMPLE_ENTRY_SOURCE_SECONDS),
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-x265-params",
            "keyint=%d:min-keyint=%d:scenecut=0:bframes=0:repeat-headers=1:log-level=error:%s"
                .formatted(
                    SAMPLE_ENTRY_SOURCE_FRAME_RATE, SAMPLE_ENTRY_SOURCE_FRAME_RATE, x265Parameter),
            "-f",
            "hevc"),
        encoded);
    return Files.readAllBytes(encoded);
  }

  // The NAL units of an Annex B byte stream, each without the zero bytes that end it, which belong
  // to the byte stream (ITU-T H.265 7.4.2 and B.2).
  private static List<byte[]> annexBNalUnitsOf(byte[] stream) {
    var starts = new ArrayList<Integer>();
    for (var index = 0; index + 2 < stream.length; index++) {
      if (stream[index] == 0 && stream[index + 1] == 0 && stream[index + 2] == 1) {
        starts.add(index + 3);
      }
    }

    var units = new ArrayList<byte[]>();
    for (var index = 0; index < starts.size(); index++) {
      var end = index + 1 < starts.size() ? starts.get(index + 1) - 3 : stream.length;
      while (end > starts.get(index) && stream[end - 1] == 0) {
        end--;
      }

      units.add(Arrays.copyOfRange(stream, starts.get(index), end));
    }

    return units;
  }

  private static byte[] concat(byte[]... parts) {
    var joined = new ByteArrayOutputStream();
    for (var part : parts) {
      joined.writeBytes(part);
    }

    return joined.toByteArray();
  }

  private static byte[] withFourByteStartCodes(List<byte[]> units) {
    var stream = new ByteArrayOutputStream();
    for (var unit : units) {
      stream.writeBytes(new byte[] {0, 0, 0, 1});
      stream.writeBytes(unit);
    }

    return stream.toByteArray();
  }

  // The VPS, SPS and PPS among the NAL units, in their order and as they are.
  private static List<byte[]> parameterSetsInOrder(List<byte[]> nalUnits) {
    return nalUnits.stream()
        .filter(unit -> HEVC_PARAMETER_SET_TYPES.contains(hevcNalUnitType(unit)))
        .toList();
  }

  private static List<String> hexOf(List<byte[]> nalUnits) {
    return nalUnits.stream().map(unit -> HexFormat.of().withUpperCase().formatHex(unit)).toList();
  }

  // The distinct VPS, SPS and PPS among the NAL units, ordered by type, in upper-case hex.
  private static List<String> parameterSetsOf(List<byte[]> nalUnits) {
    return nalUnits.stream()
        .filter(unit -> HEVC_PARAMETER_SET_TYPES.contains(hevcNalUnitType(unit)))
        .sorted(Comparator.comparingInt(WorkerMediaSmokeTest::hevcNalUnitType))
        .map(unit -> HexFormat.of().withUpperCase().formatHex(unit))
        .distinct()
        .toList();
  }

  // The NAL units of every complete VPS, SPS and PPS array of the first hvcC record (ISO/IEC
  // 14496-15 8.3.2.1.2), in upper-case hex.
  private static List<String> completeParameterSetArraysOf(byte[] mp4) {
    var hvcC = indexOf(mp4, "hvcC".getBytes(StandardCharsets.US_ASCII));
    assertThat(hvcC).as("the hvcC box").isNotNegative();
    var configuration = ByteBuffer.wrap(mp4).position(hvcC + 4 + HVCC_FIELDS_BEFORE_ARRAYS);
    var arrays = Byte.toUnsignedInt(configuration.get());
    var parameterSets = new ArrayList<String>();
    for (var array = 0; array < arrays; array++) {
      parameterSets.addAll(completeParameterSetsOfArray(configuration));
    }

    return parameterSets;
  }

  // The NAL units, in upper-case hex, of the array at the record's position when it is a complete
  // VPS, SPS or PPS array; the position moves past the array.
  private static List<String> completeParameterSetsOfArray(ByteBuffer configuration) {
    var header = Byte.toUnsignedInt(configuration.get());
    var count = Short.toUnsignedInt(configuration.getShort());
    var units = new ArrayList<String>();
    for (var nalUnit = 0; nalUnit < count; nalUnit++) {
      var bytes = new byte[Short.toUnsignedInt(configuration.getShort())];
      configuration.get(bytes);
      units.add(HexFormat.of().withUpperCase().formatHex(bytes));
    }

    var type = header & 0x3F;
    var completeParameterSets = (header & 0x80) != 0 && HEVC_PARAMETER_SET_TYPES.contains(type);
    return completeParameterSets ? units : List.of();
  }

  // The NAL units of a sample whose NAL units each follow a four-byte length.
  private static List<byte[]> lengthPrefixedNalUnitsOf(ByteBuffer sample) {
    var reading = sample.duplicate();
    var units = new ArrayList<byte[]>();
    while (reading.remaining() >= Integer.BYTES) {
      var unit = new byte[reading.getInt()];
      reading.get(unit);
      units.add(unit);
    }

    return units;
  }

  @Test
  @DisplayName(
      "Should deliver HDR10 static metadata in front of every keyframe and none in the record when"
          + " a worker copies HEVC whose record alone carries it")
  void
      shouldDeliverHdr10StaticMetadataInFrontOfEveryKeyframeAndNoneInTheRecordWhenAWorkerCopiesHevcWhoseRecordAloneCarriesIt()
          throws Exception {
    var source = hdr10SourceWithStaticMetadataOnlyInItsRecord();
    var sourceBytes = Files.readAllBytes(source);
    assertThat(seiMessages(hevcRecordNalUnits(sourceBytes)))
        .as("the SEI messages of the source's record")
        .containsKeys(HEVC_MASTERING_DISPLAY_SEI, HEVC_CONTENT_LIGHT_LEVEL_SEI);
    assertThat(nalUnitsOfFirstPicture(sourceBytes, firstChunkOffset(sourceBytes)))
        .as("the NAL unit types of the source's first keyframe")
        .extracting(WorkerMediaSmokeTest::hevcNalUnitType)
        .isNotEmpty()
        .doesNotContain(HEVC_PREFIX_SEI, HEVC_SUFFIX_SEI);

    var uploads =
        execute(
            engine(realCapabilities()),
            root,
            sampleEntryCopyJob(source, HDR10_CODEC_STRING).build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(SAMPLE_ENTRY_SOURCE_SECONDS));
    assertDecodes(playable(uploads.contentOf(uploads.names())));
    assertThat(hevcRecordNalUnits(uploads.segments().get("init.mp4")))
        .as("the NAL unit types of the delivered record")
        .extracting(WorkerMediaSmokeTest::hevcNalUnitType)
        .doesNotContain(HEVC_PREFIX_SEI, HEVC_SUFFIX_SEI)
        .contains(HEVC_VPS, HEVC_SPS, HEVC_PPS);
    // Neither the locked FFmpeg nor Homebrew FFmpeg writes an mdcv or clli box for this copy: the
    // source has neither box, and only SEI messages carry its HDR10 static metadata.
    for (var segment : uploads.names().subList(1, uploads.names().size())) {
      var bytes = uploads.segments().get(segment);
      var keyframe = nalUnitsOfFirstPicture(bytes, firstSampleOffset(bytes));
      assertThat(hevcNalUnitType(keyframe.getLast()))
          .as("the picture type at the start of %s", segment)
          .matches(WorkerMediaSmokeTest::isHevcRandomAccessPicture);
      var messages = seiMessages(keyframe);
      assertThat(messages)
          .as("the SEI messages in front of the keyframe of %s", segment)
          .containsKeys(HEVC_MASTERING_DISPLAY_SEI, HEVC_CONTENT_LIGHT_LEVEL_SEI);
      assertThat(MasteringDisplayColourVolume.of(messages.get(HEVC_MASTERING_DISPLAY_SEI)))
          .isEqualTo(HDR10_MASTERING_DISPLAY);
      assertThat(ContentLightLevel.of(messages.get(HEVC_CONTENT_LIGHT_LEVEL_SEI)))
          .isEqualTo(HDR10_CONTENT_LIGHT_LEVEL);
    }
  }

  // The job carries the probed static values, as the server sends them for a copy with a PQ output
  // (ADR 0036). The locked FFmpeg writes neither message into the copy's record, so every message
  // there comes from the job.
  @Test
  @DisplayName(
      "Should deliver the job's static HDR metadata as SEI messages in the hvc1 record, keep it in"
          + " front of every keyframe and declare PQ when a worker copies HDR10 with a planned PQ"
          + " output")
  void
      shouldDeliverTheJobsStaticHdrMetadataInTheHvc1RecordAndKeepItInTheSamplesWhenAWorkerCopiesHdr10WithAPlannedPqOutput()
          throws Exception {
    var source = hdr10Source();
    var job = sampleEntryCopyJob(source, HDR10_CODEC_STRING);
    var video = job.getDecisionBuilder().getVideoBuilder();
    video.setOutputDynamicRange(
        VideoDynamicRange.newBuilder()
            .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_PQ)
            .setHdr10Plus(Presence.PRESENCE_ABSENT)
            .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance()));
    HDR10_MASTERING_DISPLAY.writeTo(video.getMasteringDisplayBuilder());
    video
        .getContentLightLevelBuilder()
        .setMaxContentLightLevel(HDR10_CONTENT_LIGHT_LEVEL.maxContentLightLevel())
        .setMaxFrameAverageLightLevel(HDR10_CONTENT_LIGHT_LEVEL.maxPictureAverageLightLevel());

    var uploads = execute(engine(realCapabilities()), root, job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(SAMPLE_ENTRY_SOURCE_SECONDS));
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    assertThat(videoStreamFields(media, "codec_tag_string,color_transfer"))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("codec_tag_string", "hvc1", "color_transfer", "smpte2084"));
    var recordNalUnits = hevcRecordNalUnits(uploads.segments().get("init.mp4"));
    assertThat(recordNalUnits)
        .as("the NAL unit types of the delivered record")
        .extracting(WorkerMediaSmokeTest::hevcNalUnitType)
        .containsExactly(HEVC_VPS, HEVC_SPS, HEVC_PPS, HEVC_PREFIX_SEI, HEVC_PREFIX_SEI);
    var masteringDisplay = seiMessages(List.of(recordNalUnits.get(3)));
    var contentLightLevel = seiMessages(List.of(recordNalUnits.get(4)));
    assertThat(masteringDisplay).containsOnlyKeys(HEVC_MASTERING_DISPLAY_SEI);
    assertThat(MasteringDisplayColourVolume.of(masteringDisplay.get(HEVC_MASTERING_DISPLAY_SEI)))
        .isEqualTo(HDR10_MASTERING_DISPLAY);
    assertThat(contentLightLevel).containsOnlyKeys(HEVC_CONTENT_LIGHT_LEVEL_SEI);
    assertThat(ContentLightLevel.of(contentLightLevel.get(HEVC_CONTENT_LIGHT_LEVEL_SEI)))
        .isEqualTo(HDR10_CONTENT_LIGHT_LEVEL);
    for (var segment : uploads.names().subList(1, uploads.names().size())) {
      var bytes = uploads.segments().get(segment);
      assertThat(seiMessages(nalUnitsOfFirstPicture(bytes, firstSampleOffset(bytes))))
          .as("the SEI messages in front of the keyframe of %s", segment)
          .containsKeys(HEVC_MASTERING_DISPLAY_SEI, HEVC_CONTENT_LIGHT_LEVEL_SEI);
    }
  }

  // The filter removes the parameter sets (types 32 to 34) and prefix SEI messages (type 39) from
  // the samples of libx265's HDR10 stream, and keeps the record.
  private Path hdr10SourceWithStaticMetadataOnlyInItsRecord() throws Exception {
    var encoded = hdr10Source();
    var source = root.resolve("hdr10.mp4");
    runFfmpeg(
        List.of(
            "-i",
            encoded.toString(),
            "-c",
            "copy",
            "-bsf:v",
            "filter_units=remove_types=32|33|34|39",
            "-tag:v",
            "hvc1"),
        source);
    return source;
  }

  // libx265's PQ stream with HDR10 static metadata, which it writes into the record and in front of
  // every keyframe.
  private Path hdr10Source() throws Exception {
    var encoded = root.resolve("hdr10-encoded.mp4");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x36:rate=24:duration=" + SAMPLE_ENTRY_SOURCE_SECONDS,
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p10le",
            "-x265-params",
            "keyint=24:min-keyint=24:scenecut=0:log-level=error:colorprim=bt2020"
                + ":transfer=smpte2084:colormatrix=bt2020nc:master-display="
                + HDR10_MASTERING_DISPLAY.x265Parameter()
                + ":max-cll="
                + HDR10_CONTENT_LIGHT_LEVEL.x265Parameter()),
        encoded);
    return encoded;
  }

  // The NAL units of every array of the first hvcC record (ISO/IEC 14496-15, 8.3.3.1.2).
  private static List<byte[]> hevcRecordNalUnits(byte[] mp4) {
    var hvcC = indexOf(mp4, "hvcC".getBytes(StandardCharsets.US_ASCII));
    assertThat(hvcC).as("the hvcC box").isNotNegative();
    var configuration = ByteBuffer.wrap(mp4);
    configuration.position(hvcC + 4 + HVCC_FIELDS_BEFORE_ARRAYS);
    var arrays = Byte.toUnsignedInt(configuration.get());
    var nalUnits = new ArrayList<byte[]>();
    for (var array = 0; array < arrays; array++) {
      configuration.get();
      var count = Short.toUnsignedInt(configuration.getShort());
      for (var nalUnit = 0; nalUnit < count; nalUnit++) {
        var bytes = new byte[Short.toUnsignedInt(configuration.getShort())];
        configuration.get(bytes);
        nalUnits.add(bytes);
      }
    }

    return nalUnits;
  }

  // The offset of a progressive MP4's first chunk: the first entry of its stco box.
  private static int firstChunkOffset(byte[] mp4) {
    var stco = indexOf(mp4, "stco".getBytes(StandardCharsets.US_ASCII));
    assertThat(stco).as("the stco box").isNotNegative();
    return ByteBuffer.wrap(mp4).getInt(stco + 12);
  }

  // The offset of a media segment's first sample: the data offset of its first trun box, which
  // counts from the start of the moof box because CMAF sets default-base-is-moof.
  private static int firstSampleOffset(byte[] segment) {
    var moof = indexOf(segment, "moof".getBytes(StandardCharsets.US_ASCII)) - 4;
    var trun = indexOf(segment, "trun".getBytes(StandardCharsets.US_ASCII));
    assertThat(moof).as("the moof box").isNotNegative();
    assertThat(trun).as("the trun box").isGreaterThan(moof);
    var fields = ByteBuffer.wrap(segment);
    assertThat(fields.getInt(trun + 4) & 0x01).as("the data-offset-present flag of trun").isOne();
    return moof + fields.getInt(trun + 12);
  }

  // The four-byte length-prefixed NAL units from the offset through the first picture's slice.
  private static List<byte[]> nalUnitsOfFirstPicture(byte[] media, int offset) {
    var samples = ByteBuffer.wrap(media);
    samples.position(offset);
    var nalUnits = new ArrayList<byte[]>();
    while (nalUnits.isEmpty()
        || hevcNalUnitType(nalUnits.getLast()) > HEVC_LAST_VIDEO_CODING_LAYER_TYPE) {
      var nalUnit = new byte[samples.getInt()];
      samples.get(nalUnit);
      nalUnits.add(nalUnit);
    }

    return nalUnits;
  }

  private static int hevcNalUnitType(byte[] nalUnit) {
    return (nalUnit[0] >> 1) & 0x3f;
  }

  // The payload of every message in the prefix SEI NAL units by payload type (ITU-T H.265,
  // 7.3.5), without the NAL unit header and emulation prevention bytes.
  private static Map<Integer, byte[]> seiMessages(List<byte[]> nalUnits) {
    var messages = new HashMap<Integer, byte[]>();
    nalUnits.stream()
        .filter(nalUnit -> hevcNalUnitType(nalUnit) == HEVC_PREFIX_SEI)
        .map(nalUnit -> ByteBuffer.wrap(rawPayloadOf(nalUnit)))
        .forEach(
            payloads -> {
              // The last byte holds the stop bit that ends the trailing bits.
              while (payloads.remaining() > 1) {
                var type = seiVariableLengthValue(payloads);
                var payload = new byte[seiVariableLengthValue(payloads)];
                payloads.get(payload);
                messages.put(type, payload);
              }
            });
    return messages;
  }

  // A payload type or size: a run of 0xFF bytes, each adding 255, then the last byte.
  private static int seiVariableLengthValue(ByteBuffer payloads) {
    var value = 0;
    var next = Byte.toUnsignedInt(payloads.get());
    while (next == 0xff) {
      value += next;
      next = Byte.toUnsignedInt(payloads.get());
    }

    return value + next;
  }

  // The bytes after the two-byte NAL unit header, without the 0x03 that follows each 0x0000.
  private static byte[] rawPayloadOf(byte[] nalUnit) {
    var payload = new ByteArrayOutputStream();
    var zeros = 0;
    for (var at = 2; at < nalUnit.length; at++) {
      var value = nalUnit[at];
      if (zeros >= 2 && value == 3) {
        zeros = 0;
        continue;
      }

      zeros = value == 0 ? zeros + 1 : 0;
      payload.write(value);
    }

    return payload.toByteArray();
  }

  // An SEI mastering display colour volume (ITU-T H.265, D.2.28): the primaries in green, blue,
  // red order, as libx265 writes them, and the white point in units of 0.00002, and the luminance
  // in units of 0.0001 cd/m2.
  private record MasteringDisplayColourVolume(
      List<Integer> primaries,
      int whitePointX,
      int whitePointY,
      long maxLuminance,
      long minLuminance) {

    private static MasteringDisplayColourVolume of(byte[] payload) {
      var fields = ByteBuffer.wrap(payload);
      var primaries = new ArrayList<Integer>();
      for (var coordinate = 0; coordinate < 6; coordinate++) {
        primaries.add(Short.toUnsignedInt(fields.getShort()));
      }

      return new MasteringDisplayColourVolume(
          List.copyOf(primaries),
          Short.toUnsignedInt(fields.getShort()),
          Short.toUnsignedInt(fields.getShort()),
          Integer.toUnsignedLong(fields.getInt()),
          Integer.toUnsignedLong(fields.getInt()));
    }

    // The contract names each primary; the SEI message lists them as green, blue and red.
    private void writeTo(MasteringDisplayColorVolume.Builder contract) {
      contract.getGreenBuilder().setX(primaries.get(0)).setY(primaries.get(1));
      contract.getBlueBuilder().setX(primaries.get(2)).setY(primaries.get(3));
      contract.getRedBuilder().setX(primaries.get(4)).setY(primaries.get(5));
      contract.getWhitePointBuilder().setX(whitePointX).setY(whitePointY);
      contract.setMaxLuminance((int) maxLuminance).setMinLuminance((int) minLuminance);
    }

    private String x265Parameter() {
      return "G(%d,%d)B(%d,%d)R(%d,%d)WP(%d,%d)L(%d,%d)"
          .formatted(
              primaries.get(0),
              primaries.get(1),
              primaries.get(2),
              primaries.get(3),
              primaries.get(4),
              primaries.get(5),
              whitePointX,
              whitePointY,
              maxLuminance,
              minLuminance);
    }
  }

  // An SEI content light level information (ITU-T H.265, D.2.35), in cd/m2.
  private record ContentLightLevel(int maxContentLightLevel, int maxPictureAverageLightLevel) {

    private static ContentLightLevel of(byte[] payload) {
      var fields = ByteBuffer.wrap(payload);
      return new ContentLightLevel(
          Short.toUnsignedInt(fields.getShort()), Short.toUnsignedInt(fields.getShort()));
    }

    private String x265Parameter() {
      return maxContentLightLevel + "," + maxPictureAverageLightLevel;
    }
  }

  @Test
  @DisplayName("Should write avc1 when a worker copies H.264 from a dva1 source")
  void shouldWriteAvc1WhenAWorkerCopiesH264FromADva1Source() throws Exception {
    var avc1 = root.resolve("avc1.mp4");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=64x36:rate=24:duration=" + SAMPLE_ENTRY_SOURCE_SECONDS,
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p",
            "-g",
            "24"),
        avc1);
    var source = withSampleEntry(Files.readAllBytes(avc1), "avc1", "dva1", "dva1.mp4");

    var media = copiedMedia(source, "avc1.42C00A");

    assertThat(videoStreamFields(media, "codec_tag_string"))
        .containsEntry("codec_tag_string", "avc1");
  }

  // The committed Dolby Vision profile 8.2 fixture: 10-bit HEVC under dvh1, with its configuration
  // record and an RPU after every frame.
  @Test
  @DisplayName(
      "Should copy every RPU under hvc1 with the base layer's codec string when a worker copies"
          + " Dolby Vision profile 8.2")
  void shouldCopyEveryRpuUnderHvc1WithTheBaseLayersCodecStringWhenAWorkerCopiesDolbyVision82()
      throws Exception {
    var source = sampleEntryFixture(DOLBY_VISION_FIXTURE, "dvh1");

    // The job completes only when the copy declares the base layer's codec string.
    var media = copiedMedia(source, DOLBY_VISION_BASE_LAYER_CODEC_STRING);

    assertThat(videoStreamFields(media, "codec_tag_string,profile,pix_fmt"))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("codec_tag_string", "hvc1", "profile", "Main 10", "pix_fmt", "yuv420p10le"));
    assertThat(frameSideDataPerFrame(media))
        .hasSize(SAMPLE_ENTRY_SOURCE_SECONDS * 24)
        .allSatisfy(sideData -> assertThat(sideData).contains("Dolby Vision RPU Data"));
  }

  // ADR 0013 accepts this loss: the locked FFmpeg's mp4 muxer drops the configuration record of a
  // 10-bit profile 8.2 copy even under -strict unofficial. Other builds may keep it, so only the
  // locked Jellyfin build is held to the loss.
  @Test
  @DisplayName(
      "Should drop the Dolby Vision configuration record when the locked FFmpeg copies Dolby"
          + " Vision profile 8.2")
  void shouldDropTheDolbyVisionConfigurationRecordWhenTheLockedFfmpegCopiesDolbyVision82()
      throws Exception {
    assumeTrue(
        runToCompletion(List.of("ffmpeg", "-version"))
            .lines()
            .findFirst()
            .orElseThrow()
            .contains("-Jellyfin"),
        "the FFmpeg on PATH is not the locked Jellyfin build");
    var source = sampleEntryFixture(DOLBY_VISION_FIXTURE, "dvh1");
    assertThat(streamSideData(source)).contains("DOVI configuration record");

    var media = copiedMedia(source, DOLBY_VISION_BASE_LAYER_CODEC_STRING);

    assertThat(streamSideData(media)).doesNotContain("DOVI configuration record");
  }

  // Copies the source on 1 s segments as one attempt from the start, and returns the delivered
  // initialization segment and media segments as one file.
  private Path copiedMedia(Path source, String codecString) throws Exception {
    var uploads =
        execute(engine(realCapabilities()), root, sampleEntryCopyJob(source, codecString).build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(SAMPLE_ENTRY_SOURCE_SECONDS));
    var media = playable(uploads.contentOf(uploads.names()));
    assertDecodes(media);
    return media;
  }

  private static VariantJob.Builder sampleEntryCopyJob(Path source, String codecString) {
    var family = VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC;
    if (codecString.startsWith("avc1")) {
      family = VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
    }

    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_REMUX);
    withVideo(job, copiedVideo(codecString).setCodecFamily(family));
    job.getDecisionBuilder()
        .setVideoCodecFamily("")
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_NONE);
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(1)
        .setMediaSegmentCount(SAMPLE_ENTRY_SOURCE_SECONDS);
    return job;
  }

  // A committed fixture from src/test/resources/sample-entries, written into the source root under
  // the requested sample entry.
  private Path sampleEntryFixture(String fixture, String sampleEntry) throws Exception {
    var resource = getClass().getResource("/sample-entries/" + fixture);
    assertThat(resource).as("fixture %s", fixture).isNotNull();
    var bytes = Files.readAllBytes(Path.of(resource.toURI()));
    var written = sampleEntryTypeOf(bytes);
    return withSampleEntry(bytes, written, sampleEntry, sampleEntry + "-" + fixture);
  }

  // Writes the MP4 into the source root with the type of its one sample entry renamed.
  private Path withSampleEntry(byte[] mp4, String from, String to, String fileName)
      throws Exception {
    assertThat(sampleEntryTypeOf(mp4)).isEqualTo(from);
    var renamed = mp4.clone();
    var type = to.getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(type, 0, renamed, sampleEntryTypeIndex(mp4), type.length);
    var source = root.resolve(fileName);
    Files.write(source, renamed);
    return source;
  }

  private static String sampleEntryTypeOf(byte[] mp4) {
    var at = sampleEntryTypeIndex(mp4);
    return new String(mp4, at, 4, StandardCharsets.US_ASCII);
  }

  // The stsd box's type, version and flags, and entry count come before its first sample entry's
  // size and type.
  private static int sampleEntryTypeIndex(byte[] mp4) {
    var stsd = indexOf(mp4, "stsd".getBytes(StandardCharsets.US_ASCII));
    assertThat(stsd).as("the stsd box").isNotNegative();
    return stsd + 16;
  }

  private static int indexOf(byte[] bytes, byte[] target) {
    for (var at = 0; at + target.length <= bytes.length; at++) {
      if (Arrays.equals(bytes, at, at + target.length, target, 0, target.length)) {
        return at;
      }
    }

    return -1;
  }

  private static List<String> streamSideData(Path media) throws Exception {
    return runToCompletion(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream_side_data=side_data_type",
                "-of",
                "csv=p=0",
                media.toString()))
        .lines()
        .map(String::strip)
        .filter(line -> !line.isEmpty())
        .toList();
  }

  // Each decoded frame's side data types, as one comma-separated line per frame.
  private static List<String> frameSideDataPerFrame(Path media) throws Exception {
    return runToCompletion(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "frame=pict_type:frame_side_data=side_data_type",
                "-of",
                "csv=p=0",
                media.toString()))
        .lines()
        .filter(line -> !line.isBlank())
        .toList();
  }

  // The fields of the first video stream that ffprobe reports, by name.
  private static Map<String, String> videoStreamFields(Path media, String fields) throws Exception {
    return Stream.of(
            runToCompletion(
                    List.of(
                        "ffprobe",
                        "-v",
                        "error",
                        "-select_streams",
                        "v:0",
                        "-show_entries",
                        "stream=" + fields,
                        "-of",
                        "default=noprint_wrappers=1",
                        media.toString()))
                .strip()
                .split("\\R"))
        .map(line -> line.split("=", 2))
        .collect(Collectors.toMap(field -> field[0], field -> field[1]));
  }

  private static VariantJob.Builder tenBitSdrSourceJob(Path source, String codecFamily) {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    withVideo(job, forcedSoftwareEncode(codecFamily, TINY_VARIANT_LEVELS.get(codecFamily)));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .setVideoCodecFamily(codecFamily)
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_NONE);
    job.getVariantBuilder().setWidth(64).setHeight(36).setBitrateBitsPerSecond(100_000);
    job.getExecutionBuilder().setMediaSegmentCount(TEN_BIT_SOURCE_SEGMENT_COUNT);
    return job;
  }

  // 10-bit 4:2:0 HEVC without HDR signaling, the common real 10-bit source.
  private static synchronized Path tenBitSdrSource() throws Exception {
    return buildFixtureOnce(
        tenBitSources.resolve("ten-bit-sdr.mp4"),
        output ->
            runFfmpeg(
                List.of(
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc=size=64x36:rate=24",
                    "-t",
                    String.valueOf(TEN_BIT_SOURCE_SECONDS),
                    "-c:v",
                    "libx265",
                    "-pix_fmt",
                    "yuv420p10le",
                    "-x265-params",
                    "log-level=error",
                    "-tag:v",
                    "hvc1"),
                output));
  }

  private static String pixelFormatOf(Path media) throws Exception {
    return runToCompletion(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=pix_fmt",
                "-of",
                "csv=p=0",
                media.toString()))
        .strip();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"h264", "hevc", "av1"})
  @DisplayName(
      "Should upload more than a thousand segments without skipping an interval when a software"
          + " encoder runs a long job")
  void
      shouldUploadMoreThanAThousandSegmentsWithoutSkippingAnIntervalWhenASoftwareEncoderRunsALongJob(
          String codecFamily) throws Exception {
    var source = longSource();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE);
    withVideo(job, forcedSoftwareEncode(codecFamily, TINY_VARIANT_LEVELS.get(codecFamily)));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .setVideoCodecFamily(codecFamily)
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_COPY)
        .setCodec("aac");
    job.getVariantBuilder().setWidth(64).setHeight(36).setBitrateBitsPerSecond(20_000);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(1)
        .setOutputFrameRate(Fraction.newBuilder().setNumerator(24_000).setDenominator(1001))
        .setMediaSegmentCount(LONG_SOURCE_SECONDS);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(LONG_SOURCE_SECONDS));
    var start = playable(uploads.contentOf(List.of("init.mp4", "segment0.m4s")));
    assertThat(video(start).getCodec()).isEqualTo(codecFamily);
  }

  @Test
  @DisplayName("Should start every media segment with an IDR picture when encoder is libx265")
  void shouldStartEveryMediaSegmentWithIdrWhenEncoderIsLibx265() throws Exception {
    var source = sceneCutSource();
    var job = variantJobBuilder();
    // A 320x180 variant needs H.265 level 2.0.
    withVideo(job, forcedSoftwareEncode("hevc", 20));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE)
        .setVideoCodecFamily("hevc")
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_NONE);
    job.getVariantBuilder().setWidth(320).setHeight(180).setBitrateBitsPerSecond(200_000);
    job.getExecutionBuilder()
        .setOutputFrameRate(
            Fraction.newBuilder().setNumerator(SCENE_CUT_SOURCE_FRAME_RATE).setDenominator(1))
        .setMediaSegmentCount(SCENE_CUT_SOURCE_SEGMENT_COUNT);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    var uploadNames = uploadNames(SCENE_CUT_SOURCE_SEGMENT_COUNT);
    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames);
    assertThat(uploadNames.subList(1, uploadNames.size()))
        .allSatisfy(
            segment -> {
              var pictures = hevcPictureTypes(uploads.contentOf(List.of("init.mp4", segment)));
              assertThat(pictures)
                  .as("the HEVC picture types of %s in decode order", segment)
                  .first()
                  .isIn(HEVC_IDR_W_RADL, HEVC_IDR_N_LP);
              assertThat(pictures.subList(1, pictures.size()))
                  .as("the HEVC picture types inside %s", segment)
                  .noneMatch(WorkerMediaSmokeTest::isHevcRandomAccessPicture);
            });
  }

  @Test
  @DisplayName(
      "Should write the faster preset's settings into the x264 options when the job carries the"
          + " faster preset")
  void shouldWriteTheFasterPresetsSettingsIntoTheX264OptionsWhenTheJobCarriesTheFasterPreset()
      throws Exception {
    var source = seekableSource("mkv");
    var job = presetJob(source, "h264");

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    // x264's own definition of faster; its default, medium, sets ref=3, subme=7, mixed_ref=1,
    // weightp=2 and rc_lookahead=40.
    assertThat(X264Options.of(uploads.contentOf(uploads.names())))
        .contains("ref=2", "subme=4", "mixed_ref=0", "weightp=1", "rc_lookahead=20");
  }

  @Test
  @DisplayName(
      "Should encode the bytes of SVT-AV1 preset 10 when the job carries the faster preset")
  void shouldEncodeTheBytesOfSvtAv1Preset10WhenTheJobCarriesTheFasterPreset() throws Exception {
    var source = seekableSource("mkv");
    var job = presetJob(source, "av1");
    var commands = new CopyOnWriteArrayList<List<String>>();
    ProcessLauncher launcher = new ProcessBuilderLauncher();
    launcher = withSvtAv1ParallelismOfOne(capturingCommands(launcher, commands));

    var uploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), job.build());

    // SVT-AV1 writes no preset into its sequence header, so the initialization segment is the same
    // at every preset and only the media bytes show it. The references set the preset through
    // SVT-AV1's own parameter instead of FFmpeg's -preset option, and leave it at the default.
    var arguments = svtAv1ArgumentsWithoutPreset(commands.getFirst());
    // The worker rebuilds each media segment from FFmpeg's samples, so the uploads carry the
    // references' packets, not their fragments.
    var preset10 = svtAv1Reference(arguments, ":preset=10");
    var libraryDefault = svtAv1Reference(arguments, "");
    var uploaded = FfprobePackets.of(uploads.contentOf(uploads.names()), root);
    assertThat(uploaded)
        .isEqualTo(FfprobePackets.of(preset10, root))
        .isNotEqualTo(FfprobePackets.of(libraryDefault, root));
  }

  private static VariantJob.Builder presetJob(Path source, String codecFamily) {
    var job = variantJobBuilder();
    withVideo(job, forcedSoftwareEncode(codecFamily, TINY_VARIANT_LEVELS.get(codecFamily)));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE)
        .setVideoCodecFamily(codecFamily)
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_NONE);
    job.getVariantBuilder()
        .setWidth(64)
        .setHeight(36)
        .setBitrateBitsPerSecond(100_000)
        .setEncoderPreset(EncoderPreset.ENCODER_PRESET_FASTER);
    job.getExecutionBuilder().setMediaSegmentCount(SEEKABLE_SOURCE_SEGMENT_COUNT);
    return job;
  }

  // The FFmpegs that produce the attempt's media, without the keyframe search's inspections, which
  // write a framecrc to standard output.
  private static List<List<String>> mediaFfmpegsOf(List<List<String>> commands) {
    return commands.stream()
        .filter(
            command -> Collections.indexOfSubList(command, List.of("-f", "framecrc", "pipe:1")) < 0)
        .toList();
  }

  private static ProcessLauncher capturingCommands(
      ProcessLauncher launcher, List<List<String>> commands) {
    return (command, jobAttemptId) -> {
      commands.add(List.copyOf(command));
      return launcher.launch(command, jobAttemptId);
    };
  }

  // The worker's arguments between "ffmpeg -y" and its pipe:1 output, without its -preset option
  // and without the framecrc of the source's streams that follows that output.
  private static List<String> svtAv1ArgumentsWithoutPreset(List<String> command) {
    var arguments = new ArrayList<>(command.subList(2, command.indexOf("pipe:1")));
    var preset = arguments.indexOf("-preset");
    assertThat(preset).as("the position of the worker's -preset option").isNotNegative();
    assertThat(arguments.subList(preset, preset + 2)).containsExactly("-preset", "10");
    arguments.subList(preset, preset + 2).clear();
    return arguments;
  }

  private byte[] svtAv1Reference(List<String> arguments, String addedParameters) throws Exception {
    var adjusted = new ArrayList<>(arguments);
    var parameters = adjusted.indexOf("-svtav1-params") + 1;
    adjusted.set(parameters, adjusted.get(parameters) + addedParameters);
    var output = Files.createTempFile(root, "reference", ".mp4");
    runFfmpeg(adjusted, output);
    return Files.readAllBytes(output);
  }

  // 18 s at 30 fps: a test pattern for 2.5 s, then color bars. The cut at frame 75 lies inside
  // segment 0, where x265's scene-cut detection would otherwise place a keyframe.
  private Path sceneCutSource() throws Exception {
    var source = root.resolve("scene-cut.mkv");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=320x180:rate=30:duration=2.5",
            "-f",
            "lavfi",
            "-i",
            "smptehdbars=size=320x180:rate=30:duration=15.5",
            "-filter_complex",
            "[0:v][1:v]concat=n=2:v=1:a=0",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast"),
        source);
    return source;
  }

  // Each picture's NAL unit type in decode order, read from the first slice of every picture
  // after FFmpeg rewrites the length-prefixed samples as an Annex B stream.
  private List<Integer> hevcPictureTypes(byte[] media) throws Exception {
    var annexB = Files.createTempFile(root, "pictures", ".hevc");
    runFfmpeg(
        List.of(
            "-i",
            playable(media).toString(),
            "-map",
            "0:v:0",
            "-c:v",
            "copy",
            "-bsf:v",
            "hevc_mp4toannexb",
            "-f",
            "hevc"),
        annexB);
    var stream = Files.readAllBytes(annexB);
    var pictures = new ArrayList<Integer>();
    for (var at = 0; at + 5 < stream.length; at++) {
      if (stream[at] != 0 || stream[at + 1] != 0 || stream[at + 2] != 1) {
        continue;
      }

      var type = (stream[at + 3] >> 1) & 0x3f;
      var firstSliceOfPicture = (stream[at + 5] & 0x80) != 0;
      if (type <= HEVC_LAST_VIDEO_CODING_LAYER_TYPE && firstSliceOfPicture) {
        pictures.add(type);
      }
    }

    return pictures;
  }

  private static boolean isHevcRandomAccessPicture(int type) {
    return type >= HEVC_FIRST_RANDOM_ACCESS_TYPE && type <= HEVC_LAST_RANDOM_ACCESS_TYPE;
  }

  @ParameterizedTest(name = "{0} source, {1}")
  @MethodSource("sourceContainersAndModes")
  @DisplayName(
      "Should upload the same initialization segment as an attempt from the start when a"
          + " replacement attempt seeks into a real source")
  void
      shouldUploadTheSameInitializationSegmentAsAnAttemptFromTheStartWhenAReplacementAttemptSeeksIntoARealSource(
          String container, TranscodeMode mode) throws Exception {
    var source = seekableSource(container);
    var fromStart = seekableSourceJob(source, mode);
    var replacement = seekableSourceJob(source, mode);
    replacement.getExecutionBuilder().setStartSequenceNumber(REPLACEMENT_START_SEQUENCE_NUMBER);

    var fromStartUploads =
        execute(engine(softwareCapabilities()), source.getParent(), fromStart.build());
    var replacementUploads =
        execute(engine(softwareCapabilities()), source.getParent(), replacement.build());

    assertThat(replacementUploads.names()).containsExactly("init.mp4", "segment2.m4s");
    assertThat(replacementUploads.segments())
        .as("the replacement attempt's initialization segment")
        .containsEntry("init.mp4", fromStartUploads.segments().get("init.mp4"));
  }

  @ParameterizedTest(name = "{0} source")
  @ValueSource(strings = {"mkv", "ts"})
  @DisplayName(
      "Should start the first segment at its first keyframe when a stream copy seeks to the"
          + " server's keyframe position in an irregular-keyframe source")
  void
      shouldStartTheFirstSegmentAtItsFirstKeyframeWhenAStreamCopySeeksToTheServersKeyframePositionInAnIrregularKeyframeSource(
          String container) throws Exception {
    var source = irregularKeyframeSource(container);
    var sourcePackets = videoPacketsOnZeroBasedTimeline(source);
    var keyframeIndex =
        firstKeyframeIndexOfSegment(sourcePackets, REPLACEMENT_START_SEQUENCE_NUMBER);
    var fromStart = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    var replacement = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    replacement.getExecutionBuilder().setStartSequenceNumber(REPLACEMENT_START_SEQUENCE_NUMBER);
    setSeekPosition(
        replacement.getExecutionBuilder(),
        probedDecodeTime(source, sourcePackets.get(keyframeIndex)));

    var fromStartUploads =
        execute(engine(realCapabilities()), source.getParent(), fromStart.build());
    var replacementUploads =
        execute(engine(realCapabilities()), source.getParent(), replacement.build());

    assertThat(replacementUploads.names()).containsExactly("init.mp4", "segment2.m4s");
    var replacementMedia = playable(replacementUploads.contentOf(replacementUploads.names()));
    assertDecodes(replacementMedia);
    // The attempt from the start copies every source packet in decode order, so its sample at the
    // keyframe's index is that keyframe on the output timeline.
    var fromStartSamples = videoSamples(fromStartUploads.contentOf(fromStartUploads.names()));
    assertThat(fromStartSamples).hasSameSizeAs(sourcePackets);
    var copiedKeyframe = fromStartSamples.get(keyframeIndex);
    assertThat(copiedKeyframe.isSync()).as("the copy of the server's keyframe").isTrue();
    var replacementSamples = videoSamples(replacementUploads.contentOf(replacementUploads.names()));
    assertThat(replacementSamples.getFirst().presentationTime())
        .as("the first video presentation time of the replacement attempt's segment 2, in ticks")
        .isEqualTo(copiedKeyframe.presentationTime());
  }

  // The output's video samples in decode order, with the times that its bytes carry.
  private static List<Mp4Samples.Sample> videoSamples(byte[] media) {
    var movie = Mp4Samples.read(media);
    return movie.samplesOf(movie.videoTrack());
  }

  // Segment 2 holds the source's last two pictures, a keyframe and the picture after it, which no
  // encoder reorders, while the attempt from the start reorders pictures. The server sends an MP4
  // source's keyframe as its presentation time: segment 2's own keyframe at 6 s for a copy, and
  // for an encode the keyframe at 4 s, the last one at least 0.5 s before segment 2.
  @ParameterizedTest(name = "{0}, reading from {1} s")
  @CsvSource({"TRANSCODE_MODE_REMUX, 6", "TRANSCODE_MODE_VIDEO_TRANSCODE, 4"})
  @DisplayName(
      "Should show each numbered picture at its source time when a replacement attempt starts on"
          + " a last segment of two pictures")
  void
      shouldShowEachNumberedPictureAtItsSourceTimeWhenAReplacementAttemptStartsOnALastSegmentOfTwoPictures(
          TranscodeMode mode, int keyframeSeconds) throws Exception {
    var source = numberedPictureSource();
    var fromStart = numberedPictureJob(source, mode);
    var replacement = numberedPictureJob(source, mode);
    replacement.getExecutionBuilder().setStartSequenceNumber(REPLACEMENT_START_SEQUENCE_NUMBER);
    setSeekPosition(replacement.getExecutionBuilder(), BigDecimal.valueOf(keyframeSeconds));

    var fromStartUploads =
        execute(engine(softwareCapabilities()), source.getParent(), fromStart.build());
    var replacementUploads =
        execute(engine(softwareCapabilities()), source.getParent(), replacement.build());

    assertThat(replacementUploads.names())
        .containsExactly("init.mp4", segmentName(REPLACEMENT_START_SEQUENCE_NUMBER));
    var fromStartMedia = fromStartUploads.contentOf(fromStartUploads.names());
    var replacementMedia = replacementUploads.contentOf(replacementUploads.names());
    assertThat(deepestReorderingDelay(fromStartMedia))
        .as("the reordering delay of the attempt from the start, in ticks")
        .isPositive();
    assertThat(deepestReorderingDelay(replacementMedia))
        .as("the reordering delay of the replacement attempt's two pictures, in ticks")
        .isZero();
    assertThat(shownPictures(fromStartMedia))
        .as("the pictures of the attempt from the start")
        .containsExactlyElementsOf(numberedPicturesFrom(0));
    assertThat(shownPictures(replacementMedia))
        .as("the pictures of the replacement attempt's segment 2")
        .containsExactlyElementsOf(
            numberedPicturesFrom(
                REPLACEMENT_START_SEQUENCE_NUMBER * SLOT_SECONDS * NUMBERED_PICTURE_RATE));
  }

  // The rule of FFmpeg's reader that the reading of shown pictures corrects for, and the reason
  // two outputs are never compared by the times FFmpeg reads: a segment that reorders no picture
  // reads at its own times alone, and later by the upload's delay behind the segments before it.
  @Test
  @DisplayName(
      "Should read every presentation time later by the deepest reordering delay of the media"
          + " when FFmpeg reads an upload whole or its last segment alone")
  void
      shouldReadEveryPresentationTimeLaterByTheDeepestReorderingDelayOfTheMediaWhenFfmpegReadsAnUploadWholeOrItsLastSegmentAlone()
          throws Exception {
    var source = numberedPictureSource();
    var job = numberedPictureJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    var whole = uploads.contentOf(uploads.names());
    var lastSegmentAlone =
        uploads.contentOf(List.of("init.mp4", segmentName(REPLACEMENT_START_SEQUENCE_NUMBER)));
    var delay = deepestReorderingDelay(whole);
    assertThat(delay).as("the reordering delay of the whole upload, in ticks").isPositive();
    assertThat(deepestReorderingDelay(lastSegmentAlone))
        .as("the reordering delay of the last segment, in ticks")
        .isZero();
    assertThat(sortedVideoPresentationTicksThatFfprobeReads(whole))
        .as("the whole upload's presentation times as ffprobe reads them")
        .containsExactlyElementsOf(
            sortedVideoPresentationTicks(whole).stream().map(time -> time + delay).toList());
    assertThat(sortedVideoPresentationTicksThatFfprobeReads(lastSegmentAlone))
        .as("the last segment's presentation times as ffprobe reads them alone")
        .containsExactlyElementsOf(sortedVideoPresentationTicks(lastSegmentAlone));
  }

  private static List<ShownPicture> numberedPicturesFrom(int first) {
    return IntStream.range(first, NUMBERED_PICTURE_COUNT)
        .mapToObj(
            number -> new ShownPicture(new BigFraction(number, NUMBERED_PICTURE_RATE), number))
        .toList();
  }

  // A picture's number and the time in seconds at which the output's bytes present it.
  private record ShownPicture(BigFraction presentationTime, int number) {}

  // The output's pictures in the order the decoder returns them, each at the presentation time
  // that the bytes give its own sample: ADR 0037's decode time plus composition offset. FFmpeg
  // hands the decoder each sample's time later by the deepest reordering delay of the media, so
  // the bytes' time is that time less the delay.
  private List<ShownPicture> shownPictures(byte[] media) throws Exception {
    var file = playable(media);
    var timescale = Mp4Samples.read(media).videoTrack().timescale();
    var delay = deepestReorderingDelay(media);
    var times =
        ffprobe(List.of("-select_streams", "v:0", "-show_entries", "frame=pts"), file)
            .lines()
            .map(line -> Long.parseLong(line.replace(",", "").strip()))
            .map(ticks -> new BigFraction(ticks - delay, timescale))
            .toList();
    var numbers = decodedPictureNumbers(file);
    assertThat(times)
        .as("one decoded picture for each video sample")
        .hasSameSizeAs(videoSamples(media));
    assertThat(numbers).as("one number for each decoded picture").hasSameSizeAs(times);
    return IntStream.range(0, times.size())
        .mapToObj(index -> new ShownPicture(times.get(index), numbers.get(index)))
        .toList();
  }

  // The video samples' presentation times in ticks, as the bytes carry them, in ascending order.
  private static List<Long> sortedVideoPresentationTicks(byte[] media) {
    return videoSamples(media).stream().map(Mp4Samples.Sample::presentationTime).sorted().toList();
  }

  private List<Long> sortedVideoPresentationTicksThatFfprobeReads(byte[] media) throws Exception {
    return FfprobePackets.of(media, root).stream()
        .filter(Packet::isVideo)
        .map(Packet::pts)
        .sorted()
        .toList();
  }

  // The longest time by which a video sample decodes after it presents, in ticks: minus the most
  // negative composition offset, and zero for an output that reorders no picture.
  private static long deepestReorderingDelay(byte[] media) {
    return videoSamples(media).stream()
        .mapToLong(sample -> sample.decodeTime() - sample.presentationTime())
        .max()
        .orElseThrow();
  }

  // The numbers of the media's decoded pictures, in the order the decoder returns them.
  private List<Integer> decodedPictureNumbers(Path media) throws Exception {
    var pictures = Files.createTempFile(root, "pictures", ".gray");
    runFfmpeg(
        List.of(
            "-i",
            media.toString(),
            "-map",
            "0:v:0",
            "-fps_mode",
            "passthrough",
            "-pix_fmt",
            "gray",
            "-f",
            "rawvideo"),
        pictures);
    var luma = Files.readAllBytes(pictures);
    var pictureSize = NUMBERED_PICTURE_WIDTH * NUMBERED_PICTURE_HEIGHT;
    assertThat(luma.length % pictureSize).as("whole decoded pictures").isZero();
    return IntStream.range(0, luma.length / pictureSize)
        .mapToObj(picture -> pictureNumber(luma, picture * pictureSize))
        .toList();
  }

  // The number that the stripes of the picture at the offset code, read in the middle of each.
  private static int pictureNumber(byte[] luma, int pictureStart) {
    var stripeWidth = NUMBERED_PICTURE_WIDTH / NUMBER_STRIPES;
    var middleRow = pictureStart + NUMBER_STRIPE_HEIGHT / 2 * NUMBERED_PICTURE_WIDTH;
    return IntStream.range(0, NUMBER_STRIPES)
        .filter(bit -> (luma[middleRow + bit * stripeWidth + stripeWidth / 2] & 0xFF) > 127)
        .map(bit -> 1 << bit)
        .sum();
  }

  // 146 pictures of a moving test pattern at 24 fps, each under the stripes of its number, as
  // H.264 in MP4. A keyframe every 2 s opens segment 2 on picture 144, and two B-frames between
  // the other pictures make a copy reorder its pictures.
  private static synchronized Path numberedPictureSource() throws Exception {
    var stripeWidth = NUMBERED_PICTURE_WIDTH / NUMBER_STRIPES;
    var stripes =
        IntStream.range(0, NUMBER_STRIPES)
            .mapToObj(
                bit ->
                    "drawbox=x=%d:y=0:w=%d:h=%d:color=white:t=fill:enable='bitand(n,%d)'"
                        .formatted(bit * stripeWidth, stripeWidth, NUMBER_STRIPE_HEIGHT, 1 << bit))
            .collect(Collectors.joining(","));
    var pictures =
        "testsrc2=size=%dx%d:rate=%d,format=yuv420p,drawbox=x=0:y=0:w=%d:h=%d:color=black:t=fill,%s"
            .formatted(
                NUMBERED_PICTURE_WIDTH,
                NUMBERED_PICTURE_HEIGHT,
                NUMBERED_PICTURE_RATE,
                NUMBERED_PICTURE_WIDTH,
                NUMBER_STRIPE_HEIGHT,
                stripes);
    return buildFixtureOnce(
        seekableSources.resolve("numbered-pictures.mp4"),
        output ->
            runFfmpeg(
                List.of(
                    "-f",
                    "lavfi",
                    "-i",
                    pictures,
                    "-frames:v",
                    String.valueOf(NUMBERED_PICTURE_COUNT),
                    "-c:v",
                    "libx264",
                    "-profile:v",
                    "high",
                    "-level:v",
                    "3.0",
                    "-x264-params",
                    "keyint=48:min-keyint=48:scenecut=0:bframes=2:b-adapt=0"),
                output));
  }

  // The numbered-picture source at its own size and frame rate on 3 s periods, without audio.
  private static VariantJob.Builder numberedPictureJob(Path source, TranscodeMode mode) {
    var job = variantJobBuilder(mode);
    withVideo(job, h264VideoFor(mode, NUMBERED_PICTURE_SOURCE));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder().getAudioBuilder().setMode(AudioMode.AUDIO_MODE_NONE);
    job.getVariantBuilder()
        .setWidth(NUMBERED_PICTURE_WIDTH)
        .setHeight(NUMBERED_PICTURE_HEIGHT)
        .setBitrateBitsPerSecond(500_000);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(SLOT_SECONDS)
        .setMediaSegmentCount(REPLACEMENT_START_SEQUENCE_NUMBER + 1)
        .setOutputFrameRate(
            Fraction.newBuilder().setNumerator(NUMBERED_PICTURE_RATE).setDenominator(1));
    return job;
  }

  @ParameterizedTest(name = "{0} source, {1}, from segment {2}")
  @MethodSource("sourceContainersModesAndStarts")
  @DisplayName(
      "Should upload each media segment as one moof and one mdat of FFmpeg's own packets when a"
          + " worker runs a real job")
  void shouldUploadEachMediaSegmentAsOneMoofAndOneMdatOfFfmpegsOwnPacketsWhenAWorkerRunsARealJob(
      String container, TranscodeMode mode, int startSequenceNumber) throws Exception {
    var run = runSeekableSourceJob(container, mode, startSequenceNumber);

    assertThat(run.uploads().segments())
        .as("the initialization segment")
        .containsEntry("init.mp4", initializationSegmentOf(run.ffmpegOutput()));
    assertThat(run.mediaSegmentNames())
        .isNotEmpty()
        .allSatisfy(
            name ->
                assertThat(TopLevelBoxes.of(run.uploads().segments().get(name)))
                    .extracting(Box::type)
                    .containsExactly("moof", "mdat"));
    var ffmpegMovie = Mp4Samples.read(run.ffmpegOutput());
    var ffmpegSamplesByTrackAndDecodeTime =
        everySampleOf(ffmpegMovie).stream()
            .collect(
                Collectors.toMap(WorkerMediaSmokeTest::trackAndDecodeTime, Function.identity()));
    var uploadedMovie = Mp4Samples.read(run.uploadedOutput());
    assertThat(everySampleOf(uploadedMovie))
        .isNotEmpty()
        .allSatisfy(
            sample ->
                assertThat(sample)
                    .isEqualTo(ffmpegSamplesByTrackAndDecodeTime.get(trackAndDecodeTime(sample))));
    var uploadedVideo = uploadedMovie.samplesOf(uploadedMovie.videoTrack());
    var ffmpegVideo = ffmpegMovie.samplesOf(ffmpegMovie.videoTrack());
    assertThat(uploadedVideo.getFirst().isSync()).isTrue();
    assertThat(uploadedVideo)
        .containsExactlyElementsOf(
            ffmpegVideo.subList(ffmpegVideo.indexOf(uploadedVideo.getFirst()), ffmpegVideo.size()));
  }

  // The output's ftyp and moov, as FFmpeg writes them ahead of its fragments.
  private static byte[] initializationSegmentOf(byte[] ffmpegOutput) {
    var boxes = TopLevelBoxes.of(ffmpegOutput);
    assertThat(boxes).extracting(Box::type).startsWith("ftyp", "moov");
    return Arrays.copyOf(ffmpegOutput, boxes.get(1).end());
  }

  // Every sample of the output, in the order its fragments carry them.
  private static List<Mp4Samples.Sample> everySampleOf(Mp4Samples.Movie movie) {
    return movie.fragments().stream().flatMap(fragment -> fragment.samples().stream()).toList();
  }

  private static List<Long> trackAndDecodeTime(Mp4Samples.Sample sample) {
    return List.of(sample.trackId(), sample.decodeTime());
  }

  @ParameterizedTest(name = "{0} source, {1}, from segment {2}")
  @MethodSource("sourceContainersModesAndStarts")
  @DisplayName(
      "Should upload each media segment with exactly FFmpeg's audio packets that start inside its"
          + " interval when a worker runs a real job")
  void
      shouldUploadEachMediaSegmentWithExactlyFfmpegsAudioPacketsThatStartInsideItsIntervalWhenAWorkerRunsARealJob(
          String container, TranscodeMode mode, int startSequenceNumber) throws Exception {
    var run = runSeekableSourceJob(container, mode, startSequenceNumber);

    var ffmpegAudio =
        FfprobePackets.of(run.ffmpegOutput(), root).stream().filter(Packet::isAudio).toList();
    var names = run.mediaSegmentNames();
    assertThat(names).isNotEmpty();
    for (var name : names) {
      var interval =
          AudioInterval.ofDeliveredSegment(numberOf(name), SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS);
      var uploadedAudio =
          FfprobePackets.of(run.uploads().contentOf(List.of("init.mp4", name)), root).stream()
              .filter(Packet::isAudio)
              .toList();
      assertThat(uploadedAudio)
          .as("the audio packets of %s", name)
          .isNotEmpty()
          .containsExactlyElementsOf(
              ffmpegAudio.stream().filter(packet -> interval.holds(packet.pts())).toList());
    }
  }

  // At one frame per second, libx264's B-frames delay each video packet's decode time by two
  // seconds against the audio that FFmpeg writes beside it.
  @Test
  @DisplayName(
      "Should upload every audio packet FFmpeg writes when a stream copy of a one-frame-per-second"
          + " source reorders its video")
  void
      shouldUploadEveryAudioPacketFfmpegWritesWhenAStreamCopyOfAOneFramePerSecondSourceReordersItsVideo()
          throws Exception {
    var source = oneFramePerSecondSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    job.getExecutionBuilder().setMediaSegmentCount(ONE_FRAME_PER_SECOND_SEGMENT_COUNT);
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());

    var uploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), job.build());

    var ffmpegAudio =
        FfprobePackets.of(launcher.outputOf(fromProto(job.getJobAttemptId())), root).stream()
            .filter(Packet::isAudio)
            .toList();
    assertThat(FfprobePackets.of(uploads.contentOf(uploads.names()), root))
        .filteredOn(Packet::isAudio)
        .isNotEmpty()
        .containsExactlyElementsOf(ffmpegAudio);
  }

  @Test
  @DisplayName(
      "Should upload the start-0 attempt's video packets for every media segment when a"
          + " stream-copy replacement attempt that encodes its audio writes two keyframes into"
          + " FFmpeg's first fragment")
  void
      shouldUploadTheStartZeroAttemptsVideoPacketsWhenACopyReplacementWritesTwoKeyframesIntoFfmpegsFirstFragment()
          throws Exception {
    var source = keyframeBeforeBoundarySource();
    var fromStart = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    var replacement = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    replacement.getExecutionBuilder().setStartSequenceNumber(REPLACEMENT_START_SEQUENCE_NUMBER);
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());

    var fromStartUploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), fromStart.build());
    var replacementUploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), replacement.build());

    // The attempt reads from one period early. Its seek lands on the keyframe at 4.004 s while the
    // encoded audio starts just after 6 s, and FFmpeg writes nothing until every track has a
    // sample, so its first fragment holds the keyframe at 6.006 s too.
    var output = Mp4Samples.read(launcher.outputOf(fromProto(replacement.getJobAttemptId())));
    var videoTrackId = output.videoTrack().trackId();
    assertThat(output.fragments().getFirst().samples())
        .filteredOn(sample -> sample.trackId() == videoTrackId && sample.isSync())
        .hasSize(2);
    assertThat(replacementUploads.names()).containsExactly("init.mp4", "segment2.m4s");
    assertThat(videoSamplesOf(replacementUploads, "segment2.m4s"))
        .isNotEmpty()
        .isEqualTo(videoSamplesOf(fromStartUploads, "segment2.m4s"));
  }

  // DVD-Video carries 24-bit PCM in MPEG-PS, and FFmpeg's DVD PCM decoder reads it in blocks of
  // four samples. The replacement attempt for segment 2 seeks 3 s into the source, one segment
  // before its first, so its decoder starts at the first audio packet after the seek, and the
  // attempt keeps the packets' timestamps. FLAC keeps every sample's value, so each delivered
  // sample must be the source sample of its own time.
  @Test
  @DisplayName(
      "Should deliver every source sample at its own time, from the first one, when a replacement"
          + " attempt for segment 2 encodes the 24-bit DVD PCM of an MPEG-PS source")
  void shouldDeliverEverySourceSampleAtItsOwnTimeWhenAReplacementEncodesDvdPcmOfAnMpegPsSource()
      throws Exception {
    var source = dvdPcmSource();
    var job = countedMpegSourceJob(source);
    job.getExecutionBuilder().setStartSequenceNumber(REPLACEMENT_START_SEQUENCE_NUMBER);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names()).containsExactly("init.mp4", "segment2.m4s", "segment3.m4s");
    var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploads.names())));
    var segmentStart = REPLACEMENT_START_SEQUENCE_NUMBER * SLOT_SECONDS * COUNTED_AUDIO_SAMPLE_RATE;
    var first = delivered.firstTime();
    assertThat(first)
        .as("the first delivered sample's time, less than one FLAC frame after segment 2's start")
        .isBetween(segmentStart, segmentStart + FLAC_FRAME_SAMPLES_AT_48_KHZ - 1);
    assertThat(delivered.sourceSamples(first, DVD_PCM_SOURCE_SAMPLES))
        .as("the source's samples from the first delivered one to the source's end, by time")
        .isEqualTo(new SourceSamples(DVD_PCM_SOURCE_SAMPLES - first, 0, 0));
    assertThat(delivered.sourceSamplesInPlayOrder(first, DVD_PCM_SOURCE_SAMPLES))
        .as("the source's samples from the first delivered one to the source's end, in play order")
        .isEqualTo(new SourceSamples(DVD_PCM_SOURCE_SAMPLES - first, 0, 0));
    assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();
    assertThat(delivered.delivered().length())
        .as("the time after the last delivered sample")
        .isEqualTo(DVD_PCM_SOURCE_SAMPLES);
  }

  // 12 s of H.264 at 64x36 and 24 fps with a keyframe every 2 s and no B-frames, beside 12 s of
  // 24-bit mono DVD PCM at 48 kHz whose sample n holds n + 1, in the VOB that FFmpeg's MPEG-PS
  // muxer writes. Every decoded sample names the source sample it came from.
  private static synchronized Path dvdPcmSource() throws Exception {
    var source = seekableSources.resolve("counted-dvd-pcm.vob");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var arguments =
        Stream.of(
                List.of(
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc=size=64x36:rate=24:duration="
                        + COUNTED_MPEG_SOURCE_SEGMENT_COUNT * SLOT_SECONDS),
                countedAudioInput(DVD_PCM_SOURCE_SAMPLES),
                List.of("-c:v", "libx264", "-g", "48", "-bf", "0", "-c:a", "pcm_dvd", "-f", "vob"))
            .flatMap(List::stream)
            .toList();
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("losslessLayoutChanges")
  @DisplayName(
      "Should keep every source sample in its channel when a lossless encode renames the surround"
          + " pair or pads the layout")
  void shouldKeepEverySourceSampleInItsChannelWhenALosslessEncodeRenamesOrPadsTheLayout(
      LosslessLayoutChange change) throws Exception {
    var source = losslessLayoutSource(change.sourceLayout());
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder().setAudio(losslessLayoutDecision(change));
    job.getExecutionBuilder().setMediaSegmentCount(1);

    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());

    var delivered = root.resolve("delivered.mp4");
    Files.write(delivered, uploads.contentOf(uploadNames(1)));
    assertEverySourceSampleInItsChannel(change, source, delivered);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("losslessRenditionLayoutChanges")
  @DisplayName(
      "Should keep every source sample in its channel when a FLAC or ALAC rendition pads the"
          + " layout, renames the surround pair or keeps the layout")
  void shouldKeepEverySourceSampleInItsChannelWhenALosslessRenditionPadsRenamesOrKeepsTheLayout(
      LosslessLayoutChange change) throws Exception {
    var source = losslessLayoutSource(change.sourceLayout());
    var job = seekableRenditionJob(source, soleRendition(losslessLayoutDecision(change)));

    var uploads = execute(engine(realCapabilities()), seekableSources, job);

    assertEverySourceSampleInItsChannel(change, source, renditionFile(uploads, 1));
  }

  static Stream<LosslessLayoutChange> losslessRenditionLayoutChanges() {
    var flacPads =
        Stream.of(
            keepingEachChannel("2.1", "flac", "5.1(side)"),
            keepingEachChannel("3.1", "flac", "5.1(side)"),
            keepingEachChannel("3.0(back)", "flac", "6.1"),
            keepingEachChannel("4.0", "flac", "6.1"),
            keepingEachChannel("4.1", "flac", "6.1"),
            keepingEachChannel("6.0", "flac", "6.1"),
            keepingEachChannel("7.0", "flac", "7.1"));
    var alacPads =
        Stream.of(
            keepingEachChannel("3.0(back)", "alac", "4.0"),
            keepingEachChannel("quad", "alac", "5.0"),
            keepingEachChannel("2.1", "alac", "5.1"),
            keepingEachChannel("3.1", "alac", "5.1"),
            keepingEachChannel("4.1", "alac", "6.1(back)"),
            movingTheSidePairToTheBackPair("6.0", "alac", "6.1(back)"));
    var renames =
        Stream.of(
            movingTheSidePairToTheBackPair("6.1", "alac", "6.1(back)"),
            movingTheSidePairToTheBackPair("7.1(wide-side)", "alac", "7.1(wide)"));
    var kept = Stream.of(keepingEachChannel("5.1(side)", "flac", "5.1(side)"));
    return Stream.of(flacPads, alacPads, renames, kept).flatMap(changes -> changes);
  }

  private static LosslessLayoutChange keepingEachChannel(
      String sourceLayout, String codec, String outputLayout) {
    return layoutChange(sourceLayout, codec, outputLayout).build();
  }

  private static LosslessLayoutChange movingTheSidePairToTheBackPair(
      String sourceLayout, String codec, String outputLayout) {
    return layoutChange(sourceLayout, codec, outputLayout)
        .sources(channelsOf(sourceLayout, Map.of("SL", "BL", "SR", "BR")))
        .build();
  }

  // The change starts with each source channel in the output channel of the same name.
  private static LosslessLayoutChange.LosslessLayoutChangeBuilder layoutChange(
      String sourceLayout, String codec, String outputLayout) {
    return LosslessLayoutChange.builder()
        .sourceLayout(sourceLayout)
        .codec(codec)
        .outputLayout(outputLayout)
        .contractLayout(CONTRACT_LAYOUTS.get(outputLayout))
        .sources(channelsOf(sourceLayout, Map.of()));
  }

  // Each output channel holds one source channel. A source channel moves to the output channel
  // that the moves name for it, and every other source channel keeps its name.
  private static Map<String, String> channelsOf(String sourceLayout, Map<String, String> moves) {
    return SpeakerLayout.named(sourceLayout).speakers().stream()
        .map(Speaker::name)
        .collect(
            Collectors.toMap(channel -> moves.getOrDefault(channel, channel), Function.identity()));
  }

  private static VariantJob seekableRenditionJob(Path source, AudioRenditions.Builder renditions) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder().setAudioRenditions(renditions);
    job.getExecutionBuilder().setMediaSegmentCount(1);
    return job.build();
  }

  // A seekable source holds its video as stream 0 and its one audio stream as stream 1.
  private static AudioRenditions.Builder soleRendition(AudioDecision.Builder decision) {
    return AudioRenditions.newBuilder()
        .putRenditionsByStreamIndex(1, renditionWith(decision))
        .setDefaultTrackStreamIndex(1);
  }

  private Path renditionFile(MediaUploads uploads, int streamIndex) throws Exception {
    return playable(uploads.contentOf(uploadsOfRendition(uploads, streamIndex)));
  }

  private static AudioDecision.Builder losslessLayoutDecision(LosslessLayoutChange change) {
    return encodedTo(change.codec())
        .setChannels(SpeakerLayout.named(change.outputLayout()).channelCount())
        .setChannelLayout(change.contractLayout());
  }

  private void assertEverySourceSampleInItsChannel(
      LosslessLayoutChange change, Path source, Path delivered) throws Exception {
    var output = SpeakerLayout.named(change.outputLayout());
    var sourceLayout = SpeakerLayout.named(change.sourceLayout());
    var sourceChannels = decodedChannels(source, sourceLayout.channelCount());
    var deliveredChannels = decodedChannels(delivered, output.channelCount());
    assertThat(deliveredChannels[0]).hasSameSizeAs(sourceChannels[0]);
    for (var index = 0; index < output.channelCount(); index++) {
      var speaker = output.speakers().get(index);
      var held = change.sources().get(speaker.name());
      if (held == null) {
        assertThat(deliveredChannels[index]).as("added channel %s", speaker).containsOnly(0);
        continue;
      }

      assertThat(deliveredChannels[index])
          .as("%s, which holds the source's %s", speaker, held)
          .isEqualTo(sourceChannels[sourceLayout.speakers().indexOf(Speaker.valueOf(held))]);
    }
  }

  @ParameterizedTest(name = "{0} to {1}-bit FLAC")
  @CsvSource({"pcm_s16le, 16", "pcm_s24le, 24", "truehd, 24"})
  @DisplayName("Should preserve every decoded sample when FLAC encodes integer PCM or TrueHD")
  void shouldPreserveEveryDecodedSampleWhenFlacEncodesIntegerPcmOrTrueHd(String codec, int bits)
      throws Exception {
    var options =
        codec.equals("truehd")
            ? List.of("-c:a", "truehd", "-strict:a", "experimental")
            : List.of("-c:a", codec);
    var source = reencodedAudio(losslessSource("stereo", 48_000), codec, options);

    var delivered = encodedRendition(source, stereo("flac"));

    assertFlacDepth(delivered, bits);
    var original = decodedChannels(source, 2);
    var encoded = decodedChannels(delivered, 2);
    for (var channel = 0; channel < original.length; channel++) {
      assertThat(encoded[channel])
          .as("channel %d", channel)
          .isNotEmpty()
          .isEqualTo(original[channel]);
    }
  }

  private Path encodedRendition(Path source, AudioDecision.Builder decision) throws Exception {
    var job = seekableRenditionJob(source, soleRendition(decision));
    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job);
    return renditionFile(uploads, 1);
  }

  private static void assertFlacDepth(Path delivered, int bits) throws Exception {
    assertThat(
            ffprobe(List.of("-show_entries", "stream=codec_name,bits_per_raw_sample"), delivered))
        .as("rendition codec and written bit depth")
        .isEqualTo("flac," + bits);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"pcm_s32le", "pcm_f32le"})
  @DisplayName("Should write 24 bits when FLAC encodes 32-bit integer or floating-point PCM")
  void shouldWrite24BitsWhenFlacEncodes32BitIntegerOrFloatingPointPcm(String codec)
      throws Exception {
    var source = monoSignal(codec, "0.5*sin(2*PI*997*t)", 48_000);

    var delivered = encodedRendition(source, monoFlac());

    assertFlacDepth(delivered, 24);
    var original = decodedChannels(source, 1)[0];
    var encoded = decodedChannels(delivered, 1)[0];
    assertThat(encoded).hasSameSizeAs(original);
    assertThat(Arrays.stream(original).anyMatch(sample -> (sample & 0xff) != 0))
        .as("source uses bits below the 24th")
        .isTrue();
    // One 24-bit step is 256 in signed 32-bit PCM. Allow two steps for dither and rounding.
    var peakError =
        IntStream.range(0, original.length)
            .mapToLong(i -> Math.abs((long) encoded[i] - original[i]))
            .max()
            .orElseThrow();
    assertThat(peakError).as("peak error in 32-bit PCM").isBetween(1L, 512L);
  }

  private Path monoSignal(String codec, String expression, int rate) throws Exception {
    var source = root.resolve(codec + ".mkv");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=64x36:rate=24:duration=6",
            "-f",
            "lavfi",
            "-i",
            "aevalsrc=" + expression + ":s=" + rate + ":d=6",
            "-c:v",
            "libx264",
            "-g",
            "48",
            "-c:a",
            codec),
        source);
    return source;
  }

  @Test
  @DisplayName("Should suppress quantization harmonics when FLAC dithers decoded AAC to 16 bits")
  void shouldSuppressQuantizationHarmonicsWhenFlacDithersDecodedAacTo16Bits() throws Exception {
    var source = monoSignal("aac", "10^(-90/20)*sin(2*PI*1000*t)", 48_000);

    var delivered = encodedRendition(source, monoFlac());

    assertFlacDepth(delivered, 16);
    var samples = decodedFloatChannels(delivered, 1, List.of())[0];
    for (var hz = 2000; hz <= MATRIX_SAMPLE_RATE / 2; hz += 1000) {
      // At Nyquist the positive and negative frequency bins coincide.
      var amplitude = toneAmplitude(samples, hz);
      var peak = hz == MATRIX_SAMPLE_RATE / 2 ? amplitude / 2 : amplitude;
      assertThat(decibels(peak)).as("%d Hz harmonic, dBFS", hz).isLessThanOrEqualTo(-130);
    }

    var fundamental = toneAmplitude(samples, 1000);
    assertThat(decibels(fundamental)).as("1 kHz tone, dBFS").isCloseTo(-90, within(0.2));
    // Triangular dither plus rounding has an RMS error of half a quantization step.
    var noise = residualBesideTone(samples, 1000) * fundamental / Math.sqrt(2);
    assertThat(noise * 32_768).as("noise in 16-bit steps").isCloseTo(0.5, within(0.02));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"aac", "ac3", "eac3"})
  @DisplayName("Should write 48 kHz when AAC, AC-3 or E-AC-3 encodes a 96 kHz track")
  void shouldWrite48KhzWhenAacAc3OrEac3EncodesA96KhzTrack(String codec) throws Exception {
    var source = losslessSource("stereo", 96_000);

    var delivered = encodedRendition(source, stereo(codec));

    var stream = ffprobe(List.of("-show_entries", "stream=codec_name,sample_rate"), delivered);
    assertThat(stream.split(",")).startsWith(codec, "48000");
  }

  @Test
  @DisplayName("Should lose at most 0.1 dB at 21 kHz when resampling from 44.1 to 48 kHz")
  void shouldLoseAtMostPointOneDbAt21KhzWhenResamplingFrom44100To48000Hz() throws Exception {
    var source = monoSignal("pcm_f32le", "0.5*sin(2*PI*21000*t)", 44_100);

    var delivered = encodedRendition(source, monoFlac().setOutputSampleRateHz(48_000));

    assertThat(ffprobe(List.of("-show_entries", "stream=sample_rate"), delivered))
        .isEqualTo("48000");
    var samples = decodedFloatChannels(delivered, 1, List.of())[0];
    assertThat(decibels(toneAmplitude(samples, 21_000) / 0.5))
        .as("gain at 21 kHz, dB")
        .isCloseTo(0, within(0.1));
  }

  @ParameterizedTest(name = "{0} at {1} bits")
  @CsvSource({"flac, 24", "alac, 16"})
  @DisplayName(
      "Should write the named rate and depth when a lossless encode steps 96 kHz down to 48 kHz")
  void shouldWriteTheNamedRateAndDepthWhenALosslessEncodeSteps96KhzDownTo48Khz(
      String codec, int bitDepth) throws Exception {
    var source = losslessSource("stereo", 96_000);
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec(codec)
        .setChannels(2)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)
        .setOutputSampleRateHz(48_000)
        .setOutputBitDepth(bitDepth);
    job.getExecutionBuilder().setMediaSegmentCount(1);

    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());

    var delivered = root.resolve("delivered.mp4");
    Files.write(delivered, uploads.contentOf(uploadNames(1)));
    assertThat(
            ffprobe(
                List.of("-select_streams", "a:0", "-show_entries", "stream=sample_rate"),
                delivered))
        .isEqualTo("48000");
    var samples = Arrays.stream(decodedChannels(delivered, 2)).flatMapToInt(Arrays::stream);
    var belowDepth = (1 << (Integer.SIZE - bitDepth)) - 1;
    assertThat(samples.filter(sample -> (sample & belowDepth) != 0).count())
        .as("samples with bits below %d", bitDepth)
        .isZero();
    var frameDurations =
        ffprobe(List.of("-select_streams", "a:0", "-show_entries", "packet=duration"), delivered)
            .lines()
            .toList();
    if ("flac".equals(codec)) {
      // ADR 0043: FLAC frames of the sample rate divided by 20; only the last may be shorter.
      assertThat(frameDurations.subList(0, frameDurations.size() - 1)).containsOnly("2400");
    }
  }

  @ParameterizedTest(name = "{0}-bit")
  @ValueSource(ints = {24, 16})
  @DisplayName(
      "Should keep every unsummed channel's samples and hold the summed pair under its ceiling"
          + " when FLAC writes 7.1 as 5.1")
  void
      shouldKeepEveryUnsummedChannelsSamplesAndHoldTheSummedPairUnderItsCeilingWhenFlacWrites71As51(
          int bitDepth) throws Exception {
    var noise = noiseSource("7.1", "white", "1.0");
    var source =
        bitDepth == 16
            ? reencodedAudio(noise, "s16", List.of("-c:a", "flac", "-sample_fmt", "s16"))
            : noise;
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("flac")
        .setChannels(6)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE);
    job.getExecutionBuilder().setMediaSegmentCount(1);

    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());

    var delivered = root.resolve("downmix-7.1-to-5.1-" + bitDepth + ".mp4");
    Files.write(delivered, uploads.contentOf(uploadNames(1)));
    var sourceChannels = decodedChannels(source, 8);
    var deliveredChannels = decodedChannels(delivered, 6);
    assertThat(deliveredChannels[0]).hasSameSizeAs(sourceChannels[0]);
    for (var channel = 0; channel < 4; channel++) {
      assertThat(deliveredChannels[channel])
          .as("unsummed channel %s", SpeakerLayout.named("5.1").speakers().get(channel))
          .isEqualTo(sourceChannels[channel]);
    }

    // 7.1 is FL FR FC LFE BL BR SL SR, so each 5.1 surround sums one back and one side channel.
    assertThat(peakOf(matrixSum(sourceChannels[4], sourceChannels[6]))).isGreaterThan(1.0);
    assertThat(peakOf(deliveredChannels[4])).isLessThan(MINUS_0_8_DBFS);
    assertThat(peakOf(deliveredChannels[5])).isLessThan(MINUS_0_8_DBFS);
  }

  @Test
  @DisplayName(
      "Should keep the channels that a pad adds silent when a lossless encode resamples and pads the"
          + " layout")
  void shouldKeepTheChannelsThatAPadAddsSilentWhenALosslessEncodeResamplesAndPadsTheLayout()
      throws Exception {
    var source = losslessSource("4.0", 96_000);
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    var output = SpeakerLayout.named("6.1");
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("flac")
        .setChannels(output.channelCount())
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE)
        .setOutputSampleRateHz(48_000);
    job.getExecutionBuilder().setMediaSegmentCount(1);

    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());

    var delivered = root.resolve("delivered.mp4");
    Files.write(delivered, uploads.contentOf(uploadNames(1)));
    var deliveredChannels = decodedChannels(delivered, output.channelCount());
    for (var added : List.of(Speaker.LFE, Speaker.SL, Speaker.SR)) {
      assertThat(deliveredChannels[output.speakers().indexOf(added)])
          .as("added channel %s", added)
          .containsOnly(0);
    }

    assertThat(deliveredChannels[output.speakers().indexOf(Speaker.FL)])
        .isNotEqualTo(new int[deliveredChannels[0].length]);
  }

  @Test
  @DisplayName(
      "Should mix at the Lo/Ro levels that the first AC-3 frame signals when FLAC writes stereo")
  void shouldMixAtTheLoRoLevelsThatTheFirstAc3FrameSignalsWhenFlacWritesStereo() throws Exception {
    var source = ac3WithLoRoLevelsSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("flac")
        .setChannels(2)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    job.getExecutionBuilder().setMediaSegmentCount(1);

    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());

    var delivered = root.resolve("downmix-ac3-to-stereo.mp4");
    Files.write(delivered, uploads.contentOf(uploadNames(1)));
    // 5.1(side) is FL FR FC LFE SL SR; the track signals 0.5 for its centre and its surrounds.
    var sourceChannels = decodedChannels(source, 6, "-drc_scale", "0");
    var deliveredChannels = decodedChannels(delivered, 2);
    var left = loRoSum(sourceChannels[0], sourceChannels[2], sourceChannels[4]);
    var right = loRoSum(sourceChannels[1], sourceChannels[2], sourceChannels[5]);
    assertThat(relativeErrorOf(deliveredChannels[0], left)).isLessThan(0.01);
    assertThat(relativeErrorOf(deliveredChannels[1], right)).isLessThan(0.01);
  }

  private static final double MINUS_0_8_DBFS = 0.912;

  private static double[] matrixSum(int[] back, int[] side) {
    var sum = new double[back.length];
    for (var frame = 0; frame < back.length; frame++) {
      sum[frame] = Math.sqrt(0.5) * ((double) back[frame] + side[frame]) / FULL_SCALE;
    }

    return sum;
  }

  private static double[] loRoSum(int[] front, int[] centre, int[] surround) {
    var sum = new double[front.length];
    for (var frame = 0; frame < front.length; frame++) {
      sum[frame] = (front[frame] + 0.5 * centre[frame] + 0.5 * surround[frame]) / FULL_SCALE;
    }

    return sum;
  }

  private static final double FULL_SCALE = 2_147_483_648.0;

  private static double peakOf(double[] samples) {
    return Arrays.stream(samples).map(Math::abs).max().orElseThrow();
  }

  private static double peakOf(int[] samples) {
    return Arrays.stream(samples)
        .mapToDouble(sample -> Math.abs(sample / FULL_SCALE))
        .max()
        .orElseThrow();
  }

  // The RMS of the difference over the RMS of the expected samples.
  // AC-3 holds whole frames of 1,536 samples, so the delivered audio may end a frame earlier.
  private static double relativeErrorOf(int[] delivered, double[] expected) {
    assertThat(delivered.length).isCloseTo(expected.length, within(1_536));
    var error = 0.0;
    var signal = 0.0;
    for (var frame = 0; frame < Math.min(delivered.length, expected.length); frame++) {
      var difference = delivered[frame] / FULL_SCALE - expected[frame];
      error += difference * difference;
      signal += expected[frame] * expected[frame];
    }

    return Math.sqrt(error / signal);
  }

  // The seekable source's video, and AC-3 5.1(side) of quiet pink noise whose frames signal 0.5
  // for the Lo/Ro centre and surround levels.
  private static Path ac3WithLoRoLevelsSource() throws Exception {
    return reencodedAudio(
        noiseSource("5.1(side)", "pink", "0.2"),
        "ac3-loro",
        List.of(
            "-c:a",
            "ac3",
            "-b:a",
            "640k",
            "-dmix_mode",
            "loro",
            "-loro_cmixlev",
            "0.5",
            "-loro_surmixlev",
            "0.5"));
  }

  // The source's video, and its audio encoded with the options.
  private static synchronized Path reencodedAudio(
      Path original, String suffix, List<String> audioOptions) throws Exception {
    var name = original.getFileName().toString().replace(".mkv", "-" + suffix + ".mkv");
    var source = original.resolveSibling(name);
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var arguments =
        new ArrayList<>(List.of("-i", original.toString(), "-map", "0", "-c:v", "copy"));
    arguments.addAll(audioOptions);
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  // ADR 0050's downmix matrix: each source writes expressions into named channels of the seekable
  // source's audio, and every other channel is silent.
  private static final int MATRIX_SAMPLE_RATE = 48_000;
  private static final int MATRIX_SOURCE_SECONDS = 6;
  private static final int MATRIX_SEGMENT_SECONDS = 6;
  // Every tone below completes whole cycles in this window, so each reading excludes the others.
  private static final int MATRIX_READ_FROM = MATRIX_SAMPLE_RATE;
  private static final int MATRIX_READ_LENGTH = 4 * MATRIX_SAMPLE_RATE;
  private static final String DIALOGUE_TONE = "0.1*sin(2*PI*1000*t)";
  private static final double DIALOGUE_SIDE_DB = 20 * Math.log10(0.1 * Math.sqrt(0.5));
  private static final String LOUD_TONE = "0.501187*sin(2*PI*1000*t)";
  // A quarter of the sample rate at 45°, so that every sample lies 3 dB below the tone's peak and
  // a limiter that reads only samples lets the sum pass its ceiling between them.
  private static final String INTERSAMPLE_LOUD_TONE = "0.501187*sin(2*PI*12000*t+PI/4)";
  private static final String LFE_TONE = "0.1*sin(2*PI*50*t)";
  private static final double LOSSY_TONE_TOLERANCE_DB = 0.5;
  private static final double LOSSLESS_TONE_TOLERANCE_DB = 0.05;
  // A measured result for this tone, not a bound: each lossy codec at 192 kb/s decoded it near −3
  // dBTP, and a limiter that reads only samples let AAC through above 0 dBTP.
  private static final double LOSSY_192K_CEILING_DBTP = -2.0;
  // ADR 0050: the Annex 2 filter reads a FLAC or ALAC downmix no more than 0.01 dB above −1 dBTP.
  private static final double LOSSLESS_CEILING_DBTP = -1.0 + 0.01;
  private static final int MATRIX_SOURCE_SAMPLES = MATRIX_SOURCE_SECONDS * MATRIX_SAMPLE_RATE;
  private static final int CLICK_POSITION = 120_017;
  private static final int LAST_CLICK_POSITION = MATRIX_SOURCE_SAMPLES - 1;
  private static final double CLICK_AMPLITUDE = 0.5;
  private static final String CLICKS =
      CLICK_AMPLITUDE + "*(eq(n," + CLICK_POSITION + ")+eq(n," + LAST_CLICK_POSITION + "))";
  private static final String ONE_SIXTEEN_BIT_STEP = "1/32768";
  private static final double MIX_LEVEL_TOLERANCE_DB = 0.1;
  private static final Map<String, Integer> LEVEL_TONES =
      Map.of("FL", 250, "FR", 350, "FC", 450, "SL", 550, "SR", 650);

  /** A stereo or mono downmix in one codec, at the written depth when the job names one. */
  record Downmix(String codec, String layout, OptionalInt bitDepth) {

    static Downmix to(String codec, String layout) {
      return new Downmix(codec, layout, OptionalInt.empty());
    }

    Downmix atBits(int depth) {
      return new Downmix(codec, layout, OptionalInt.of(depth));
    }

    boolean isLossless() {
      return "flac".equals(codec) || "alac".equals(codec);
    }

    AudioChannelLayout contractLayout() {
      return "mono".equals(layout)
          ? AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO
          : AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO;
    }

    @Override
    public String toString() {
      var depth = bitDepth.isPresent() ? " " + bitDepth.getAsInt() + "-bit" : "";
      return codec + depth + " " + layout;
    }
  }

  /**
   * FLAC audio in the layout at the depth, whose named channels hold FFmpeg expressions of time
   * {@code t} and sample number {@code n}.
   */
  @Builder
  record MatrixSource(
      String name, String layout, Map<String, String> channels, int bitDepth, int seconds) {}

  private static MatrixSource.MatrixSourceBuilder matrixSource(String name, String layout) {
    return MatrixSource.builder()
        .name(name)
        .layout(layout)
        .bitDepth(24)
        .seconds(MATRIX_SOURCE_SECONDS);
  }

  static Stream<Downmix> stereoDownmixes() {
    return Stream.of(
        Downmix.to("aac", "stereo"),
        Downmix.to("ac3", "stereo"),
        Downmix.to("eac3", "stereo"),
        Downmix.to("flac", "stereo").atBits(16),
        Downmix.to("alac", "stereo").atBits(16));
  }

  static Stream<Arguments> surroundSourcesAndStereoDownmixes() {
    return Stream.of("5.1", "7.1")
        .flatMap(layout -> stereoDownmixes().map(downmix -> Arguments.of(layout, downmix)));
  }

  @ParameterizedTest(name = "{0} to {1}")
  @MethodSource("surroundSourcesAndStereoDownmixes")
  @DisplayName(
      "Should write the dialogue at -3 dB on each side when a downmix to stereo carries a centre"
          + " tone")
  void shouldWriteTheDialogueAtMinus3DbOnEachSideWhenADownmixToStereoCarriesACentreTone(
      String layout, Downmix downmix) throws Exception {
    var source =
        matrixSourceFile(
            matrixSource("dialogue-" + layout, layout)
                .channels(Map.of("FC", DIALOGUE_TONE))
                .build());

    var delivered = decodedDownmix(source, downmix);

    for (var side = 0; side < 2; side++) {
      assertThat(decibels(toneAmplitude(delivered[side], 1000)))
          .as("side %d of the dialogue, dBFS", side)
          .isCloseTo(DIALOGUE_SIDE_DB, within(LOSSY_TONE_TOLERANCE_DB));
    }
  }

  // #395's dialogue scene holds a 1 kHz tone at -20 dBFS peak in the centre of a 5.1 track alone.
  // The job copies the source's stereo AAC track as the default track, and downmixes the dialogue
  // track to an AAC stereo rendition with ADR 0050's matrix and limiter.
  @Test
  @DisplayName(
      "Should write the dialogue at -3 dB on each side and decode no sample above full scale when a"
          + " rendition downmixes a 5.1 track to AAC stereo beside a copied track")
  void shouldWriteTheDialogueAtMinus3DbOnEachSideWhenARenditionDownmixes51ToAacStereoBesideACopy()
      throws Exception {
    var source =
        sourceWithAStereoTrackBefore(
            matrixSource("dialogue-5.1", "5.1").channels(Map.of("FC", DIALOGUE_TONE)).build());
    var stereoAac =
        encodedTo("aac")
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)
            .setBitrateBitsPerSecond(192_000);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, renditionWith(stereoAac))
            .setDefaultTrackStreamIndex(1);

    var uploads =
        execute(
            engine(realCapabilities()), seekableSources, seekableRenditionJob(source, renditions));

    assertThat(uploads.names())
        .containsExactlyInAnyOrder(
            "init.mp4",
            "segment0.m4s",
            "1/init.mp4",
            "1/segment0.m4s",
            "2/init.mp4",
            "2/segment0.m4s");
    // A rendition drops the AAC priming frame, the source's first packet, which starts before zero.
    var sourcePackets = audioPacketHashes(source);
    assertThat(audioPacketHashes(renditionFile(uploads, 1)))
        .as("the packets of the copied rendition")
        .isEqualTo(sourcePackets.subList(1, sourcePackets.size()));
    var delivered = decodedFloatChannels(renditionFile(uploads, 2), 2, List.of());
    for (var side = 0; side < 2; side++) {
      assertThat(decibels(toneAmplitude(delivered[side], 1000)))
          .as("side %d of the dialogue, dBFS", side)
          .isCloseTo(DIALOGUE_SIDE_DB, within(LOSSY_TONE_TOLERANCE_DB));
      assertThat(samplePeak(delivered[side])).as("side %d's sample peak", side).isLessThan(1.0);
    }
  }

  // A -6 dBFS tone in every channel of a 5.1 track sums above full scale in a stereo downmix. The
  // job copies the source's stereo AAC track as the default track and downmixes the loud track to
  // a stereo rendition. The limiter holds −3 dBTP before a lossy encode and −1 dBTP before a
  // lossless one. The decoded true peak must stay below the threshold that the variant's loud test
  // uses for the codec, and no decoded sample may reach full scale. The rendition drops the frame
  // before zero, as #503 requires, so a lossy decoder starts without that frame's overlap. The test
  // therefore reads the true peak starting with the rendition's second frame.
  @ParameterizedTest(name = "5.1 to {0}")
  @MethodSource("stereoDownmixes")
  @DisplayName(
      "Should decode no sample above full scale and hold the codec's ceiling from the second frame"
          + " on when a rendition downmixes a loud 5.1 track to stereo beside a copied track")
  void shouldDecodeNoSampleAboveFullScaleAndHoldTheCodecsCeilingWhenARenditionDownmixesALoudTrack(
      Downmix downmix) throws Exception {
    var source =
        sourceWithAStereoTrackBefore(
            everyChannel("intersample-loud-5.1", "5.1", INTERSAMPLE_LOUD_TONE).build());
    var stereo =
        encodedTo(downmix.codec())
            .setChannelLayout(downmix.contractLayout())
            .setBitrateBitsPerSecond(192_000);
    downmix.bitDepth().ifPresent(stereo::setOutputBitDepth);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copiedRendition("aac"))
            .putRenditionsByStreamIndex(2, renditionWith(stereo))
            .setDefaultTrackStreamIndex(1);

    var uploads =
        execute(
            engine(realCapabilities()), seekableSources, seekableRenditionJob(source, renditions));

    var delivered = decodedFloatChannels(renditionFile(uploads, 2), 2, List.of());
    var ceiling = downmix.isLossless() ? LOSSLESS_CEILING_DBTP : LOSSY_192K_CEILING_DBTP;
    for (var side = 0; side < 2; side++) {
      assertThat(samplePeak(delivered[side])).as("side %d's sample peak", side).isLessThan(1.0);
      assertThat(AnnexTwoMeter.truePeakDb(delivered[side], renditionFrameSamples(downmix.codec())))
          .as("side %d's true peak starting with the second frame, dBTP", side)
          .isLessThan(ceiling);
    }
  }

  // Returns the number of samples in one frame of the codec's stereo rendition at 48 kHz.
  private static int renditionFrameSamples(String codec) {
    return switch (codec) {
      case "aac" -> 1_024;
      case "ac3", "eac3" -> 1_536;
      case "flac" -> FLAC_FRAME_SAMPLES_AT_48_KHZ;
      case "alac" -> ALAC_FRAME_SAMPLES;
      default -> throw new IllegalArgumentException("no rendition frame length for " + codec);
    };
  }

  // Returns a source that holds the scene's video, a 48 kHz stereo AAC tone as stream 1 and the
  // scene's track as stream 2.
  private static synchronized Path sourceWithAStereoTrackBefore(MatrixSource scene)
      throws Exception {
    var sceneFile = matrixSourceFile(scene);
    var source = seekableSources.resolve("stereo-then-" + scene.name() + ".mkv");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    runFfmpeg(
        List.of(
            "-i",
            sceneFile.toString(),
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=" + MATRIX_SOURCE_SECONDS,
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-map",
            "0:a",
            "-c:v",
            "copy",
            "-c:a:0",
            "aac",
            "-ac:a:0",
            "2",
            "-c:a:1",
            "copy"),
        source);
    generatedSeekableSources.add(source);
    return source;
  }

  @ParameterizedTest(name = "{0} to {1}")
  @MethodSource("surroundSourcesAndStereoDownmixes")
  @DisplayName(
      "Should decode no sample above full scale and hold the codec's ceiling when a downmix to"
          + " stereo sums a -6 dBFS tone in every channel")
  void shouldDecodeNoSampleAboveFullScaleAndHoldTheCodecsCeilingWhenADownmixSumsALoudTone(
      String layout, Downmix downmix) throws Exception {
    var source =
        matrixSourceFile(
            everyChannel("intersample-loud-" + layout, layout, INTERSAMPLE_LOUD_TONE).build());

    var delivered = decodedDownmix(source, downmix);

    var ceiling = downmix.isLossless() ? LOSSLESS_CEILING_DBTP : LOSSY_192K_CEILING_DBTP;
    for (var side = 0; side < 2; side++) {
      assertThat(samplePeak(delivered[side])).as("side %d's sample peak", side).isLessThan(1.0);
      assertThat(AnnexTwoMeter.truePeakDb(delivered[side]))
          .as("side %d's true peak, dBTP", side)
          .isLessThan(ceiling);
    }
  }

  @ParameterizedTest(name = "2.1 to {0}")
  @MethodSource("stereoDownmixes")
  @DisplayName(
      "Should write the LFE tone at -3 dB on both sides when a downmix steps 2.1 to stereo")
  void shouldWriteTheLfeToneAtMinus3DbOnBothSidesWhenADownmixSteps21ToStereo(Downmix downmix)
      throws Exception {
    var source =
        matrixSourceFile(matrixSource("lfe-2.1", "2.1").channels(Map.of("LFE", LFE_TONE)).build());

    var delivered = decodedDownmix(source, downmix);

    var tolerance = downmix.isLossless() ? LOSSLESS_TONE_TOLERANCE_DB : LOSSY_TONE_TOLERANCE_DB;
    for (var side = 0; side < 2; side++) {
      assertThat(decibels(toneAmplitude(delivered[side], 50)))
          .as("side %d of the LFE tone, dBFS", side)
          .isCloseTo(DIALOGUE_SIDE_DB, within(tolerance));
    }
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"flac", "alac"})
  @DisplayName(
      "Should keep the limited tone a sine when a 16-bit source's channels sum above full scale"
          + " in the matrix")
  void shouldKeepTheLimitedToneASineWhenA16BitSourcesChannelsSumAboveFullScaleInTheMatrix(
      String codec) throws Exception {
    var source =
        matrixSourceFile(everyChannel("loud-16-bit", "5.1", LOUD_TONE).bitDepth(16).build());

    var delivered = decodedDownmix(source, Downmix.to(codec, "stereo").atBits(16));

    for (var side = 0; side < 2; side++) {
      assertThat(decibels(residualBesideTone(delivered[side], 1000)))
          .as("side %d's residual beside the limited tone, dB", side)
          .isLessThan(-40.0);
    }
  }

  @ParameterizedTest(name = "{0}-bit source")
  @ValueSource(ints = {16, 24})
  @DisplayName(
      "Should dither the summed side when a 16-bit FLAC downmix writes a level between two steps")
  void shouldDitherTheSummedSideWhenA16BitFlacDownmixWritesALevelBetweenTwoSteps(int bitDepth)
      throws Exception {
    var source =
        matrixSourceFile(
            matrixSource("one-step-surround-" + bitDepth, "5.1")
                .channels(Map.of("BL", ONE_SIXTEEN_BIT_STEP))
                .bitDepth(bitDepth)
                .build());
    var job = downmixJob(source, Downmix.to("flac", "stereo").atBits(16));

    var delivered = deliveredMedia(job, "one-step-surround-" + bitDepth);

    // 5.1 is FL FR FC LFE BL BR; the left side holds 0.7071 of one 16-bit step, which rounding
    // writes as 1 in every sample and TPDF dither spreads around it.
    var settled = 4_800;
    var left = decodedChannels(delivered, 2)[0];
    var steps = Arrays.stream(left, settled, left.length - settled).map(s -> s >> 16).toArray();
    assertThat(Arrays.stream(steps).distinct().count()).as("distinct steps").isGreaterThan(2);
    assertThat(Arrays.stream(steps).average().orElseThrow())
        .as("mean step")
        .isCloseTo(Math.sqrt(0.5), within(0.05));
  }

  static Stream<Downmix> clickDownmixes() {
    return Stream.of(
        Downmix.to("aac", "stereo"),
        Downmix.to("ac3", "stereo"),
        Downmix.to("eac3", "stereo"),
        Downmix.to("flac", "stereo"),
        Downmix.to("alac", "stereo"));
  }

  @ParameterizedTest(name = "5.1 to {0}")
  @MethodSource("clickDownmixes")
  @DisplayName(
      "Should keep each centre click at its sample position, the source's last sample included,"
          + " when a downmix steps 5.1 to stereo")
  void shouldKeepEachCentreClickAtItsSamplePositionWhenADownmixSteps51ToStereo(Downmix downmix)
      throws Exception {
    var source =
        matrixSourceFile(matrixSource("clicks-5.1", "5.1").channels(Map.of("FC", CLICKS)).build());

    var delivered =
        decodedFromMediaTimeZero(deliveredMedia(downmixJob(source, downmix), "clicks"), 2);

    var halfway = MATRIX_SOURCE_SAMPLES / 2;
    for (var side = 0; side < 2; side++) {
      assertThat(peakPosition(delivered[side], 0, halfway))
          .as("side %d's first click", side)
          .isEqualTo(CLICK_POSITION);
      assertThat(peakPosition(delivered[side], halfway, delivered[side].length))
          .as("side %d's click on the source's last sample", side)
          .isEqualTo(LAST_CLICK_POSITION);
    }

    // A lossy codec writes whole frames, so its last frame may run past the source's last sample.
    if (!downmix.isLossless()) {
      assertThat(delivered[0]).hasSizeGreaterThanOrEqualTo(MATRIX_SOURCE_SAMPLES);
      return;
    }

    assertThat(delivered[0]).hasSize(MATRIX_SOURCE_SAMPLES);
    for (var side = 0; side < 2; side++) {
      assertThat(
              new double[] {delivered[side][CLICK_POSITION], delivered[side][LAST_CLICK_POSITION]})
          .as("side %d's clicks", side)
          .containsExactly(
              new double[] {CLICK_AMPLITUDE * Math.sqrt(0.5), CLICK_AMPLITUDE * Math.sqrt(0.5)},
              within(1e-6));
    }
  }

  static Stream<Arguments> signalledLevelsOutputsAndStarts() {
    return Stream.of(
            new SignalledLevels("ac3", 0.594604, 0.5),
            new SignalledLevels("eac3", 0.594604, 0.5),
            new SignalledLevels("eac3", 0.5, MINUS_3_DB_LEVEL))
        .flatMap(
            levels ->
                Stream.of("stereo", "mono")
                    .flatMap(
                        layout ->
                            Stream.of(0, REPLACEMENT_START_SEQUENCE_NUMBER)
                                .map(start -> Arguments.of(levels, layout, start))));
  }

  private static final double MINUS_3_DB_LEVEL = 0.707107;

  /**
   * The Lo/Ro levels that an AC-3 or E-AC-3 track signals. FFmpeg's E-AC-3 encoder writes no centre
   * or surround mix level from center_mixlev or surround_mixlev, so an E-AC-3 track signals them
   * through its Lo/Ro levels.
   */
  record SignalledLevels(String codec, double centre, double surround) {

    List<String> encoderOptions() {
      var centreLevel = String.valueOf(centre);
      var surroundLevel = String.valueOf(surround);
      if ("ac3".equals(codec)) {
        return List.of("-center_mixlev", centreLevel, "-surround_mixlev", surroundLevel);
      }

      return List.of(
          "-dmix_mode", "loro", "-loro_cmixlev", centreLevel, "-loro_surmixlev", surroundLevel);
    }

    // Levels that differ from these in both the centre and the surrounds.
    SignalledLevels others() {
      return new SignalledLevels(codec, otherThan(centre), otherThan(surround));
    }

    private static double otherThan(double level) {
      return Double.compare(level, MINUS_3_DB_LEVEL) == 0 ? 0.5 : MINUS_3_DB_LEVEL;
    }

    @Override
    public String toString() {
      return String.format(Locale.ROOT, "%s centre %.3f surround %.3f", codec, centre, surround);
    }
  }

  @ParameterizedTest(name = "{0}, {1}, from segment {2}")
  @MethodSource("signalledLevelsOutputsAndStarts")
  @DisplayName(
      "Should mix the centre and surrounds at the levels that the first frame signals when an"
          + " attempt downmixes AC-3 or E-AC-3 from the start or from a seek")
  void shouldMixTheCentreAndSurroundsAtTheSignalledLevelsWhenAnAttemptDownmixesFromAStartOrSeek(
      SignalledLevels levels, String layout, int startSequenceNumber) throws Exception {
    var source = signalledLevelsSource(levels);
    var job = downmixJob(source, Downmix.to("flac", layout));
    job.getExecutionBuilder()
        .setMediaSegmentCount(SEEKABLE_SOURCE_SECONDS / MATRIX_SEGMENT_SECONDS)
        .setStartSequenceNumber(startSequenceNumber);

    var deliveredFile = deliveredMedia(job, "levels-" + layout + "-" + startSequenceNumber);

    var decoder = List.of("-drc_scale", "0", "-target_level", "-31");
    var sourceChannels = decodedFloatChannels(source, 6, decoder);
    var outputChannels = "mono".equals(layout) ? 1 : 2;
    var delivered = decodedFloatChannels(deliveredFile, outputChannels, List.of());
    var expected = expectedLevelGains(levels, layout);
    for (var output = 0; output < outputChannels; output++) {
      var gains = toneGains(delivered[output], sourceChannels);
      for (var speaker : LEVEL_TONES.keySet()) {
        assertToneGain(
            speaker + " in output channel " + output,
            gains.get(speaker),
            expected.get(output).getOrDefault(speaker, 0.0));
      }
    }
  }

  // Each source channel's tone in the output channel, over the same tone in the source channel.
  private static Map<String, Double> toneGains(double[] output, double[][] sourceChannels) {
    var sourceSpeakers = SpeakerLayout.named("5.1(side)").speakers();
    var gains = new HashMap<String, Double>();
    LEVEL_TONES.forEach(
        (speaker, frequency) ->
            gains.put(
                speaker,
                toneAmplitude(output, frequency)
                    / toneAmplitude(
                        sourceChannels[sourceSpeakers.indexOf(Speaker.valueOf(speaker))],
                        frequency)));
    return gains;
  }

  // A tone that the matrix leaves out of the channel must read at least 40 dB below its source.
  private static void assertToneGain(String tone, double gain, double expectedGain) {
    if (expectedGain == 0.0) {
      assertThat(gain).as(tone).isLessThan(0.01);
      return;
    }

    assertThat(decibels(gain))
        .as("%s, dB", tone)
        .isCloseTo(decibels(expectedGain), within(MIX_LEVEL_TOLERANCE_DB));
  }

  // ADR 0050's Lo/Ro matrix at the signalled levels; mono is 0.7071 × (left + right).
  private static List<Map<String, Double>> expectedLevelGains(
      SignalledLevels levels, String layout) {
    var left = Map.of("FL", 1.0, "FC", levels.centre(), "SL", levels.surround());
    var right = Map.of("FR", 1.0, "FC", levels.centre(), "SR", levels.surround());
    if ("stereo".equals(layout)) {
      return List.of(left, right);
    }

    var mono = new HashMap<String, Double>();
    left.forEach((speaker, gain) -> mono.merge(speaker, Math.sqrt(0.5) * gain, Double::sum));
    right.forEach((speaker, gain) -> mono.merge(speaker, Math.sqrt(0.5) * gain, Double::sum));
    return List.of(mono);
  }

  // The seekable source's video, and an AC-3 or E-AC-3 5.1(side) track of 18 s that holds a tone
  // of its own in each channel except the LFE. Its frames signal the levels up to the replacement
  // attempt's segment and other levels from there on, so an attempt that read the levels where it
  // seeks would mix differently from an attempt from the start.
  private static synchronized Path signalledLevelsSource(SignalledLevels levels) throws Exception {
    var name =
        String.format(
            Locale.ROOT, "%s-c%.3f-s%.3f", levels.codec(), levels.centre(), levels.surround());
    var source = seekableSources.resolve("matrix-levels-" + name + ".mkv");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var tones = new HashMap<String, String>();
    LEVEL_TONES.forEach(
        (speaker, frequency) -> tones.put(speaker, "0.1*sin(2*PI*" + frequency + "*t)"));
    var tonal =
        matrixSourceFile(
            matrixSource("level-tones", "5.1(side)")
                .channels(tones)
                .seconds(SEEKABLE_SOURCE_SECONDS)
                .build());
    var seek = String.valueOf(REPLACEMENT_START_SEQUENCE_NUMBER * MATRIX_SEGMENT_SECONDS);
    var head = seekableSources.resolve(name + "-head." + levels.codec());
    runFfmpeg(levelsEncode(List.of("-i", tonal.toString(), "-t", seek), levels), head);
    var tail = seekableSources.resolve(name + "-tail." + levels.codec());
    runFfmpeg(levelsEncode(List.of("-ss", seek, "-i", tonal.toString()), levels.others()), tail);
    runFfmpeg(
        List.of(
            "-i",
            tonal.toString(),
            "-i",
            "concat:" + head + "|" + tail,
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-c",
            "copy"),
        source);
    generatedSeekableSources.add(source);
    return source;
  }

  // The input's audio as a raw AC-3 or E-AC-3 stream whose frames signal the levels.
  private static List<String> levelsEncode(List<String> input, SignalledLevels levels) {
    var arguments = new ArrayList<>(input);
    arguments.addAll(List.of("-map", "0:a", "-c:a", levels.codec(), "-b:a", "640k"));
    arguments.addAll(levels.encoderOptions());
    arguments.addAll(List.of("-f", levels.codec()));
    return arguments;
  }

  private static MatrixSource.MatrixSourceBuilder everyChannel(
      String name, String layout, String tone) {
    var channels = new HashMap<String, String>();
    SpeakerLayout.named(layout).speakers().forEach(s -> channels.put(s.name(), tone));
    return matrixSource(name, layout).channels(channels);
  }

  private static synchronized Path matrixSourceFile(MatrixSource spec) throws Exception {
    var source = seekableSources.resolve("matrix-" + spec.name() + ".mkv");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var speakers = SpeakerLayout.named(spec.layout()).speakers();
    var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=24"));
    var joined = new StringBuilder();
    for (var channel = 0; channel < speakers.size(); channel++) {
      var expression = spec.channels().getOrDefault(speakers.get(channel).name(), "0");
      arguments.addAll(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "aevalsrc=exprs='" + expression + "':sample_rate=" + MATRIX_SAMPLE_RATE));
      joined.append("[").append(channel + 1).append(":a]");
    }

    // Without a map, join places each mono input, whose one channel is FC, by that name first.
    var map =
        IntStream.range(0, speakers.size())
            .mapToObj(channel -> channel + ".0-" + speakers.get(channel))
            .collect(Collectors.joining("|"));
    joined
        .append("join=inputs=")
        .append(speakers.size())
        .append(":channel_layout=")
        .append(spec.layout())
        .append(":map=")
        .append(map);
    arguments.addAll(
        List.of(
            "-filter_complex",
            joined + "[audio]",
            "-map",
            "0:v",
            "-map",
            "[audio]",
            "-t",
            String.valueOf(spec.seconds()),
            "-c:v",
            "libx264",
            "-g",
            "48",
            "-c:a",
            "flac",
            "-sample_fmt",
            spec.bitDepth() == 16 ? "s16" : "s32"));
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  private static VariantJob.Builder downmixJob(Path source, Downmix downmix) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    var audio =
        job.getDecisionBuilder()
            .getAudioBuilder()
            .setCodec(downmix.codec())
            .setChannels(SpeakerLayout.named(downmix.layout()).channelCount())
            .setChannelLayout(downmix.contractLayout())
            .setBitrateBitsPerSecond(192_000);
    downmix.bitDepth().ifPresent(audio::setOutputBitDepth);
    job.getExecutionBuilder().setMediaSegmentCount(1);
    return job;
  }

  // Every upload of the job, as one file.
  private Path deliveredMedia(VariantJob.Builder job, String name) throws Exception {
    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());
    var execution = job.getExecution();
    assertThat(uploads.names())
        .containsExactlyElementsOf(
            Stream.concat(
                    Stream.of("init.mp4"),
                    IntStream.range(
                            execution.getStartSequenceNumber(), execution.getMediaSegmentCount())
                        .mapToObj(number -> "segment" + number + ".m4s"))
                .toList());
    var delivered = root.resolve(name + "-" + job.getDecision().getAudio().getCodec() + ".mp4");
    Files.write(delivered, uploads.contentOf(uploads.names()));
    return delivered;
  }

  private double[][] decodedDownmix(Path source, Downmix downmix) throws Exception {
    var delivered = deliveredMedia(downmixJob(source, downmix), "downmix");
    return decodedFloatChannels(
        delivered, SpeakerLayout.named(downmix.layout()).channelCount(), List.of());
  }

  // Each channel of the file's first audio stream in 64-bit floating point, which keeps a decoded
  // sample above full scale.
  private double[][] decodedFloatChannels(Path file, int channels, List<String> decoderOptions)
      throws Exception {
    var arguments = new ArrayList<>(decoderOptions);
    arguments.addAll(List.of("-i", file.toString(), "-map", "0:a:0"));
    return decodedFloat(arguments, channels, file.getFileName() + ".f64");
  }

  // The decoded samples from media time zero on: the worker writes a lossy encoder's priming
  // before time zero, which -copyts keeps there for atrim to remove.
  private double[][] decodedFromMediaTimeZero(Path file, int channels) throws Exception {
    return decodedFloat(
        List.of("-copyts", "-i", file.toString(), "-map", "0:a:0", "-af", "atrim=start=0"),
        channels,
        file.getFileName() + ".from-zero.f64");
  }

  private double[][] decodedFloat(List<String> arguments, int channels, String name)
      throws Exception {
    var pcm = root.resolve(name);
    var command = new ArrayList<>(arguments);
    command.addAll(List.of("-c:a", "pcm_f64le", "-f", "f64le"));
    runFfmpeg(command, pcm);
    var samples =
        ByteBuffer.wrap(Files.readAllBytes(pcm)).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer();
    var frames = samples.remaining() / channels;
    var decoded = new double[channels][frames];
    for (var frame = 0; frame < frames; frame++) {
      for (var channel = 0; channel < channels; channel++) {
        decoded[channel][frame] = samples.get();
      }
    }

    return decoded;
  }

  // The tone's peak amplitude over the read window, from its in-phase and quadrature sums.
  private static double toneAmplitude(double[] samples, int frequency) {
    var fit = ToneFit.of(samples, frequency);
    return Math.hypot(fit.cosine(), fit.sine());
  }

  // The RMS of the read window once the fitted tone is removed, over the tone's RMS.
  private static double residualBesideTone(double[] samples, int frequency) {
    var fit = ToneFit.of(samples, frequency);
    var residual = 0.0;
    for (var n = MATRIX_READ_FROM; n < MATRIX_READ_FROM + MATRIX_READ_LENGTH; n++) {
      var phase = 2 * Math.PI * frequency * n / MATRIX_SAMPLE_RATE;
      var difference = samples[n] - fit.cosine() * Math.cos(phase) - fit.sine() * Math.sin(phase);
      residual += difference * difference;
    }

    var toneRms = Math.hypot(fit.cosine(), fit.sine()) * Math.sqrt(0.5);
    return Math.sqrt(residual / MATRIX_READ_LENGTH) / toneRms;
  }

  private record ToneFit(double cosine, double sine) {

    static ToneFit of(double[] samples, int frequency) {
      assertThat(samples).hasSizeGreaterThanOrEqualTo(MATRIX_READ_FROM + MATRIX_READ_LENGTH);
      var cosine = 0.0;
      var sine = 0.0;
      for (var n = MATRIX_READ_FROM; n < MATRIX_READ_FROM + MATRIX_READ_LENGTH; n++) {
        var phase = 2 * Math.PI * frequency * n / MATRIX_SAMPLE_RATE;
        cosine += samples[n] * Math.cos(phase);
        sine += samples[n] * Math.sin(phase);
      }

      return new ToneFit(2 * cosine / MATRIX_READ_LENGTH, 2 * sine / MATRIX_READ_LENGTH);
    }
  }

  private static double samplePeak(double[] samples) {
    return Arrays.stream(samples).map(Math::abs).max().orElseThrow();
  }

  private static int peakPosition(double[] samples, int from, int to) {
    return IntStream.range(from, to)
        .reduce((a, b) -> Math.abs(samples[b]) > Math.abs(samples[a]) ? b : a)
        .orElseThrow();
  }

  private static double decibels(double linear) {
    return 20 * Math.log10(linear);
  }

  @Test
  @DisplayName(
      "Should dither the summed surrounds and keep every other channel's samples when FLAC writes"
          + " 24-bit 7.1 as 5.1")
  void shouldDitherTheSummedSurroundsAndKeepEveryOtherChannelsSamplesWhenFlacWrites24Bit71As51()
      throws Exception {
    var source = surroundsAtOneStepSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("flac")
        .setChannels(6)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE);
    job.getExecutionBuilder().setMediaSegmentCount(1);

    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());

    var delivered = root.resolve("downmix-24-bit-7.1-to-5.1.mp4");
    Files.write(delivered, uploads.contentOf(uploadNames(1)));
    var sourceChannels = decodedChannels(source, 8);
    var deliveredChannels = decodedChannels(delivered, 6);
    for (var channel = 0; channel < 4; channel++) {
      assertThat(deliveredChannels[channel])
          .as("unsummed channel %s", SpeakerLayout.named("5.1").speakers().get(channel))
          .isEqualTo(sourceChannels[channel]);
    }

    // Each surround sums a back and a side channel that hold one 24-bit step: 0.7071 × 2 = 1.414
    // steps, which truncation writes as 1 in every sample and TPDF dither spreads around it.
    var settled = 4_800;
    for (var channel = 4; channel < 6; channel++) {
      var steps =
          Arrays.stream(
                  deliveredChannels[channel], settled, deliveredChannels[channel].length - settled)
              .map(sample -> sample >> 8)
              .toArray();
      assertThat(Arrays.stream(steps).distinct().count()).as("distinct steps").isGreaterThan(2);
      assertThat(Arrays.stream(steps).average().orElseThrow())
          .as("mean step")
          .isCloseTo(Math.sqrt(2) - 0.5, within(0.05));
    }
  }

  // The seekable source's video, and 24-bit FLAC 7.1 whose front channels hold pink noise and
  // whose back and side channels hold a constant of one 24-bit step.
  private static synchronized Path surroundsAtOneStepSource() throws Exception {
    var source = seekableSources.resolve("lossless-7.1-surrounds-at-one-step.mkv");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=24"));
    var joined = new StringBuilder();
    for (var channel = 0; channel < 8; channel++) {
      var input =
          channel < 4
              ? "anoisesrc=color=pink:sample_rate=48000:amplitude=0.5:seed=" + (channel + 11)
              : "aevalsrc=exprs=1/8388608:sample_rate=48000";
      arguments.addAll(List.of("-f", "lavfi", "-i", input));
      joined.append("[").append(channel + 1).append(":a]");
    }

    joined.append("join=inputs=8:channel_layout=7.1");
    arguments.addAll(
        List.of(
            "-filter_complex",
            joined + "[audio]",
            "-map",
            "0:v",
            "-map",
            "[audio]",
            "-t",
            "6",
            "-c:v",
            "libx264",
            "-g",
            "48",
            "-c:a",
            "flac",
            "-sample_fmt",
            "s32"));
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  static Stream<LosslessLayoutChange> losslessLayoutChanges() {
    return Stream.of(
        LosslessLayoutChange.builder()
            .sourceLayout("6.1")
            .codec("alac")
            .outputLayout("6.1(back)")
            .contractLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE_BACK)
            .sources(
                Map.of(
                    "FL", "FL", "FR", "FR", "FC", "FC", "LFE", "LFE", "BL", "SL", "BR", "SR", "BC",
                    "BC"))
            .build(),
        LosslessLayoutChange.builder()
            .sourceLayout("5.1")
            .codec("flac")
            .outputLayout("5.1(side)")
            .contractLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE_SIDE)
            .sources(
                Map.of("FL", "FL", "FR", "FR", "FC", "FC", "LFE", "LFE", "SL", "BL", "SR", "BR"))
            .build(),
        LosslessLayoutChange.builder()
            .sourceLayout("4.0")
            .codec("flac")
            .outputLayout("6.1")
            .contractLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE)
            .sources(Map.of("FL", "FL", "FR", "FR", "FC", "FC", "BC", "BC"))
            .build(),
        LosslessLayoutChange.builder()
            .sourceLayout("quad")
            .codec("alac")
            .outputLayout("5.0")
            .contractLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO)
            .sources(Map.of("FL", "FL", "FR", "FR", "BL", "BL", "BR", "BR"))
            .build());
  }

  /**
   * A lossless encode from a source layout to an output layout, and the source channel that each
   * output channel holds; an output channel that the map leaves out is padding.
   */
  @Builder
  record LosslessLayoutChange(
      String sourceLayout,
      String codec,
      String outputLayout,
      AudioChannelLayout contractLayout,
      Map<String, String> sources) {
    @Override
    public String toString() {
      return sourceLayout + " to " + codec + " " + outputLayout;
    }
  }

  // Returns a source that holds the seekable source's video and a 24-bit FLAC track in the layout.
  // Each channel holds white noise of its own seed, so a moved channel cannot match its place.
  // White noise at full scale peaks above every limiter's ceiling, so a limiter on a lossless
  // encode of this source would change the decoded samples.
  private static Path losslessLayoutSource(String layout) throws Exception {
    return noiseSource(layout, "white", "1.0");
  }

  private static Path losslessSource(String layout, int sampleRate) throws Exception {
    return noiseSource(layout, "pink", "0.5", sampleRate);
  }

  private static Path noiseSource(String layout, String color, String amplitude) throws Exception {
    return noiseSource(layout, color, amplitude, 48_000);
  }

  private static synchronized Path noiseSource(
      String layout, String color, String amplitude, int sampleRate) throws Exception {
    var source =
        seekableSources.resolve(
            "lossless-"
                + layout.replaceAll("[()]", "_")
                + "-"
                + color
                + amplitude
                + "-"
                + sampleRate
                + ".mkv");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var channels = SpeakerLayout.named(layout).channelCount();
    var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=24"));
    var joined = new StringBuilder();
    for (var channel = 0; channel < channels; channel++) {
      arguments.addAll(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "anoisesrc=color="
                  + color
                  + ":sample_rate="
                  + sampleRate
                  + ":amplitude="
                  + amplitude
                  + ":seed="
                  + (channel + 11)));
      joined.append("[").append(channel + 1).append(":a]");
    }

    joined.append("join=inputs=").append(channels).append(":channel_layout=").append(layout);
    arguments.addAll(
        List.of(
            "-filter_complex",
            joined + "[audio]",
            "-map",
            "0:v",
            "-map",
            "[audio]",
            "-t",
            "6",
            "-c:v",
            "libx264",
            "-g",
            "48",
            "-c:a",
            "flac",
            "-sample_fmt",
            "s32"));
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  // Each channel of the file's first audio stream, decoded to 32-bit samples in FFmpeg's order.
  private int[][] decodedChannels(Path file, int channels, String... decoderOptions)
      throws Exception {
    var pcm = root.resolve(file.getFileName() + ".s32");
    var arguments = new ArrayList<>(List.of(decoderOptions));
    arguments.addAll(List.of("-i", file.toString(), "-map", "0:a:0", "-f", "s32le"));
    runFfmpeg(arguments, pcm);
    var samples = ByteBuffer.wrap(Files.readAllBytes(pcm)).order(ByteOrder.LITTLE_ENDIAN);
    var frames = samples.remaining() / Integer.BYTES / channels;
    var decoded = new int[channels][frames];
    for (var frame = 0; frame < frames; frame++) {
      for (var channel = 0; channel < channels; channel++) {
        decoded[channel][frame] = samples.getInt();
      }
    }

    return decoded;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("layoutToneEncodes")
  @DisplayName(
      "Should place each source tone in each output channel at ADR 0050's gain and in the source's"
          + " phase when an encode keeps, steps or folds the source's layout as the job names")
  void shouldPlaceEachSourceToneAtAdr0050sGainWhenAnEncodeKeepsStepsOrFoldsTheLayout(
      ToneEncode encode) throws Exception {
    var delivered = deliveredToneEncode(encode);

    assertTonesLandAtTheirGains(encode, delivered);
  }

  // Each 3- and 4-channel layout kept or stepped to stereo, 7.0 folded to 5.0, and 6.1 to 5.1.
  static Stream<ToneEncode> layoutToneEncodes() {
    return Stream.of(
            keptThreeAndFourChannelLayouts(),
            threeAndFourChannelStereoSteps(),
            sevenPointZeroFolds(),
            sixPointOneEncodes())
        .flatMap(encodes -> encodes);
  }

  static Stream<ToneEncode> keptThreeAndFourChannelLayouts() {
    var aac = Stream.of("3.0", "4.0").map(layout -> keptLayout(layout, "aac").build());
    var dolbyDigital =
        Stream.of("ac3", "eac3")
            .flatMap(
                codec ->
                    Stream.concat(
                        Stream.of("2.1", "3.0", "4.0")
                            .map(layout -> keptLayout(layout, codec).build()),
                        Arrays.stream(ToneSet.values())
                            .flatMap(
                                tones ->
                                    Stream.of(
                                        quadAsQuadSide(codec).tones(tones).build(),
                                        keptLayout("quad(side)", codec).tones(tones).build()))));
    return Stream.concat(aac, dolbyDigital);
  }

  // Of these layouts, AAC carries only 3.0 and 4.0, and AC-3 and E-AC-3 carry all but 3.0(back)
  // and 3.1 (ADR 0050), so the job names stereo for the rest.
  static Stream<ToneEncode> threeAndFourChannelStereoSteps() {
    var aac =
        Stream.of("2.1", "3.0(back)", "3.1").map(layout -> steppedToStereo(layout, "aac").build());
    var aacQuads =
        Arrays.stream(ToneSet.values())
            .flatMap(
                tones ->
                    Stream.of("quad", "quad(side)")
                        .map(layout -> steppedToStereo(layout, "aac").tones(tones).build()));
    var dolbyDigital =
        Stream.of("ac3", "eac3")
            .flatMap(
                codec ->
                    Stream.of("3.0(back)", "3.1")
                        .map(layout -> steppedToStereo(layout, codec).build()));
    return Stream.of(aac, aacQuads, dolbyDigital).flatMap(encodes -> encodes);
  }

  static Stream<ToneEncode> sevenPointZeroFolds() {
    return Stream.of(
        sevenPointZeroFold("aac", "5.0"),
        sevenPointZeroFold("ac3", "5.0(side)"),
        sevenPointZeroFold("eac3", "5.0(side)"),
        sevenPointZeroFold("opus", "5.0"));
  }

  @Test
  @DisplayName(
      "Should keep each 7.0 tone in its own channel and decode the added low-frequency channel as"
          + " silence when Opus pads 7.0 to 7.1")
  void shouldKeepEach70ToneInItsOwnChannelAndDecodeSilentLfeWhenOpusPads70To71() throws Exception {
    var encode =
        ToneEncode.builder()
            .sourceLayout("7.0")
            .tones(ToneSet.OWN_TONE_IN_EACH_CHANNEL)
            .codec("opus")
            .outputLayout("7.1")
            .decodedLayout("7.1")
            .routes(keptRoutes("7.0"))
            .build();

    var delivered = deliveredToneEncode(encode);

    assertTonesLandAtTheirGains(encode, delivered);
    assertThat(decodedChannelFromZero(delivered, "LFE"))
        .as("the added low-frequency channel")
        .containsOnly(0);
  }

  // 5.1(side) carries its surround pair in the side channels, and AAC's 5.1 carries its surround
  // pair in the back channels.
  @Test
  @DisplayName(
      "Should move the side pair to the back pair and keep every other tone in its channel when an"
          + " AAC rendition renames 5.1(side) to 5.1")
  void shouldMoveTheSidePairToTheBackPairWhenAnAacRenditionRenames51SideTo51() throws Exception {
    var encode =
        ToneEncode.builder()
            .sourceLayout("5.1(side)")
            .tones(ToneSet.OWN_TONE_IN_EACH_CHANNEL)
            .codec("aac")
            .outputLayout("5.1")
            .decodedLayout("5.1")
            .routes(
                List.of(
                    route("FL", "FL", 1.0),
                    route("FR", "FR", 1.0),
                    route("FC", "FC", 1.0),
                    route("LFE", "LFE", 1.0),
                    route("SL", "BL", 1.0),
                    route("SR", "BR", 1.0)))
            .build();

    var delivered = deliveredToneRendition(encode);

    assertTonesLandAtTheirGains(encode, delivered);
  }

  // RFC 7845's channel mapping family 1 orders 5 to 8 channels as Vorbis does, and FFmpeg's
  // decoder reads that order back into FFmpeg's layout of the same name.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"5.0", "5.1", "6.1", "7.1"})
  @DisplayName(
      "Should write channel mapping family 1 and keep each tone in its own channel when an Opus"
          + " rendition keeps a layout of 5 to 8 channels")
  void shouldWriteChannelMappingFamily1AndKeepEachToneInItsChannelWhenAnOpusRenditionKeepsALayout(
      String layout) throws Exception {
    var encode = keptLayout(layout, "opus").tones(ToneSet.OWN_TONE_IN_EACH_CHANNEL).build();

    var delivered = deliveredToneRendition(encode);

    assertThat(opusChannelMappingFamilyOf(Files.readAllBytes(delivered))).isEqualTo(1);
    assertTonesLandAtTheirGains(encode, delivered);
  }

  // Returns the ChannelMappingFamily field of the Opus sample entry's dOps box. The field follows
  // the box's type and the Version, OutputChannelCount, PreSkip, InputSampleRate and OutputGain
  // fields.
  private static int opusChannelMappingFamilyOf(byte[] media) {
    var type = indexOf(media, "dOps".getBytes(StandardCharsets.US_ASCII));
    assertThat(type).as("the position of the dOps box's type").isNotNegative();
    return Byte.toUnsignedInt(media[type + BOX_TYPE_BYTES + DOPS_FIELDS_BEFORE_MAPPING_FAMILY]);
  }

  static Stream<ToneEncode> sixPointOneEncodes() {
    return Stream.of(
        sixPointOneTo51("ac3", "5.1(side)"),
        sixPointOneTo51("eac3", "5.1(side)"),
        sixPointOneTo51("aac", "5.1"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("aacToneEncodes")
  @DisplayName(
      "Should write the AAC channel configuration of the channel count, never 0, when AAC encodes"
          + " a named layout")
  void shouldWriteTheAacChannelConfigurationOfTheChannelCountWhenAacEncodesANamedLayout(
      ToneEncode encode) throws Exception {
    var delivered = deliveredToneEncode(encode);

    assertThat(aacChannelConfiguration(delivered))
        .isEqualTo(LAYOUT_CHANNELS.get(encode.outputLayout()).size());
  }

  static Stream<ToneEncode> aacToneEncodes() {
    return layoutToneEncodes().filter(encode -> "aac".equals(encode.codec()));
  }

  private static final int BOX_TYPE_BYTES = 4;
  private static final int DOPS_FIELDS_BEFORE_MAPPING_FAMILY = 10;
  // ADR 0050's −3 dB, at which a downmix mixes one channel into another.
  private static final double MINUS_3_DB = Math.sqrt(0.5);
  // Every tone peaks at −20 dBFS, so that no sum of the matrix reaches the lossy limiter's −3 dBFS.
  private static final double TONE_AMPLITUDE = 0.1;
  // A tone that a channel does not hold reads at least 40 dB below the source's tones.
  private static final double ABSENT_TONE_AMPLITUDE = TONE_AMPLITUDE / 100;
  private static final double WITHIN_1_DB = Math.pow(10, 1.0 / 20);
  // A tone keeps the source's phase, so a tone that arrives in quadrature, or from the other side
  // of an opposite-phase pair, fails.
  private static final double MOST_DEGREES_FROM_THE_SOURCES_PHASE = 10;
  private static final int TONE_SAMPLE_RATE = 48_000;
  // Each tone is read over whole seconds after each codec's start-up, so that the tones, all at
  // whole hertz, do not read into each other.
  private static final int TONE_READ_FROM_SECOND = 1;
  private static final int TONE_READ_SECONDS = 4;

  private static final Map<String, AudioChannelLayout> CONTRACT_LAYOUTS =
      Map.ofEntries(
          Map.entry("stereo", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO),
          Map.entry("2.1", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_TWO_POINT_ONE),
          Map.entry("3.0", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO),
          Map.entry("4.0", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FOUR_POINT_ZERO),
          Map.entry("quad", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD),
          Map.entry("quad(side)", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD_SIDE),
          Map.entry("5.0", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO),
          Map.entry("5.0(side)", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO_SIDE),
          Map.entry("5.1", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE),
          Map.entry("5.1(side)", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE_SIDE),
          Map.entry("6.1", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE),
          Map.entry("6.1(back)", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE_BACK),
          Map.entry("7.1", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE),
          Map.entry("7.1(wide)", AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE_WIDE));

  // The channels of each layout that these tests name, by the names that `ffmpeg -layouts` lists.
  // The tests address every channel by its name, through join and pan, so this order does not
  // matter and the worker's own channel order cannot hide a moved channel.
  private static final Map<String, List<String>> LAYOUT_CHANNELS =
      Map.ofEntries(
          Map.entry("stereo", List.of("FL", "FR")),
          Map.entry("2.1", List.of("FL", "FR", "LFE")),
          Map.entry("3.0", List.of("FL", "FR", "FC")),
          Map.entry("3.0(back)", List.of("FL", "FR", "BC")),
          Map.entry("3.1", List.of("FL", "FR", "FC", "LFE")),
          Map.entry("4.0", List.of("FL", "FR", "FC", "BC")),
          Map.entry("quad", List.of("FL", "FR", "BL", "BR")),
          Map.entry("quad(side)", List.of("FL", "FR", "SL", "SR")),
          Map.entry("5.0", List.of("FL", "FR", "FC", "BL", "BR")),
          Map.entry("5.0(side)", List.of("FL", "FR", "FC", "SL", "SR")),
          Map.entry("5.1", List.of("FL", "FR", "FC", "LFE", "BL", "BR")),
          Map.entry("5.1(side)", List.of("FL", "FR", "FC", "LFE", "SL", "SR")),
          Map.entry("6.1", List.of("FL", "FR", "FC", "LFE", "BC", "SL", "SR")),
          Map.entry("7.0", List.of("FL", "FR", "FC", "BL", "BR", "SL", "SR")),
          Map.entry("7.1", List.of("FL", "FR", "FC", "LFE", "BL", "BR", "SL", "SR")));

  // ADR 0050's stereo matrix of each 3- and 4-channel layout that some codec does not carry: the
  // centre, a surround and, without surrounds, the low-frequency channel each mix into their side
  // or both sides at −3 dB. A back centre mixes into each side's surround at −3 dB, so it reaches
  // each side at −6 dB.
  private static final Map<String, List<Route>> STEREO_ROUTES =
      Map.of(
          "2.1",
          withFronts(route("LFE", "FL", MINUS_3_DB), route("LFE", "FR", MINUS_3_DB)),
          "3.0(back)",
          withFronts(
              route("BC", "FL", MINUS_3_DB * MINUS_3_DB),
              route("BC", "FR", MINUS_3_DB * MINUS_3_DB)),
          "3.1",
          withFronts(
              route("FC", "FL", MINUS_3_DB),
              route("FC", "FR", MINUS_3_DB),
              route("LFE", "FL", MINUS_3_DB),
              route("LFE", "FR", MINUS_3_DB)),
          "quad",
          withFronts(route("BL", "FL", MINUS_3_DB), route("BR", "FR", MINUS_3_DB)),
          "quad(side)",
          withFronts(route("SL", "FL", MINUS_3_DB), route("SR", "FR", MINUS_3_DB)));

  /** A source channel's sine tone at whole hertz; a negative amplitude is the opposite phase. */
  private record Tone(int frequency, double amplitude) {

    private static Tone of(int frequency) {
      return new Tone(frequency, TONE_AMPLITUDE);
    }

    private static Tone inOppositePhase(int frequency) {
      return new Tone(frequency, -TONE_AMPLITUDE);
    }
  }

  /**
   * The tone of each source channel, by the name that FFmpeg gives the channel. Every tone lies
   * below 120 Hz, inside the low-frequency channel's band, so that a tone mixed into that channel
   * reads there too.
   */
  private enum ToneSet {
    // The rear pair shares one tone in opposite phase, so a fold of the pair into one channel
    // cancels it, and a swap of its sides reads negative. A matrix that mixes the pair's
    // difference into each side reads the same as one that keeps each rear channel on its side,
    // so the cases that move a rear pair also run with the next set.
    REAR_PAIR_IN_OPPOSITE_PHASE(
        Map.of(
            "FL", Tone.of(60),
            "FR", Tone.of(70),
            "FC", Tone.of(80),
            "LFE", Tone.of(50),
            "BC", Tone.of(90),
            "BL", Tone.of(100),
            "BR", Tone.inOppositePhase(100),
            "SL", Tone.of(100),
            "SR", Tone.inOppositePhase(100))),
    OWN_TONE_IN_EACH_CHANNEL(
        Map.of(
            "FL", Tone.of(60),
            "FR", Tone.of(70),
            "FC", Tone.of(80),
            "LFE", Tone.of(50),
            "BC", Tone.of(90),
            "BL", Tone.of(100),
            "BR", Tone.of(105),
            "SL", Tone.of(110),
            "SR", Tone.of(115)));

    private final Map<String, Tone> tones;

    ToneSet(Map<String, Tone> tones) {
      this.tones = tones;
    }
  }

  /** A source channel that reaches an output channel at a gain. */
  private record Route(String from, String to, double gain) {}

  /**
   * An encode of a toned source in the layout that the job names, the layout that FFmpeg decodes
   * the output as, and every gain at which a source channel reaches an output channel.
   */
  @Builder
  record ToneEncode(
      String sourceLayout,
      ToneSet tones,
      String codec,
      String outputLayout,
      String decodedLayout,
      List<Route> routes) {
    @Override
    public String toString() {
      return sourceLayout + " to " + codec + " " + outputLayout + ", " + tones;
    }
  }

  private static Route route(String from, String to, double gain) {
    return new Route(from, to, gain);
  }

  private static List<Route> withFronts(Route... routes) {
    return Stream.concat(
            Stream.of(route("FL", "FL", 1.0), route("FR", "FR", 1.0)), Stream.of(routes))
        .toList();
  }

  private static List<Route> keptRoutes(String layout) {
    return LAYOUT_CHANNELS.get(layout).stream()
        .map(channel -> route(channel, channel, 1.0))
        .toList();
  }

  private static ToneEncode.ToneEncodeBuilder keptLayout(String layout, String codec) {
    return ToneEncode.builder()
        .sourceLayout(layout)
        .tones(ToneSet.REAR_PAIR_IN_OPPOSITE_PHASE)
        .codec(codec)
        .outputLayout(layout)
        .decodedLayout(layout)
        .routes(keptRoutes(layout));
  }

  // A/52 has one 2/2 mode, which FFmpeg's decoder reports as quad(side).
  private static ToneEncode.ToneEncodeBuilder quadAsQuadSide(String codec) {
    return keptLayout("quad", codec)
        .decodedLayout("quad(side)")
        .routes(
            List.of(
                route("FL", "FL", 1.0),
                route("FR", "FR", 1.0),
                route("BL", "SL", 1.0),
                route("BR", "SR", 1.0)));
  }

  private static ToneEncode.ToneEncodeBuilder steppedToStereo(String layout, String codec) {
    return ToneEncode.builder()
        .sourceLayout(layout)
        .tones(ToneSet.REAR_PAIR_IN_OPPOSITE_PHASE)
        .codec(codec)
        .outputLayout("stereo")
        .decodedLayout("stereo")
        .routes(STEREO_ROUTES.get(layout));
  }

  // 7.0 is FL FR FC BL BR SL SR: the back and side channel of each side mix into its surround.
  private static ToneEncode sevenPointZeroFold(String codec, String layout) {
    var leftSurround = surroundOf(layout, "L");
    var rightSurround = surroundOf(layout, "R");
    return ToneEncode.builder()
        .sourceLayout("7.0")
        .tones(ToneSet.OWN_TONE_IN_EACH_CHANNEL)
        .codec(codec)
        .outputLayout(layout)
        .decodedLayout(layout)
        .routes(
            List.of(
                route("FL", "FL", 1.0),
                route("FR", "FR", 1.0),
                route("FC", "FC", 1.0),
                route("BL", leftSurround, MINUS_3_DB),
                route("SL", leftSurround, MINUS_3_DB),
                route("BR", rightSurround, MINUS_3_DB),
                route("SR", rightSurround, MINUS_3_DB)))
        .build();
  }

  // 6.1 is FL FR FC LFE BC SL SR: each side channel keeps its level in the surround of its side,
  // and the back centre mixes into both surrounds.
  private static ToneEncode sixPointOneTo51(String codec, String layout) {
    var leftSurround = surroundOf(layout, "L");
    var rightSurround = surroundOf(layout, "R");
    return ToneEncode.builder()
        .sourceLayout("6.1")
        .tones(ToneSet.OWN_TONE_IN_EACH_CHANNEL)
        .codec(codec)
        .outputLayout(layout)
        .decodedLayout(layout)
        .routes(
            List.of(
                route("FL", "FL", 1.0),
                route("FR", "FR", 1.0),
                route("FC", "FC", 1.0),
                route("LFE", "LFE", 1.0),
                route("SL", leftSurround, 1.0),
                route("SR", rightSurround, 1.0),
                route("BC", leftSurround, MINUS_3_DB),
                route("BC", rightSurround, MINUS_3_DB)))
        .build();
  }

  // The surround of the side, L or R, that the 5-channel or 6-channel layout names: its side
  // channel in AC-3's and E-AC-3's layouts, and its back channel in AAC's and Opus's.
  private static String surroundOf(String layout, String side) {
    var sideSurround = "S" + side;
    if (LAYOUT_CHANNELS.get(layout).contains(sideSurround)) {
      return sideSurround;
    }

    return "B" + side;
  }

  // The job encodes the toned source's audio in the named layout as the default track's
  // rendition; the delivered file is the rendition's initialization segment and one media segment.
  private Path deliveredToneRendition(ToneEncode encode) throws Exception {
    var source = tonedSource(encode.sourceLayout(), encode.tones());
    var job = seekableRenditionJob(source, soleRendition(toneEncodeDecision(encode)));

    var uploads = execute(engine(realCapabilities()), seekableSources, job);

    return renditionFile(uploads, 1);
  }

  // The job encodes the toned source's audio in the named layout and copies its video; the
  // delivered file is the job's initialization segment and its one media segment.
  private Path deliveredToneEncode(ToneEncode encode) throws Exception {
    var source = tonedSource(encode.sourceLayout(), encode.tones());
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder().setAudio(toneEncodeDecision(encode));
    job.getExecutionBuilder().setMediaSegmentCount(1);

    var uploads = execute(engine(realCapabilities()), seekableSources, job.build());

    var delivered = root.resolve(("tones-" + encode).replaceAll("[ ()]", "_") + ".mp4");
    Files.write(delivered, uploads.contentOf(uploadNames(1)));
    return delivered;
  }

  private static AudioDecision.Builder toneEncodeDecision(ToneEncode encode) {
    return encodedTo(encode.codec())
        .setChannels(LAYOUT_CHANNELS.get(encode.outputLayout()).size())
        .setBitrateBitsPerSecond(384_000)
        .setChannelLayout(CONTRACT_LAYOUTS.get(encode.outputLayout()));
  }

  // The file decodes in the expected layout, and each source tone reads in each output channel at
  // the sum of its routes' gains within 1 dB, in the source's phase, or not at all.
  private void assertTonesLandAtTheirGains(ToneEncode encode, Path delivered) throws Exception {
    // ffprobe's CSV ends an AC-3 or E-AC-3 stream's fields with an empty one.
    assertThat(
            ffprobe(
                    List.of("-select_streams", "a:0", "-show_entries", "stream=channel_layout"),
                    delivered)
                .split(",")[0])
        .as("decoded layout")
        .isEqualTo(encode.decodedLayout());
    var tones = encode.tones().tones;
    var frequencies =
        LAYOUT_CHANNELS.get(encode.sourceLayout()).stream()
            .map(channel -> tones.get(channel).frequency())
            .distinct()
            .toList();
    for (var speaker : LAYOUT_CHANNELS.get(encode.decodedLayout())) {
      var samples = decodedChannelFromZero(delivered, speaker);
      for (var frequency : frequencies) {
        var routes =
            encode.routes().stream()
                .filter(route -> route.to().equals(speaker))
                .filter(route -> tones.get(route.from()).frequency() == frequency)
                .toList();
        var read = ToneReading.of(samples, frequency);
        var description = String.format(Locale.ROOT, "%d Hz in %s", frequency, speaker);
        if (routes.isEmpty()) {
          assertThat(read.amplitude()).as(description).isLessThan(ABSENT_TONE_AMPLITUDE);
          continue;
        }

        var expected =
            routes.stream()
                .mapToDouble(route -> route.gain() * tones.get(route.from()).amplitude())
                .sum();
        assertThat(read.amplitude() / Math.abs(expected))
            .as("%s, read %.5f against %.5f", description, read.amplitude(), Math.abs(expected))
            .isBetween(1 / WITHIN_1_DB, WITHIN_1_DB);
        assertThat(read.phaseDegreesAgainst(Math.signum(expected)))
            .as("%s, degrees from the source's phase", description)
            .isLessThan(MOST_DEGREES_FROM_THE_SOURCES_PHASE);
      }
    }
  }

  // The file's channel of FFmpeg's name, decoded to 32-bit samples from media time zero. The
  // encoder's priming samples, which the worker writes before zero, are left out, so that the
  // decoded samples line up with the source's. Without -copyts, FFmpeg would move the file's first
  // sample to zero.
  private int[] decodedChannelFromZero(Path file, String channel) throws Exception {
    var pcm = root.resolve(file.getFileName() + "." + channel + ".s32");
    runFfmpeg(
        List.of(
            "-copyts",
            "-i",
            file.toString(),
            "-map",
            "0:a:0",
            "-af",
            "atrim=start=0,pan=mono|c0=" + channel,
            "-f",
            "s32le"),
        pcm);
    var samples =
        ByteBuffer.wrap(Files.readAllBytes(pcm)).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
    var decoded = new int[samples.remaining()];
    samples.get(decoded);
    return decoded;
  }

  /**
   * A tone's sine and cosine components in a decoded channel, against the source's tones, which are
   * sines from media time zero.
   */
  private record ToneReading(double sine, double cosine) {

    // Both components over whole seconds, so that the other tones, all at whole hertz, read zero.
    private static ToneReading of(int[] channel, int frequency) {
      var from = TONE_READ_FROM_SECOND * TONE_SAMPLE_RATE;
      var frames = TONE_READ_SECONDS * TONE_SAMPLE_RATE;
      var sine = 0.0;
      var cosine = 0.0;
      for (var frame = from; frame < from + frames; frame++) {
        var angle = 2 * Math.PI * frequency * frame / TONE_SAMPLE_RATE;
        var sample = channel[frame] / FULL_SCALE;
        sine += sample * Math.sin(angle);
        cosine += sample * Math.cos(angle);
      }

      return new ToneReading(2 * sine / frames, 2 * cosine / frames);
    }

    private double amplitude() {
      return Math.hypot(sine, cosine);
    }

    // How far the tone's phase lies from the source's tone, or from its opposite when the polarity
    // is negative: 0 to 180 degrees.
    private double phaseDegreesAgainst(double polarity) {
      return Math.abs(Math.toDegrees(Math.atan2(polarity * cosine, polarity * sine)));
    }
  }

  // The channel configuration of the file's AAC, from the ADTS header that FFmpeg writes for it
  // (ISO/IEC 14496-3, 1.A.2.2.1): 0 means that a program config element names the channels.
  private int aacChannelConfiguration(Path delivered) throws Exception {
    var adts = root.resolve(delivered.getFileName() + ".aac");
    runFfmpeg(
        List.of("-i", delivered.toString(), "-map", "0:a:0", "-c:a", "copy", "-f", "adts"), adts);
    var header = Files.readAllBytes(adts);
    return ((header[2] & 0x01) << 2) | ((header[3] & 0xC0) >> 6);
  }

  // The seekable source's video, and 6 s of 24-bit FLAC in the layout, each channel holding its
  // tone of the set.
  private static synchronized Path tonedSource(String layout, ToneSet tones) throws Exception {
    var name = "tones-" + layout + "-" + tones.name().toLowerCase(Locale.ROOT);
    var source = seekableSources.resolve(name.replaceAll("[()]", "_") + ".mkv");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    // Each channel's tone joins the layout at the channel's name, not at a position.
    var channels = LAYOUT_CHANNELS.get(layout);
    var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=24"));
    var map = new ArrayList<String>();
    for (var input = 0; input < channels.size(); input++) {
      var tone = tones.tones.get(channels.get(input));
      arguments.addAll(
          List.of(
              "-f",
              "lavfi",
              "-i",
              String.format(
                  Locale.ROOT,
                  "aevalsrc=exprs=%s*sin(2*PI*%d*t):sample_rate=%d",
                  tone.amplitude(),
                  tone.frequency(),
                  TONE_SAMPLE_RATE)));
      map.add(input + ".0-" + channels.get(input));
    }

    var join =
        "join=inputs=%d:channel_layout=%s:map=%s"
            .formatted(channels.size(), layout, String.join("|", map));
    arguments.addAll(
        List.of(
            "-filter_complex",
            Stream.iterate(1, input -> input <= channels.size(), input -> input + 1)
                    .map(input -> "[" + input + ":a]")
                    .collect(Collectors.joining())
                + join
                + "[audio]",
            "-map",
            "0:v",
            "-map",
            "[audio]",
            "-t",
            "6",
            "-c:v",
            "libx264",
            "-g",
            "48",
            "-c:a",
            "flac",
            "-sample_fmt",
            "s32"));
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"aac", "flac"})
  @DisplayName(
      "Should preserve copied audio and decode the last video segment when the job ends early")
  void shouldPreserveCopiedAudioAndDecodeTheLastVideoSegmentWhenTheJobEndsEarly(String codec)
      throws Exception {
    var source =
        codec.equals("flac") ? flacAudioEndsBeforeVideoSource() : audioEndsLongBeforeVideoSource();
    var packets = videoPacketsOnZeroBasedTimeline(source);
    var secondStart = packets.get(firstKeyframeIndexOfSegment(packets, 1)).presentationTime();
    var end = packets.get(firstKeyframeIndexOfSegment(packets, 2)).presentationTime();
    var endTime = Duration.ofNanos(end.movePointRight(9).longValueExact());
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    job.getDecisionBuilder().getAudioBuilder().setCodec(codec).setChannels(1);
    job.getExecutionBuilder()
        .setMediaSegmentCount(2)
        .addAllSegmentStartTicks(List.of(0L, secondStart.movePointRight(9).longValueExact()))
        .setSegmentStartTimeBase(
            Fraction.newBuilder().setNumerator(1).setDenominator(1_000_000_000))
        .getAdvertisedEndBuilder()
        .setSeconds(endTime.getSeconds())
        .setNanos(endTime.getNano());

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    var uploaded = uploads.contentOf(uploads.names());
    var movie = Mp4Samples.read(uploaded);
    assertThat(movie.samplesOf(movie.videoTrack()))
        .hasSize(288)
        .allSatisfy(
            sample ->
                assertThat(sample.presentationTime() * 1_000_000_000L)
                    .isLessThan(endTime.toNanos() * movie.videoTrack().timescale()));
    assertThat(audioPacketHashes(playable(uploaded))).isEqualTo(audioPacketHashes(source));
    assertDecodes(playable(uploaded));

    var replacement = job.clone().setJobAttemptId(toProto(UUID.randomUUID()));
    replacement.getExecutionBuilder().setStartSequenceNumber(1);
    var replacementUploads =
        execute(engine(softwareCapabilities()), source.getParent(), replacement.build());

    assertThat(replacementUploads.names()).containsExactly("init.mp4", "segment1.m4s");
    assertThat(videoSamplesOf(replacementUploads, "segment1.m4s"))
        .containsExactlyElementsOf(videoSamplesOf(uploads, "segment1.m4s"));
    var lastSegment = uploads.contentOf(List.of("init.mp4", "segment1.m4s"));
    var replacementContent = replacementUploads.contentOf(replacementUploads.names());
    assertThat(audioPacketHashes(playable(replacementContent)))
        .isEqualTo(audioPacketHashes(playable(lastSegment)));
    assertDecodes(playable(replacementContent));
  }

  private static List<String> audioPacketHashes(Path media) throws Exception {
    var listing =
        ffprobe(
            List.of(
                "-select_streams",
                "a:0",
                "-show_entries",
                "packet=data_hash",
                "-show_data_hash",
                "sha256"),
            media);
    var hashes =
        Pattern.compile("SHA256:[a-f0-9]{64}")
            .matcher(listing)
            .results()
            .map(MatchResult::group)
            .toList();
    assertThat(hashes).isNotEmpty();
    return hashes;
  }

  @Test
  @DisplayName(
      "Should upload a media segment after the audio's end while FFmpeg's output continues when the"
          + " audio ends long before the video")
  void shouldUploadAMediaSegmentAfterTheAudiosEndWhileFfmpegsOutputContinues() throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());
    var unwithheld = audioEndsLongBeforeVideoJob(source);
    var unwithheldUploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), unwithheld.build());
    var output = launcher.outputOf(fromProto(unwithheld.getJobAttemptId()));
    // A stream copy writes the same output every run. Segment 5 ends at 36 s, and its audio at
    // 10 s, so the worker must upload it before it reads the video past 50 s. The output is
    // withheld for less than the stall timeout, so that a late upload fails this test, not the
    // attempt.
    var segmentFiveUploaded = new CompletableFuture<Void>();
    var releasedByTheUpload =
        launcher.withholdOutputAfter(
            endOfTheFragmentWhoseVideoReaches(output, 50),
            segmentFiveUploaded,
            FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT.dividedBy(2));

    var uploads =
        execute(
            engine(softwareCapabilities(), launcher),
            source.getParent(),
            audioEndsLongBeforeVideoJob(source).build(),
            name -> {
              if (name.equals("segment5.m4s")) {
                segmentFiveUploaded.complete(null);
              }
            });

    assertThat(releasedByTheUpload).isCompletedWithValue(true);
    assertThat(uploads.names())
        .containsExactlyElementsOf(uploadNames(AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT))
        .isEqualTo(unwithheldUploads.names());
    assertThat(uploads.contentOf(uploads.names()))
        .isEqualTo(unwithheldUploads.contentOf(unwithheldUploads.names()));
  }

  // FFmpeg counts an encoded audio stream as ended once its filter graph ends, before the encoder
  // has written the frames queued for it, and then lets the copied video's input run on. The
  // server pads every audio encode to the advertised end, which keeps the graph running beside the
  // video. Without padding, thread scheduling decides whether the encoder's last frames arrive
  // before the worker has delivered segment 1.
  @Test
  @DisplayName(
      "Should complete only with every audio packet that FFmpeg wrote, and report a failed"
          + " transcode otherwise, when an attempt that encodes its audio without padding reads"
          + " audio that ends long before the video")
  void
      shouldCompleteOnlyWithEveryAudioPacketThatFfmpegWroteWhenUnpaddedAudioEndsLongBeforeTheVideo()
          throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());
    var unpadded = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    unpadded.getExecutionBuilder().setMediaSegmentCount(AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT);
    var job = unpadded.build();

    var ended = executeToItsEnd(engine(softwareCapabilities(), launcher), source.getParent(), job);

    var ffmpegAudio =
        FfprobePackets.of(launcher.outputOf(fromProto(job.getJobAttemptId())), root).stream()
            .filter(Packet::isAudio)
            .toList();
    assertThat(ffmpegAudio).isNotEmpty();
    var expected = Optional.<JobAttemptFailure>empty();
    if (!audioPacketsOf(ended.uploads()).equals(ffmpegAudio)) {
      expected = Optional.of(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
    }

    assertThat(ended.failure())
        .as("the failure of an attempt whose uploads lack audio that FFmpeg wrote, and no other")
        .isEqualTo(expected);
  }

  // The source's AAC ends at 10 s, inside segment 1, and its video at 90 s: FFmpeg writes the
  // encoder's last frames and the padding only once the audio's input ends.
  @Test
  @DisplayName(
      "Should upload every audio packet that FFmpeg wrote before the advertised end when a copy"
          + " encodes and pads AAC audio that ends 80 s before the video of an MP4 source")
  void
      shouldUploadEveryAudioPacketBeforeTheAdvertisedEndWhenACopyPadsAacThatEndsLongBeforeTheVideo()
          throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());
    var job =
        audioEndsLongBeforeVideoPaddedJob(
                source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, "aac")
            .build();

    var uploads = execute(engine(softwareCapabilities(), launcher), source.getParent(), job);

    var advertisedEndTicks = AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT * 6L * 48_000;
    var ffmpegAudio =
        FfprobePackets.of(launcher.outputOf(fromProto(job.getJobAttemptId())), root).stream()
            .filter(Packet::isAudio)
            .filter(packet -> packet.pts() < advertisedEndTicks)
            .toList();
    assertThat(audioPacketsOf(uploads))
        .as("FFmpeg's audio packets that start before the advertised end at 90 s")
        .isNotEmpty()
        .containsExactlyElementsOf(ffmpegAudio);
  }

  // FFmpeg releases the last packets inside a frame-threaded audio decoder, the encoder's last
  // frame and the padding only once the audio's input ends, and it holds an input back only while
  // every output stream that the input feeds runs ahead of the one that trails. Read from the
  // video's input, a copy's audio came out after the video had run on to the source's end, 50 s
  // later, when the worker had delivered the segments it belongs to. The encode that holds its
  // last frame keeps its video beside its audio in one filter graph.
  // A replacement attempt for segment 2 seeks both inputs alike, 3 s into the source, one segment
  // before its first: a Matroska source by decode time, and an MP4 source by presentation time.
  @ParameterizedTest(name = "{0} of the {1} source from segment {2}")
  @CsvSource({
    "TRANSCODE_MODE_AUDIO_TRANSCODE, mkv, 0",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, mkv, 2",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, mp4, 2",
    "TRANSCODE_MODE_FULL_TRANSCODE, mkv, 0"
  })
  @DisplayName(
      "Should deliver every source audio sample once, at its own time, and silence after it when"
          + " the video outlasts by 50 s the audio that an attempt encodes and pads")
  void shouldDeliverEverySourceAudioSampleOnceAtItsOwnTimeWhenTheVideoOutlastsTheEncodedAudio(
      TranscodeMode mode, String container, int startSequenceNumber) throws Exception {
    var source = countedAudioEndsLongBeforeVideoSource(container);
    var job = countedAudioJob(source, mode);
    job.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    var firstSample = startSequenceNumber * SLOT_SECONDS * COUNTED_AUDIO_SAMPLE_RATE;
    var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploads.names())));
    assertThat(delivered.sourceSamples(firstSample, COUNTED_AUDIO_SAMPLES))
        .as("the source's samples from the first segment's start to the audio's end at 10 s")
        .isEqualTo(new SourceSamples(COUNTED_AUDIO_SAMPLES - firstSample, 0, 0));
    assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();
    assertThat(delivered.silentSamples(COUNTED_AUDIO_SAMPLES, COUNTED_AUDIO_ADVERTISED_END_SAMPLES))
        .as("the samples from the audio's end at 10 s to the advertised end at 60 s")
        .isEqualTo(
            new SilentSamples(COUNTED_AUDIO_ADVERTISED_END_SAMPLES - COUNTED_AUDIO_SAMPLES, 0, 0));
  }

  // A job that encodes the counted source's mono audio to FLAC, which keeps every sample's value,
  // and pads it to the advertised end of its 3 s segments, holding the last frame too when it
  // encodes the video. It names the source's audio stream and the output's layout, as the server
  // does for every audio encode, which maps that stream alone and encodes 2,400 samples a frame.
  private static VariantJob.Builder countedAudioJob(Path source, TranscodeMode mode) {
    var job = seekableSourceJob(source, mode);
    paddedToSlots(job, COUNTED_AUDIO_SEGMENT_COUNT);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("flac")
        .setChannels(1)
        .setStreamIndex(1)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO);
    if (mode == TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE) {
      job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    }

    return job;
  }

  // Pads the job's audio to the advertised end of this many 3 s segments.
  private static void paddedToSlots(VariantJob.Builder job, int segmentCount) {
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(SLOT_SECONDS)
        .setMediaSegmentCount(segmentCount);
    job.getExecutionBuilder()
        .getAdvertisedEndBuilder()
        .setSeconds((long) segmentCount * SLOT_SECONDS);
    job.getDecisionBuilder().getAudioBuilder().setPadWithSilenceToAdvertisedEnd(true);
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s for 60 s, and 10 s of 24-bit mono FLAC at
  // 48 kHz whose sample n holds n + 1: each decoded sample names the source sample it came from,
  // and digital silence is 0. The video outlasts the audio by 50 s, several times the 10 s for
  // which FFmpeg's muxer holds a stream's packets for another's. The MP4 source carries the
  // Matroska source's streams unchanged.
  private static synchronized Path countedAudioEndsLongBeforeVideoSource(String container)
      throws Exception {
    var matroska = seekableSources.resolve("counted-audio-ends-long-before-video.mkv");
    if (!generatedSeekableSources.contains(matroska)) {
      var arguments =
          Stream.of(
                  List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=24:duration=60"),
                  countedAudioInput(COUNTED_AUDIO_SAMPLES),
                  List.of("-c:v", "libx264", "-g", "48", "-c:a", "flac", "-sample_fmt", "s32"))
              .flatMap(List::stream)
              .toList();
      runFfmpeg(arguments, matroska);
      generatedSeekableSources.add(matroska);
    }

    var source = seekableSources.resolve("counted-audio-ends-long-before-video." + container);
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(List.of("-i", matroska.toString(), "-c", "copy"), source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // FFmpeg starts the timeline of an MPEG-TS or MPEG-PS input at the earliest start among the
  // streams that the input's outputs use. The one input used the video and the audio. The audio's
  // input uses both as well, its video through the null output, and the video's input, which uses
  // the video alone, takes its timeline from the audio's input. Had the audio's input taken the
  // timeline of the video's, audio that starts first would lose its first 0.5 s, and every stream
  // would lie 0.5 s early. Without the null output, the same would happen to video that starts
  // first.
  @ParameterizedTest(name = "{0} starts first")
  @EnumSource(FirstStream.class)
  @DisplayName(
      "Should deliver every source audio sample once, and both streams at their own times, when a"
          + " copy encodes the audio of an MPEG-TS source whose streams start 0.5 s apart")
  void
      shouldDeliverBothStreamsAtTheirOwnTimesWhenACopyEncodesAudioOfAnMpegTsSourceWhoseStreamsStartApart(
          FirstStream firstStream) throws Exception {
    var source = countedMpegSource(MpegContainer.MPEG_TS, firstStream);
    var job = countedMpegSourceJob(source);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    var uploads = completion.uploads();
    var delivered =
        DeliveredAudio.of(playable(uploads.contentOf(uploads.names())))
            .startingAt(firstStream.audioStartSample());
    assertThat(delivered.sourceSamples(0, COUNTED_AUDIO_SAMPLES))
        .as("the source's samples, counted from the audio's start")
        .isEqualTo(new SourceSamples(COUNTED_AUDIO_SAMPLES, 0, 0));
    assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();
    assertThat(firstVideoSampleOf(uploads, 0))
        .as("the video's first keyframe")
        .isEqualTo(new BigFraction(firstStream.videoStartMillis, 1_000));
    assertThat(streamEnd(completion, job.getDecision().getVideo().getStreamIndex()))
        .as("the end of the video's 11.5 s")
        .isEqualTo(
            Duration.ofMillis(firstStream.videoStartMillis + COUNTED_MPEG_SOURCE_VIDEO_MILLIS));
    assertThat(streamEnd(completion, job.getDecision().getAudio().getStreamIndex()))
        .as("the end of the audio's 10 s, which Blu-ray PCM pads to whole 360-sample frames")
        .isBetween(
            Duration.ofMillis(firstStream.audioStartMillis + 10_000L),
            Duration.ofMillis(firstStream.audioStartMillis + 10_005L));
  }

  // The replacement attempt for segment 2 seeks both inputs 3 s into the source, one segment
  // before its first, and must count both from the same zero as the start attempt. Its first FLAC
  // frame starts less than one frame of 2,400 samples after segment 2's start.
  @ParameterizedTest(name = "{0} starts first")
  @EnumSource(FirstStream.class)
  @DisplayName(
      "Should deliver both streams at their own times, with every source audio sample from its"
          + " first frame on, when a replacement attempt for segment 2 seeks into an MPEG-TS source"
          + " whose streams start 0.5 s apart, copies it and encodes its audio")
  void
      shouldDeliverBothStreamsAtTheirOwnTimesWhenAReplacementSeeksIntoAnMpegTsSourceWhoseStreamsStartApart(
          FirstStream firstStream) throws Exception {
    var source = countedMpegSource(MpegContainer.MPEG_TS, firstStream);
    var job = countedMpegSourceJob(source);
    job.getExecutionBuilder().setStartSequenceNumber(2);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names()).containsExactly("init.mp4", "segment2.m4s", "segment3.m4s");
    var delivered =
        DeliveredAudio.of(playable(uploads.contentOf(uploads.names())))
            .startingAt(firstStream.audioStartSample());
    var segmentStart = firstStream.segmentTwosStartSample();
    var firstSample = delivered.firstTime();
    assertThat(firstSample)
        .as("the first delivered sample, less than one FLAC frame after segment 2's start")
        .isBetween(segmentStart, segmentStart + FLAC_FRAME_SAMPLES_AT_48_KHZ - 1);
    assertThat(delivered.sourceSamples(firstSample, COUNTED_AUDIO_SAMPLES))
        .as("the source's samples from the first delivered one to the audio's end")
        .isEqualTo(new SourceSamples(COUNTED_AUDIO_SAMPLES - firstSample, 0, 0));
    assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();
    assertThat(firstVideoSampleOf(uploads, 2))
        .as("the first keyframe at or after 6 s, of one every 2 s from the video's start")
        .isEqualTo(new BigFraction(6_000L + firstStream.videoStartMillis, 1_000));
  }

  // An MPEG-PS source starts its timeline as an MPEG-TS source does (see the tests above). Its
  // DVD PCM keeps every sample's value, and the pinned FFmpeg stamps each DVD PCM packet with the
  // time of its first byte, so every sample plays at its own time.
  @ParameterizedTest(name = "{0} starts first")
  @EnumSource(FirstStream.class)
  @DisplayName(
      "Should deliver every source audio sample once, and both streams at their own times, when a"
          + " copy encodes the audio of an MPEG-PS source whose streams start 0.5 s apart")
  void
      shouldDeliverBothStreamsAtTheirOwnTimesWhenACopyEncodesAudioOfAnMpegPsSourceWhoseStreamsStartApart(
          FirstStream firstStream) throws Exception {
    var source = countedMpegSource(MpegContainer.MPEG_PS, firstStream);
    var job = countedMpegSourceJob(source);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    var uploads = completion.uploads();
    var delivered =
        DeliveredAudio.of(playable(uploads.contentOf(uploads.names())))
            .startingAt(firstStream.audioStartSample());
    assertThat(delivered.sourceSamples(0, COUNTED_AUDIO_SAMPLES))
        .as("the source's samples, counted from the audio's start")
        .isEqualTo(new SourceSamples(COUNTED_AUDIO_SAMPLES, 0, 0));
    assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();
    assertThat(delivered.soundingSampleCount())
        .as("the delivered samples anywhere in the output that are not digital silence")
        .isEqualTo(COUNTED_AUDIO_SAMPLES);
    assertThat(firstVideoSampleOf(uploads, 0))
        .as("the video's first keyframe")
        .isEqualTo(new BigFraction(firstStream.videoStartMillis, 1_000));
    var videoEnd =
        Duration.ofMillis(firstStream.videoStartMillis + COUNTED_MPEG_SOURCE_VIDEO_MILLIS);
    assertThat(streamEnd(completion, job.getDecision().getVideo().getStreamIndex()))
        .as("the end of the video's 11.5 s, whose last picture the muxer stamped up to a tick late")
        .isBetween(videoEnd, videoEnd.plus(MPEG_TICK));
    assertThat(streamEnd(completion, job.getDecision().getAudio().getStreamIndex()))
        .as("the end of the audio's 10 s, which its Blu-ray PCM source pads to 360-sample frames")
        .isBetween(
            Duration.ofMillis(firstStream.audioStartMillis + 10_000L),
            Duration.ofMillis(firstStream.audioStartMillis + 10_005L));
  }

  // The end that the attempt's completion reports for the source stream with this index.
  private static Duration streamEnd(CompletedExecution completion, int streamIndex) {
    var ends =
        completion.report().getStreamEndsList().stream()
            .filter(end -> end.getStreamIndex() == streamIndex)
            .map(
                end ->
                    Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()))
            .toList();
    assertThat(ends).as("the ends reported for source stream %d", streamIndex).hasSize(1);
    return ends.getFirst();
  }

  // The copy of a counted MPEG source that encodes its audio to FLAC and pads it to 12 s, in four
  // segments of 3 s. It names each stream by the index that a probe of the source reads, as the
  // server does: an MPEG-PS demuxer numbers the streams in the order of their first packets.
  private static VariantJob.Builder countedMpegSourceJob(Path source) throws Exception {
    var job = countedAudioJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    paddedToSlots(job, COUNTED_MPEG_SOURCE_SEGMENT_COUNT);
    job.getDecisionBuilder().getVideoBuilder().setStreamIndex(firstStreamIndexOf(source, "v"));
    job.getDecisionBuilder().getAudioBuilder().setStreamIndex(firstStreamIndexOf(source, "a"));
    return job;
  }

  // The index of the source's first stream of the type that an ffprobe stream specifier names.
  // ffprobe lists an MPEG-TS source's streams once in its program and once more on their own.
  private static int firstStreamIndexOf(Path source, String streamType) throws Exception {
    var streams =
        ffprobe(
            List.of("-select_streams", streamType + ":0", "-show_entries", "stream=index"), source);
    return Integer.parseInt(streams.lines().findFirst().orElseThrow());
  }

  // Where each stream of a counted MPEG source starts, in milliseconds on the timeline whose zero
  // is the earlier start.
  private enum FirstStream {
    AUDIO(0, 500),
    VIDEO(500, 0);

    private final int audioStartMillis;
    private final int videoStartMillis;

    FirstStream(int audioStartMillis, int videoStartMillis) {
      this.audioStartMillis = audioStartMillis;
      this.videoStartMillis = videoStartMillis;
    }

    int audioStartSample() {
      return audioStartMillis * COUNTED_AUDIO_SAMPLE_RATE / 1_000;
    }

    // Segment 2's start at 6 s, in samples from the audio's start.
    int segmentTwosStartSample() {
      return 2 * SLOT_SECONDS * COUNTED_AUDIO_SAMPLE_RATE - audioStartSample();
    }
  }

  // The containers whose timestamps may jump, each with the 24-bit PCM codec that it carries and
  // keeps every sample's value in: Blu-ray PCM in MPEG-TS in its Blu-ray mode, and DVD PCM in an
  // MPEG-PS source of the DVD kind.
  private enum MpegContainer {
    MPEG_TS("m2ts", List.of("-c:a", "pcm_bluray", "-f", "mpegts", "-mpegts_m2ts_mode", "1")),
    MPEG_PS("vob", List.of("-c:a", "pcm_dvd", "-f", "vob"));

    private final String extension;
    private final List<String> audioCodecAndFormat;

    MpegContainer(String extension, List<String> audioCodecAndFormat) {
      this.extension = extension;
      this.audioCodecAndFormat = audioCodecAndFormat;
    }
  }

  // 11.5 s of H.264 at 64x36 and 24 fps with a keyframe every 2 s and no B-frames, beside the
  // counted audio as 24-bit mono PCM. The stream that does not start first starts 0.5 s after the
  // other, delayed in a stream copy, whose packets -itsoffset moves.
  private static synchronized Path countedMpegSource(
      MpegContainer container, FirstStream firstStream) throws Exception {
    var startingTogether = seekableSources.resolve("counted-audio-starts-with-video.m2ts");
    if (!generatedSeekableSources.contains(startingTogether)) {
      var arguments =
          Stream.of(
                  List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=24:duration=11.5"),
                  countedAudioInput(COUNTED_AUDIO_SAMPLES),
                  List.of("-c:v", "libx264", "-g", "48", "-bf", "0"),
                  MpegContainer.MPEG_TS.audioCodecAndFormat)
              .flatMap(List::stream)
              .toList();
      runFfmpeg(arguments, startingTogether);
      generatedSeekableSources.add(startingTogether);
    }

    var source =
        seekableSources.resolve(
            "counted-audio-and-"
                + firstStream.name().toLowerCase(Locale.ROOT)
                + "-first."
                + container.extension);
    if (!generatedSeekableSources.contains(source)) {
      var onTime = List.of("-i", startingTogether.toString());
      var delayed = List.of("-itsoffset", "0.5", "-i", startingTogether.toString());
      var videoThenAudio =
          switch (firstStream) {
            case AUDIO -> Stream.of(delayed, onTime);
            case VIDEO -> Stream.of(onTime, delayed);
          };
      var arguments =
          Stream.concat(
                  videoThenAudio,
                  Stream.of(
                      List.of("-map", "0:v", "-map", "1:a", "-c:v", "copy"),
                      container.audioCodecAndFormat))
              .flatMap(List::stream)
              .toList();
      runFfmpeg(arguments, source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The input that reads the counted samples: this many samples of signed 32-bit little-endian
  // mono PCM at 48 kHz whose sample n holds n + 1 in its upper 24 bits.
  private static synchronized List<String> countedAudioInput(int sampleCount) throws Exception {
    var samples = seekableSources.resolve("counted-audio-" + sampleCount + ".s32le");
    if (!generatedSeekableSources.contains(samples)) {
      var counted = ByteBuffer.allocate(sampleCount * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
      IntStream.rangeClosed(1, sampleCount).forEach(count -> counted.putInt(count << 8));
      Files.write(samples, counted.array());
      generatedSeekableSources.add(samples);
    }

    return List.of(
        "-f",
        "s32le",
        "-ar",
        String.valueOf(COUNTED_AUDIO_SAMPLE_RATE),
        "-ac",
        "1",
        "-i",
        samples.toString());
  }

  /**
   * How many of the counted source's samples in a range the delivered audio holds unchanged at
   * their own times, lacks, and holds with another value.
   */
  private record SourceSamples(long unchanged, long absent, long changed) {}

  /** How many samples of a range the delivered audio holds as digital silence, lacks, or not. */
  private record SilentSamples(long silent, long absent, long notSilent) {}

  /**
   * Counts the samples of a range that one attempt's delivered audio holds alike with another
   * attempt's at the same times, lacks in either attempt, or holds with a different value.
   */
  private record AttemptSamples(long alike, long absent, long different) {}

  // Each FFmpeg process starts its own TPDF dither, so two attempts that encode the same decoded
  // sample to 16 bits can write values a few steps of 16 bits apart.
  private static final long ATTEMPT_TOLERANCE = 4L << 16;

  /**
   * The delivered audio's decoded samples by the time each one plays at, in samples: each decoded
   * frame's samples follow its own presentation time, so a frame that is absent leaves its times
   * without a sample instead of moving the samples after it. It keeps the decoded samples in the
   * order they play as well.
   */
  private record DeliveredAudio(int[] byTime, BitSet delivered, long deliveredTwice, int[] played) {

    static DeliveredAudio of(Path media) throws Exception {
      // ffprobe prints a frame's pts in its stream's time base, so a time is a sample only when
      // that time base is one sample of the counted source's rate.
      assertThat(
              ffprobe(
                  List.of(
                      "-select_streams", "a:0", "-show_entries", "stream=sample_rate,time_base"),
                  media))
          .as("the delivered audio's sample rate and time base")
          .isEqualTo(COUNTED_AUDIO_SAMPLE_RATE + ",1/" + COUNTED_AUDIO_SAMPLE_RATE);
      var decoded = media.resolveSibling(media.getFileName() + ".s32le");
      runFfmpeg(List.of("-i", media.toString(), "-map", "0:a:0", "-f", "s32le"), decoded);
      var samples =
          ByteBuffer.wrap(Files.readAllBytes(decoded)).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
      var frames =
          ffprobe(List.of("-select_streams", "a:0", "-show_entries", "frame=pts,nb_samples"), media)
              .lines()
              .map(DecodedFrame::parse)
              .toList();
      var played = new int[samples.remaining()];
      samples.get(played);
      var byTime = new int[frames.stream().mapToInt(DecodedFrame::end).max().orElse(0)];
      var delivered = new BitSet();
      var deliveredTwice = 0L;
      var times = frames.stream().flatMapToInt(DecodedFrame::times).toArray();
      assertThat(times).as("the sample times of the decoded frames").hasSameSizeAs(played);
      for (var index = 0; index < times.length; index++) {
        var time = times[index];
        deliveredTwice += delivered.get(time) ? 1 : 0;
        delivered.set(time);
        byTime[time] = played[index];
      }

      return new DeliveredAudio(byTime, delivered, deliveredTwice, played);
    }

    // The delivered audio on a timeline whose zero is this time, where the source's audio starts.
    DeliveredAudio startingAt(int time) {
      return new DeliveredAudio(
          Arrays.copyOfRange(byTime, time, byTime.length),
          delivered.get(time, Math.max(time, delivered.length())),
          deliveredTwice,
          played);
    }

    // The time of the first delivered sample.
    int firstTime() {
      return delivered.nextSetBit(0);
    }

    int endTime() {
      return delivered.length();
    }

    // Counts the samples of a range that this delivered audio holds within ATTEMPT_TOLERANCE of the
    // other delivered audio's sample at the same time, lacks in either, or holds farther from the
    // other's sample.
    AttemptSamples samplesBeside(DeliveredAudio other, int from, int until) {
      var absent =
          IntStream.range(from, until)
              .filter(time -> !delivered.get(time) || !other.delivered.get(time))
              .count();
      var alike =
          IntStream.range(from, until)
              .filter(
                  time ->
                      delivered.get(time)
                          && other.delivered.get(time)
                          && Math.abs((long) byTime[time] - other.byTime[time])
                              <= ATTEMPT_TOLERANCE)
              .count();
      return new AttemptSamples(alike, absent, until - from - absent - alike);
    }

    // The counted source's sample at index n holds n + 1 in the upper 24 bits.
    SourceSamples sourceSamples(int from, int until) {
      var absent = IntStream.range(from, until).filter(time -> !delivered.get(time)).count();
      var unchanged =
          IntStream.range(from, until)
              .filter(time -> delivered.get(time) && byTime[time] == (time + 1) << 8)
              .count();
      return new SourceSamples(unchanged, absent, until - from - absent - unchanged);
    }

    SilentSamples silentSamples(int from, int until) {
      var absent = IntStream.range(from, until).filter(time -> !delivered.get(time)).count();
      var silent =
          IntStream.range(from, until)
              .filter(time -> delivered.get(time) && byTime[time] == 0)
              .count();
      return new SilentSamples(silent, absent, until - from - absent - silent);
    }

    // How many of the counted source's samples in a range follow one another unchanged in the
    // order the delivered audio plays its samples that are not digital silence, are absent from
    // that order, or hold another value.
    SourceSamples sourceSamplesInPlayOrder(int from, int until) {
      var sounding = sounding().toArray();
      var compared = Math.min(sounding.length, until - from);
      var unchanged =
          IntStream.range(0, compared)
              .filter(index -> sounding[index] == (from + index + 1) << 8)
              .count();
      return new SourceSamples(unchanged, until - from - compared, compared - unchanged);
    }

    long soundingSampleCount() {
      return sounding().count();
    }

    private IntStream sounding() {
      return Arrays.stream(played).filter(sample -> sample != 0);
    }
  }

  // A decoded audio frame: the time its first sample plays at, in samples, and how many it holds.
  private record DecodedFrame(int start, int sampleCount) {

    static DecodedFrame parse(String ptsAndSampleCount) {
      var fields = ptsAndSampleCount.split(",");
      return new DecodedFrame(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]));
    }

    int end() {
      return start + sampleCount;
    }

    IntStream times() {
      return IntStream.range(start, end());
    }
  }

  @Test
  @DisplayName(
      "Should upload only the audio of its own interval in the segment that holds the video's end"
          + " when a stream copy starts there and the audio outlasts the video")
  void shouldUploadOnlyTheAudioOfItsOwnIntervalWhenAStreamCopyStartsWhereTheVideoEnds()
      throws Exception {
    var source = videoEndsBeforeAudioSource();
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());
    var job = videoEndsBeforeAudioJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    job.getExecutionBuilder().setStartSequenceNumber(VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT);

    var uploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), job.build());

    var lastVideoSegment = "segment" + VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + ".m4s";
    assertThat(uploads.names()).containsExactly("init.mp4", lastVideoSegment);
    var ffmpegOutput = launcher.outputOf(fromProto(job.getJobAttemptId()));
    assertThat(uploads.segments())
        .as("the initialization segment")
        .containsEntry("init.mp4", initializationSegmentOf(ffmpegOutput));
    assertThat(videoSamplesOf(uploads, lastVideoSegment))
        .isNotEmpty()
        .containsExactlyElementsOf(videoSamples(ffmpegOutput));
    var ffmpegPackets = FfprobePackets.of(ffmpegOutput, root);
    var interval =
        AudioInterval.ofDeliveredSegment(
            VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT, SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS);
    assertThat(packetsOf(uploads, lastVideoSegment).stream().filter(Packet::isAudio).toList())
        .as("the copied audio of 60 s to 66 s, packet for packet")
        .isNotEmpty()
        .containsExactlyElementsOf(
            ffmpegPackets.stream()
                .filter(Packet::isAudio)
                .filter(packet -> interval.holds(packet.pts()))
                .toList());
  }

  @Test
  @DisplayName(
      "Should upload the segment that holds the video's end with only its own interval's audio"
          + " when an encode from segment 0 reads audio that outlasts the video")
  void shouldUploadTheSegmentThatHoldsTheVideosEndWithOnlyItsOwnAudioWhenAnEncodeReadsTheTail()
      throws Exception {
    var source = videoEndsBeforeAudioSource();
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());
    var job = videoEndsBeforeAudioJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);

    var uploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), job.build());

    assertThat(uploads.names())
        .containsExactlyElementsOf(uploadNames(VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + 1));
    var ffmpegAudio =
        FfprobePackets.of(launcher.outputOf(fromProto(job.getJobAttemptId())), root).stream()
            .filter(Packet::isAudio)
            .toList();
    var interval =
        AudioInterval.ofDeliveredSegment(
            VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT, SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS);
    assertThat(
            packetsOf(uploads, "segment" + VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + ".m4s")
                .stream()
                .filter(Packet::isAudio)
                .toList())
        .as("the encoded audio of 60 s to 66 s")
        .isNotEmpty()
        .containsExactlyElementsOf(
            ffmpegAudio.stream().filter(packet -> interval.holds(packet.pts())).toList());
  }

  @ParameterizedTest(name = "{0} from segment {1}")
  @CsvSource({
    "TRANSCODE_MODE_REMUX, 0",
    "TRANSCODE_MODE_REMUX, 11",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 0",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 11",
    "TRANSCODE_MODE_FULL_TRANSCODE, 0",
    "TRANSCODE_MODE_FULL_TRANSCODE, 11"
  })
  @DisplayName(
      "Should complete reporting that the source ended in the segment that holds the video's end,"
          + " with audio after it, when an attempt that holds no frame reads video that ends"
          + " before the audio")
  void shouldCompleteReportingTheSourceEndedEarlyWhenAnAttemptReadsVideoThatEndsBeforeTheAudio(
      TranscodeMode mode, int startSequenceNumber) throws Exception {
    var source = videoEndsBeforeAudioSource();
    var job = videoEndsBeforeAudioJob(source, mode);
    job.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().getSourceEndedEarly())
        .isEqualTo(
            SourceEndedEarly.newBuilder()
                .setLastSegmentWithSourceMedia(VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT)
                .addStreamIndexesWithMediaAfterLastSegment(VIDEO_ENDS_BEFORE_AUDIO_AUDIO_INDEX)
                .build());
    assertThat(completion.report().getStreamEndsList())
        .containsExactlyInAnyOrderElementsOf(VIDEO_ENDS_BEFORE_AUDIO_STREAM_ENDS);
    assertThat(completion.uploads().names())
        .doesNotContainAnyElementsOf(
            IntStream.range(
                    VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + 1,
                    VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT)
                .mapToObj(WorkerMediaSmokeTest::segmentName)
                .toList());
  }

  // The source's video edit ends at 5.9 s, inside segment 0, while its video samples and its audio
  // run to 10 s. The demuxer flags the video packets after the edit for discarding, so no picture
  // reaches segment 1, and the attempt from segment 1 delivers nothing.
  @Test
  @DisplayName(
      "Should complete reporting that the source ended in the segment where the video's edit ends,"
          + " with audio after it, when an attempt after that edit reads packets that it cuts away")
  void shouldCompleteReportingTheSourceEndedWhereTheVideosEditEndsWhenAnAttemptReadsPacketsAfterIt()
      throws Exception {
    var source = videoEditEndingBeforeItsSamplesSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder().setMediaSegmentCount(2).setStartSequenceNumber(1);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().getSourceEndedEarly())
        .isEqualTo(
            SourceEndedEarly.newBuilder()
                .setLastSegmentWithSourceMedia(0)
                .addStreamIndexesWithMediaAfterLastSegment(1)
                .build());
  }

  // 10 s of H.264 at 64x36 and 24 fps with a keyframe every 2 s, and a 10 s tone, in MP4 whose
  // video edit ends at 5.9 s.
  private static synchronized Path videoEditEndingBeforeItsSamplesSource() throws Exception {
    var source = seekableSources.resolve("video-edit-ending-before-its-samples.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=10",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=48000:duration=10",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-c:a",
              "aac"),
          source);
      endTheFirstTracksEditAt5900Milliseconds(source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // Shortens the first edit of the first track, a version 0 elst entry, to 5,900 ticks of FFmpeg's
  // 1 ms movie timescale.
  private static void endTheFirstTracksEditAt5900Milliseconds(Path mp4) throws IOException {
    var bytes = Files.readAllBytes(mp4);
    var position = 0;
    var end = bytes.length;
    for (var type : List.of("moov", "trak", "edts", "elst")) {
      position = childOf(bytes, position, end, type);
      end = position + ByteBuffer.wrap(bytes, position, 4).getInt();
      position += 8;
    }

    assertThat(bytes[position]).as("the elst version").isZero();
    ByteBuffer.wrap(bytes).putInt(position + 8, 5_900);
    Files.write(mp4, bytes);
  }

  // The source's one picture starts at 0 s and lasts 20 s. The encode repeats it at 24 fps up to
  // 20 s, so segment 3, from 18 s to 24 s, holds the video's end, whether the attempt starts at 0
  // and delivers it or starts after the end and delivers nothing.
  @ParameterizedTest(name = "from segment {0}")
  @ValueSource(ints = {0, 5})
  @DisplayName(
      "Should complete reporting the segment where the video's last frame ends when an encode reads"
          + " a last frame that spans several segments")
  void shouldCompleteReportingTheSegmentWhereTheVideosLastFrameEndsWhenItSpansSeveralSegments(
      int startSequenceNumber) throws Exception {
    var source = oneTwentySecondPictureSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder().setMediaSegmentCount(6).setStartSequenceNumber(startSequenceNumber);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().getSourceEndedEarly().getLastSegmentWithSourceMedia())
        .isEqualTo(3);
  }

  // One H.264 picture at 64x36 that lasts 20 s, and 20 s of a 440 Hz tone.
  private static synchronized Path oneTwentySecondPictureSource() throws Exception {
    var source = seekableSources.resolve("one-twenty-second-picture.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "color=c=red:s=64x36:r=1/20:d=20",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=48000:duration=20",
              "-c:v",
              "libx264",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The source's one FLAC packet runs from 0 s to 7.5 s, past the end of segment 0 at 6 s, and its
  // video ends at 5 s. The encode converts the packet over its whole duration, and its AAC after
  // 6 s has no segment to go in, as no video opens segment 1.
  @Test
  @DisplayName(
      "Should complete listing the audio after the last segment when an encode reads an audio packet"
          + " that crosses the end of the segment that holds the video's end")
  void shouldCompleteListingTheAudioAfterTheLastSegmentWhenAnEncodedAudioPacketCrossesItsEnd()
      throws Exception {
    var source = audioPacketAcrossTheVideosLastSegmentEndSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder().setMediaSegmentCount(2);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().getSourceEndedEarly())
        .isEqualTo(
            SourceEndedEarly.newBuilder()
                .setLastSegmentWithSourceMedia(0)
                .addStreamIndexesWithMediaAfterLastSegment(1)
                .build());
  }

  // 5 s of H.264 at 64x36 and 24 fps, and a 440 Hz tone at 8 kHz for 7.5 s in one FLAC frame.
  private static synchronized Path audioPacketAcrossTheVideosLastSegmentEndSource()
      throws Exception {
    var source = seekableSources.resolve("audio-packet-across-the-videos-last-segment-end.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=5",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=8000:duration=7.5",
              "-c:v",
              "libx264",
              "-c:a",
              "flac",
              "-frame_size",
              "60000"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The copy's video ends at 12 s, the end of segment 1, so segment 2 has no video. The tone ends
  // less than one audio frame before 12 s, and the encoder fills its last frame past 12 s with
  // padding: AAC's 1,024-sample frame, after 1,024 samples of priming, and Opus's 960-sample frame,
  // after 312. AC-3's and E-AC-3's encoder drops the tail of its 1,536-sample frames instead. The
  // MP4 muxer trims the last packet with an edit list. Matroska trims the last Opus packet only
  // with DiscardPadding, which FFmpeg passes as side data that its decoder applies. AAC in Matroska
  // keeps no record of its padding, so no reader can tell the padding from the tone.
  @ParameterizedTest(name = "{0} in {1}")
  @CsvSource({
    "aac, mp4",
    "ac3, mp4",
    "ac3, mkv",
    "eac3, mp4",
    "eac3, mkv",
    "libopus, mp4",
    "libopus, mkv"
  })
  @DisplayName(
      "Should list no stream with media after the last segment when only the encoded audio's"
          + " trailing codec padding crosses that segment's end")
  void shouldListNoStreamAfterTheLastSegmentWhenOnlyTheAudiosTrailingCodecPaddingCrossesItsEnd(
      String codec, String container) throws Exception {
    var source = toneEndingInsideItsLastFrameBeforeTwelveSecondsSource(codec, container);
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getExecutionBuilder().setMediaSegmentCount(3);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().getSourceEndedEarly())
        .isEqualTo(SourceEndedEarly.newBuilder().setLastSegmentWithSourceMedia(1).build());
    assertThat(completion.report().getStreamEndsList())
        .filteredOn(end -> end.getStreamIndex() == 1)
        .extracting(
            end -> Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()))
        .as("the audio's end, within AC-3's 32 ms frame before 12 s")
        .singleElement(InstanceOfAssertFactories.DURATION)
        .isLessThan(Duration.ofSeconds(12))
        .isGreaterThan(Duration.ofMillis(11_968));
  }

  // Less than one frame of the codec before 12 s: 575,700 samples at 48 kHz for Opus, whose last
  // packet starts at sample 575,688; 575,760 for the others.
  private static Duration toneEndBeforeTwelveSeconds(String codec) {
    return switch (codec) {
      case "libopus" -> Duration.ofNanos(11_993_750_000L);
      default -> Duration.ofMillis(11_995);
    };
  }

  // 12 s of H.264 at 64x36 and 24 fps with a keyframe every 2 s, and a stereo 440 Hz tone at
  // 48 kHz in the codec that ends less than one of its frames before 12 s.
  private static synchronized Path toneEndingInsideItsLastFrameBeforeTwelveSecondsSource(
      String codec, String container) throws Exception {
    var source =
        seekableSources.resolve("tone-ending-inside-its-last-frame-" + codec + "." + container);
    if (!generatedSeekableSources.contains(source)) {
      var toneEnd = toneEndBeforeTwelveSeconds(codec);
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=12",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=48000:duration="
                  + BigDecimal.valueOf(toneEnd.toNanos(), 9).toPlainString(),
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              codec,
              "-ac",
              "2"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // FFmpeg reads the source through a named pipe at about three times real time, as from a slow
  // mount, so copying the 60 s of audio after the video's end takes about 20 s, twice the server's
  // stall threshold. Segment 1 runs from 6 s to the end and stays open throughout, so no upload
  // shows that the copy advances. FFmpeg's muxer holds up to 10 s of audio while it waits for more
  // video, which pauses the output for about 3 s once the video ends.
  @Test
  @DisplayName(
      "Should report progress throughout the audio after the video's end when a copy's video ends"
          + " long before its audio")
  void shouldReportProgressThroughoutTheAudioAfterTheVideosEndWhenACopysVideoEndsLongBefore()
      throws Exception {
    var source = videoEndsLongBeforeAudioSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    job.getExecutionBuilder()
        .setMediaSegmentCount(2)
        .addAllSegmentStartTicks(List.of(0L, 6L))
        .setSegmentStartTimeBase(WHOLE_SECONDS);

    try (var pipes = new PacedSourcePipes(root, THRICE_THE_SOURCES_BYTE_RATE)) {
      var engine = engine(softwareCapabilities(), pipes.feeding(new ProcessBuilderLauncher()));

      var completion = executeToCompletion(engine, source.getParent(), job.build());

      assertThat(completion.uploads().names()).containsExactlyElementsOf(uploadNames(2));
      assertThat(completion.progress()).isNotEmpty();
      assertThat(completion.longestSilence())
          .as("the longest time without a progress report before the attempt completed")
          .isLessThan(SERVER_STALL_THRESHOLD);
      assertThat(completion.progress().getLast().outputEnd())
          .as("the latest output end reported; the video ends at 10 s and the audio at 70 s")
          .isGreaterThanOrEqualTo(Duration.ofSeconds(50));
    }
  }

  // 10 s of a still grey picture in H.264 at 64x36 and 24 fps with a keyframe every 2 s, which
  // takes almost no bytes, and 70 s of stereo pink noise in AAC at 256 kb/s. The muxer interleaves
  // strictly by time: by default it writes the encoder's last video packets up to 10 s of audio
  // later, so the file would hold video until about its 20 s of audio.
  private static synchronized Path videoEndsLongBeforeAudioSource() throws Exception {
    var source = seekableSources.resolve("video-ends-long-before-audio.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "color=c=gray:size=64x36:rate=24:duration=10",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=70",
              "-c:v",
              "libx264",
              "-pix_fmt",
              "yuv444p",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "aac",
              "-ac",
              "2",
              "-b:a",
              "256k",
              "-max_interleave_delta",
              "0"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // A copy and an encode that holds its last frame read their encoded audio from an input of its
  // own. FFmpeg holds the video's input back while the audio trails, and once the audio's packets
  // stop it writes nothing until the audio's input has read on to the source's end. Both inputs
  // read through pipes at about three times real time, so reading the 41 s of video after the
  // audio's end takes about 13 s: longer than the engine's stall timeout of 5 s and than the
  // server's stall threshold. An FFmpeg that reads is not stalled: the worker counts the bytes that
  // FFmpeg reads as the attempt's progress, and reports them, while FFmpeg writes nothing.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_AUDIO_TRANSCODE", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should deliver every source audio sample and report progress throughout when an attempt"
          + " that reads its encoded audio from an input of its own reads a paced source's video"
          + " for longer than the stall timeout after the audio's end")
  void shouldDeliverEverySourceAudioSampleAndReportProgressWhenTheAudiosInputReadsOnLongAfterItsEnd(
      TranscodeMode mode) throws Exception {
    var source = countedAudioEndsLongBeforeNoisyVideoSource();
    var job = countedAudioJob(source, mode);
    paddedToSlots(job, VIDEO_LONG_AFTER_AUDIO_SEGMENT_COUNT);
    var advertisedEndSamples =
        VIDEO_LONG_AFTER_AUDIO_SEGMENT_COUNT * SLOT_SECONDS * COUNTED_AUDIO_SAMPLE_RATE;

    try (var pipes = new PacedSourcePipes(root, THRICE_THE_VIDEOS_BYTE_RATE)) {
      var engine =
          engine(
              softwareCapabilities(),
              pipes.feeding(new ProcessBuilderLauncher()),
              PACED_STALL_TIMEOUT);

      var completion = executeToCompletion(engine, source.getParent(), job.build());

      var uploads = completion.uploads();
      assertThat(uploads.names())
          .containsExactlyElementsOf(uploadNames(VIDEO_LONG_AFTER_AUDIO_SEGMENT_COUNT));
      var delivered = DeliveredAudio.of(playable(uploads.contentOf(uploads.names())));
      assertThat(delivered.sourceSamples(0, COUNTED_AUDIO_SAMPLES))
          .as("the source's samples up to the audio's end at 10 s")
          .isEqualTo(new SourceSamples(COUNTED_AUDIO_SAMPLES, 0, 0));
      assertThat(delivered.deliveredTwice()).as("times that two delivered samples share").isZero();
      assertThat(delivered.silentSamples(COUNTED_AUDIO_SAMPLES, advertisedEndSamples))
          .as("the samples from the audio's end at 10 s to the advertised end at 51 s")
          .isEqualTo(new SilentSamples(advertisedEndSamples - COUNTED_AUDIO_SAMPLES, 0, 0));
      assertProgressThroughAPauseLongerThanTheStallTimeout(completion);
    }
  }

  // The pipes stop 7 s into the read after the audio's end and stay open, as a mount that hangs
  // does, so FFmpeg waits in a read of the audio's input. By then the read has outlasted the stall
  // timeout as progress. From then on nothing counts as progress: the reports stop, and the
  // producer fails the attempt once FFmpeg has read nothing for the stall timeout, as it does for
  // an FFmpeg that writes nothing. FFmpeg ignores the request to terminate while it waits in the
  // read, so the producer destroys it after the grace period and then reports the failure.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_AUDIO_TRANSCODE", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should fail the attempt within the stall timeout of the source's last byte when the source"
          + " stops serving an attempt whose audio's input reads on after the audio's end")
  void shouldFailTheAttemptWithinTheStallTimeoutWhenTheSourceStopsServingTheAudiosInputReadingOn(
      TranscodeMode mode) throws Exception {
    var source = countedAudioEndsLongBeforeNoisyVideoSource();
    var job = countedAudioJob(source, mode);
    paddedToSlots(job, VIDEO_LONG_AFTER_AUDIO_SEGMENT_COUNT);
    var servedBytes = lastAudioPacketOffset(source) + 7L * THRICE_THE_VIDEOS_BYTE_RATE;

    try (var pipes = new PacedSourcePipes(root, THRICE_THE_VIDEOS_BYTE_RATE, servedBytes)) {
      var engine =
          engine(
              softwareCapabilities(),
              pipes.feeding(new ProcessBuilderLauncher()),
              PACED_STALL_TIMEOUT);

      var failed = executeProbedJobExpectingFailure(engine, source.getParent(), job.build());

      assertFailureWithinTheStallTimeoutOfTheSourcesLastByte(failed, pipes);
    }
  }

  // The encode of a profile 5 source's copy reads the copy on its standard input, and the source's
  // audio from the source, an input of its own. FFmpeg holds the copy back while the audio trails.
  // Once the audio's packets stop, the encoding FFmpeg writes nothing until the audio's input has
  // read on to the source's end. The copying FFmpeg reads nothing meanwhile, because it waits for
  // the encoding FFmpeg to read the copy. Both FFmpegs read the source through pipes at about
  // three times real time, so reading the 41 s of video after the audio's end takes about 14 s:
  // longer than the engine's stall timeout of 5 s and than the server's stall threshold. The
  // worker counts the bytes that the encoding FFmpeg reads as the attempt's progress, and reports
  // them, while that FFmpeg writes nothing.
  @Test
  @DisplayName(
      "Should complete and report progress throughout when the encode of a Dolby Vision profile 5"
          + " source's copy reads a paced source's video for longer than the stall timeout after"
          + " the audio's end")
  void shouldCompleteAndReportProgressWhenTheEncodeOfAProfile5CopyReadsOnLongAfterTheAudiosEnd()
      throws Exception {
    var source = countedAudioEndsLongBeforeNoisyProfile5VideoSource();
    var job = profile5CountedAudioJob(source);
    var commands = new CopyOnWriteArrayList<List<String>>();

    try (var pipes = new PacedSourcePipes(root, THRICE_THE_PROFILE_5_VIDEOS_BYTE_RATE)) {
      var engine =
          engine(
              softwareCapabilities(),
              capturingCommands(pipes.feeding(new ProcessBuilderLauncher()), commands),
              PACED_STALL_TIMEOUT);

      var completion = executeToCompletion(engine, source.getParent(), job.build());

      assertThat(commands).as("the copying FFmpeg and the encoding FFmpeg").hasSize(2);
      assertThat(completion.uploads().names())
          .containsExactlyElementsOf(uploadNames(VIDEO_LONG_AFTER_AUDIO_SEGMENT_COUNT));
      assertProgressThroughAPauseLongerThanTheStallTimeout(completion);
    }
  }

  // The pipes stop 7 s into the read after the audio's end and stay open, as a mount that hangs
  // does, so the encoding FFmpeg waits in a read of the audio's input. By then the read has
  // outlasted the stall timeout as progress. From then on nothing counts as progress: the reports
  // stop, and the producer fails the attempt once the encoding FFmpeg has read nothing for the
  // stall timeout. An FFmpeg that waits in a read ignores the request to terminate, so the producer
  // destroys both FFmpegs after the grace period and then reports the failure.
  @Test
  @DisplayName(
      "Should fail the attempt within the stall timeout of the source's last byte when the source"
          + " stops serving the encode of a Dolby Vision profile 5 source's copy while its audio's"
          + " input reads on")
  void shouldFailTheAttemptWithinTheStallTimeoutWhenTheSourceStopsServingTheEncodeOfAProfile5Copy()
      throws Exception {
    var source = countedAudioEndsLongBeforeNoisyProfile5VideoSource();
    var job = profile5CountedAudioJob(source);
    var servedBytes = lastAudioPacketOffset(source) + 7L * THRICE_THE_PROFILE_5_VIDEOS_BYTE_RATE;

    try (var pipes =
        new PacedSourcePipes(root, THRICE_THE_PROFILE_5_VIDEOS_BYTE_RATE, servedBytes)) {
      var engine =
          engine(
              softwareCapabilities(),
              pipes.feeding(new ProcessBuilderLauncher()),
              PACED_STALL_TIMEOUT);

      var failed = executeProbedJobExpectingFailure(engine, source.getParent(), job.build());

      assertFailureWithinTheStallTimeoutOfTheSourcesLastByte(failed, pipes);
    }
  }

  // A job that encodes the profile 5 source's counted audio to FLAC, as the counted job does, and
  // pads it to the advertised end at 51 s. The video ends there too, so the job holds no picture.
  private static VariantJob.Builder profile5CountedAudioJob(Path source) {
    var job =
        profile5Job(source, DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE, 0);
    paddedToSlots(job, VIDEO_LONG_AFTER_AUDIO_SEGMENT_COUNT);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("flac")
        .setChannels(1)
        .setStreamIndex(1)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO);
    return job;
  }

  // 51 s of noise in 10-bit HEVC at 64x36 and 24 fps with a keyframe every second, at about 68 kB
  // a second, beside the counted source's 10 s of 24-bit mono FLAC. Behind each picture's access
  // unit delimiter, the picture's sample starts with the stand-in RPU of the picture before, as
  // mkvmerge wrote it before version 57. The muxer interleaves strictly by time: by default it
  // wrote the copied video's first 40 s before most of the audio's packets. After the audio's last
  // packet, about 0.9 MB into the file, 41 s of video alone follow in about 2.8 MB.
  private static synchronized Path countedAudioEndsLongBeforeNoisyProfile5VideoSource()
      throws Exception {
    return buildFixtureOnce(
        rpuLayoutSources.resolve("counted-audio-ends-long-before-noisy-profile-5-video.mkv"),
        output -> {
          var pictures = rpuLayoutSources.resolve("noisy-pictures.hevc");
          runFfmpeg(
              List.of(
                  "-f",
                  "lavfi",
                  "-i",
                  "testsrc=size=64x36:rate=24:duration=51,noise=alls=100:allf=t+u,"
                      + "format=yuv420p10le",
                  "-c:v",
                  "libx265",
                  "-x265-params",
                  "keyint=24:min-keyint=24:bframes=0:aud=1:crf=0:log-level=error",
                  "-f",
                  "hevc"),
              pictures);
          var withRpus = rpuLayoutSources.resolve("noisy-pictures-with-rpus.hevc");
          Files.write(
              withRpus,
              withStandInRpus(Files.readAllBytes(pictures), RpuLayout.AHEAD_OF_THE_NEXT_PICTURE));
          var arguments =
              Stream.of(
                      List.of("-i", withRpus.toString()),
                      countedAudioInput(COUNTED_AUDIO_SAMPLES),
                      List.of(
                          "-map",
                          "0:v",
                          "-map",
                          "1:a",
                          "-c:v",
                          "copy",
                          "-bsf:v",
                          "setts=pts=N*1/24/TB:dts=N*1/24/TB",
                          "-c:a",
                          "flac",
                          "-sample_fmt",
                          "s32",
                          "-max_interleave_delta",
                          "0"))
                  .flatMap(List::stream)
                  .toList();
          runFfmpeg(arguments, output);
        });
  }

  // The attempt's output did not advance for longer than the stall timeout, and the reports never
  // stopped for the server's stall threshold and carried the bytes read as they grew.
  private static void assertProgressThroughAPauseLongerThanTheStallTimeout(
      CompletedExecution completion) {
    assertThat(completion.longestTimeWithoutOutput())
        .as("the longest time in which the attempt's output did not advance")
        .isGreaterThan(PACED_STALL_TIMEOUT);
    assertThat(completion.longestSilence())
        .as("the longest time without a progress report before the attempt completed")
        .isLessThan(SERVER_STALL_THRESHOLD);
    assertThat(completion.progress().stream().flatMapToLong(TimedProgress::ffmpegBytesRead))
        .as("the bytes read that the reports carry, each only once it has grown")
        .isNotEmpty()
        .doesNotHaveDuplicates()
        .isSorted();
  }

  // The attempt's output had not advanced for longer than the stall timeout when the source served
  // its last byte. The reports stopped soon after that byte, and the worker reported a failure
  // within the stall timeout and the grace period.
  private static void assertFailureWithinTheStallTimeoutOfTheSourcesLastByte(
      FailedExecution failed, PacedSourcePipes pipes) {
    assertThat(failed.failure().getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
    var stoppedAt = pipes.firstStoppedAtNanos();
    assertThat(stoppedAt).as("when a pipe served its last byte").isPresent();
    assertThat(failed.timeWithoutOutputBefore(stoppedAt.getAsLong()))
        .as("how long the attempt's output had not advanced when the source stopped")
        .isGreaterThan(PACED_STALL_TIMEOUT);
    assertThat(failed.lastProgressAfter(stoppedAt.getAsLong()))
        .as("the last progress report, counted from the source's last byte")
        .isLessThan(Duration.ofSeconds(3));
    assertThat(Duration.ofNanos(failed.failedAtNanos() - stoppedAt.getAsLong()))
        .as("the failure report, counted from the source's last byte")
        .isBetween(
            PACED_STALL_TIMEOUT.minusSeconds(1),
            PACED_STALL_TIMEOUT.plus(FFMPEG_GRACE_PERIOD).plusSeconds(3));
  }

  private static long lastAudioPacketOffset(Path source) throws Exception {
    return ffprobe(List.of("-select_streams", "a:0", "-show_entries", "packet=pos"), source)
        .lines()
        .mapToLong(Long::parseLong)
        .max()
        .orElseThrow();
  }

  // 51 s of noise in H.264 at 64x36 and 24 fps with a keyframe every 2 s, at about 90 kB a second,
  // beside the counted source's 10 s of 24-bit mono FLAC. The video stays High 4:4:4 Predictive at
  // level 1.0, as the other seekable sources' is. After the audio's last packet, about 1.1 MB into
  // the file, 41 s of video alone follow in about 3.7 MB.
  private static synchronized Path countedAudioEndsLongBeforeNoisyVideoSource() throws Exception {
    var source = seekableSources.resolve("counted-audio-ends-long-before-noisy-video.mkv");
    if (!generatedSeekableSources.contains(source)) {
      var arguments =
          Stream.of(
                  List.of(
                      "-f",
                      "lavfi",
                      "-i",
                      "testsrc=size=64x36:rate=24:duration=51,noise=alls=100:allf=t+u,"
                          + "format=yuv444p"),
                  countedAudioInput(COUNTED_AUDIO_SAMPLES),
                  List.of("-c:v", "libx264", "-g", "48", "-crf", "10"),
                  List.of("-c:a", "flac", "-sample_fmt", "s32"))
              .flatMap(List::stream)
              .toList();
      runFfmpeg(arguments, source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  /**
   * Feeds FFmpeg each of its inputs that names a file through a named pipe of its own, in place of
   * the path that its command reads, at a steady number of bytes a second, as a slow mount would
   * serve it. An input on FFmpeg's standard input, such as the copy that the encode of a profile 5
   * source's copy reads, stays as the worker feeds it.
   */
  private static final class PacedSourcePipes implements AutoCloseable {

    private static final int WRITES_PER_SECOND = 20;
    private static final String STANDARD_INPUT = "pipe:0";

    private final Path directory;
    private final int bytesPerWrite;
    private final long servedBytes;
    private final List<PacedPipe> pipes = new CopyOnWriteArrayList<>();

    private PacedSourcePipes(Path directory, int bytesPerSecond) {
      this(directory, bytesPerSecond, Long.MAX_VALUE);
    }

    // Each pipe serves this many bytes of the source and then stays open without another byte.
    private PacedSourcePipes(Path directory, int bytesPerSecond, long servedBytes) {
      this.directory = directory;
      this.bytesPerWrite = bytesPerSecond / WRITES_PER_SECOND;
      this.servedBytes = servedBytes;
    }

    // When the first pipe that served its last byte did so, on System.nanoTime.
    private OptionalLong firstStoppedAtNanos() {
      return pipes.stream().flatMapToLong(pipe -> pipe.stoppedAtNanos().stream()).min();
    }

    private ProcessLauncher feeding(ProcessLauncher launcher) {
      return (command, jobAttemptId) -> {
        var inputs =
            IntStream.range(1, command.size())
                .filter(argument -> command.get(argument - 1).equals("-i"))
                .filter(argument -> !command.get(argument).equals(STANDARD_INPUT))
                .boxed()
                .toList();
        assertThat(inputs).as("the command reads a file").isNotEmpty();
        var adjusted = new ArrayList<>(command);
        for (var input : inputs) {
          adjusted.set(input, pipeFeeding(readSource(Path.of(command.get(input)))).toString());
        }

        return launcher.launch(adjusted, jobAttemptId);
      };
    }

    private static byte[] readSource(Path source) {
      try {
        return Files.readAllBytes(source);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private Path pipeFeeding(byte[] source) {
      try {
        var path = directory.resolve("source-pipe-" + pipes.size());
        var mkfifo = new ProcessBuilder("mkfifo", path.toString()).start();
        assertThat(mkfifo.waitFor()).isZero();
        var served = Arrays.copyOf(source, (int) Math.min(source.length, servedBytes));
        pipes.add(new PacedPipe(path, served, bytesPerWrite, served.length == source.length));
        return path;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }

    @Override
    public void close() throws Exception {
      for (var pipe : pipes) {
        pipe.close();
      }
    }
  }

  /**
   * Writes a source into one named pipe at a steady pace, on a thread of its own, so that an input
   * which FFmpeg holds back delays no other input's bytes.
   */
  private static final class PacedPipe implements AutoCloseable {

    private final byte[] source;
    private final int bytesPerWrite;
    private final boolean endsTheSource;
    private final ScheduledExecutorService writer =
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
    private final FileChannel output;
    private final AtomicInteger written = new AtomicInteger();
    private final AtomicLong stoppedAtNanos = new AtomicLong();

    // Opened for reading as well as writing, the pipe opens at once on Linux, even when FFmpeg
    // never opens its end, and a write that waits on a full pipe ends when close() interrupts it.
    // A pipe that does not end the source stays open after its last byte, so its reader waits.
    private PacedPipe(Path pipe, byte[] source, int bytesPerWrite, boolean endsTheSource)
        throws IOException {
      this.source = source;
      this.bytesPerWrite = bytesPerWrite;
      this.endsTheSource = endsTheSource;
      this.output = FileChannel.open(pipe, StandardOpenOption.READ, StandardOpenOption.WRITE);
      writer.scheduleAtFixedRate(
          this::writeNext, 0, 1_000 / PacedSourcePipes.WRITES_PER_SECOND, TimeUnit.MILLISECONDS);
    }

    private void writeNext() {
      try {
        var length = Math.min(bytesPerWrite, source.length - written.get());
        var block = ByteBuffer.wrap(source, written.getAndAdd(length), length);
        while (block.hasRemaining()) {
          output.write(block);
        }

        if (written.get() < source.length) {
          return;
        }

        stoppedAtNanos.set(System.nanoTime());
        writer.shutdown();
        if (endsTheSource) {
          output.close();
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private OptionalLong stoppedAtNanos() {
      var stoppedAt = stoppedAtNanos.get();
      if (stoppedAt == 0) {
        return OptionalLong.empty();
      }

      return OptionalLong.of(stoppedAt);
    }

    @Override
    public void close() throws Exception {
      writer.shutdownNow();
      output.close();
      assertThat(writer.awaitTermination(5, TimeUnit.SECONDS)).as("the writer stopped").isTrue();
    }
  }

  @ParameterizedTest(name = "from segment {0}")
  @ValueSource(ints = {0, 11})
  @DisplayName(
      "Should complete reporting each stream's end and no early end when an encode holds the last"
          + " frame of video that ends before the audio it pads")
  void shouldCompleteReportingEachStreamsEndAndNoEarlyEndWhenAnEncodeHoldsAndPadsToTheEnd(
      int startSequenceNumber) throws Exception {
    var source = videoEndsBeforeAudioSource();
    var job = videoEndsBeforeAudioJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    paddedTo(job, VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().hasSourceEndedEarly()).isFalse();
    assertThat(completion.report().getStreamEndsList())
        .containsExactlyInAnyOrderElementsOf(VIDEO_ENDS_BEFORE_AUDIO_STREAM_ENDS);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should report the source's own stream ends and early end when the source's metadata carries"
          + " text shaped like the framecrc of its streams")
  void shouldReportTheSourcesOwnStreamEndsWhenItsMetadataCarriesFramecrcShapedText(
      TranscodeMode mode) throws Exception {
    var source = videoEndsBeforeAudioSourceWithFramecrcShapedMetadata();
    var job = videoEndsBeforeAudioJob(source, mode);
    job.getExecutionBuilder().setStartSequenceNumber(11);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().getStreamEndsList())
        .containsExactlyInAnyOrderElementsOf(VIDEO_ENDS_BEFORE_AUDIO_STREAM_ENDS);
    assertThat(completion.report().getSourceEndedEarly())
        .isEqualTo(
            SourceEndedEarly.newBuilder()
                .setLastSegmentWithSourceMedia(VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT)
                .addStreamIndexesWithMediaAfterLastSegment(VIDEO_ENDS_BEFORE_AUDIO_AUDIO_INDEX)
                .build());
  }

  // A held encode reads its audio from a second input, whose copy of the video to FFmpeg's null
  // muxer is one more output whose metadata FFmpeg would write among the framecrc.
  @Test
  @DisplayName(
      "Should report each stream's end and no early end when an encode holds the last frame and"
          + " the source's metadata carries text shaped like the framecrc of its streams")
  void shouldReportEachStreamsEndWhenAHeldEncodesSourceMetadataCarriesFramecrcShapedText()
      throws Exception {
    var source = videoEndsBeforeAudioSourceWithFramecrcShapedMetadata();
    var job = videoEndsBeforeAudioJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    paddedTo(job, VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getExecutionBuilder().setStartSequenceNumber(11);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.report().hasSourceEndedEarly()).isFalse();
    assertThat(completion.report().getStreamEndsList())
        .containsExactlyInAnyOrderElementsOf(VIDEO_ENDS_BEFORE_AUDIO_STREAM_ENDS);
  }

  // Segment 12, from 72 s, lies wholly after the source's audio turns from mono to stereo at 70 s,
  // where its left channel plays 440 Hz and its right 880 Hz.
  @Test
  @DisplayName(
      "Should keep the stereo channels apart after the source's audio turns from mono to stereo"
          + " when an encode from the start holds the last frame of video that ends before the"
          + " audio")
  void shouldKeepTheStereoChannelsApartAfterTheSourcesAudioTurnsFromMonoToStereoWhenAnEncodeHolds()
      throws Exception {
    var source = videoEndsBeforeAudioThatTurnsFromMonoToStereoSource();
    var job = videoEndsBeforeAudioJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder()
        .getAdvertisedEndBuilder()
        .setSeconds(VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT * 6L);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    var samples =
        ByteBuffer.wrap(decodedAudio(uploads.contentOf(List.of("init.mp4", segmentName(12)))))
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer();
    assertThat(
            IntStream.range(0, samples.limit() / 2)
                .map(frame -> Math.abs(samples.get(2 * frame) - samples.get(2 * frame + 1)))
                .max()
                .orElseThrow())
        .as("the widest difference between segment 12's left and right samples")
        .isGreaterThan(1_000);
  }

  // An encode that holds the last frame reads its audio from a second input and filters it in a
  // graph of its own; its audio must not change for that. The encoder's input must reach that
  // graph: FFmpeg downmixes integer samples with a gain that keeps them from clipping, rounds a
  // resampler's output to integers, and gives a source whose layout changes the layout it started
  // with.
  @ParameterizedTest(name = "{0}")
  @MethodSource("heldAudioCases")
  @DisplayName(
      "Should encode the same audio as an encode that holds no frame when an encode holds the last"
          + " frame")
  void shouldEncodeTheSameAudioAsAnEncodeThatHoldsNoFrameWhenAnEncodeHoldsTheLastFrame(
      HeldAudioCase heldAudio) throws Throwable {
    var source = heldAudio.source().get();
    var held = heldAudio.job(source);
    held.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);

    var heldUploads = execute(engine(softwareCapabilities()), source.getParent(), held.build());
    var uploads =
        execute(engine(softwareCapabilities()), source.getParent(), heldAudio.job(source).build());

    assertThat(decodedAudio(heldUploads.contentOf(heldUploads.names())))
        .as("the held encode's decoded audio")
        .isNotEmpty()
        .isEqualTo(decodedAudio(uploads.contentOf(uploads.names())));
  }

  static Stream<HeldAudioCase> heldAudioCases() {
    return Stream.of(
        HeldAudioCase.builder()
            .name("16-bit 5.1 FLAC at 96 kHz downmixed to stereo AC-3")
            .source(WorkerMediaSmokeTest::integerSurroundFlacSource)
            .segmentCount(2)
            .codec("ac3")
            .channels(2)
            .build(),
        HeldAudioCase.builder()
            .name("16-bit stereo FLAC at 96 kHz near full scale, in named stereo AC-3")
            .source(WorkerMediaSmokeTest::loudIntegerStereoFlacSource)
            .segmentCount(2)
            .codec("ac3")
            .channels(2)
            .layout(Optional.of(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO))
            .build(),
        HeldAudioCase.builder()
            .name("AC-3 that turns from mono to stereo, as stereo ALAC")
            .source(WorkerMediaSmokeTest::monoThenStereoSource)
            .segmentCount(2)
            .codec("alac")
            .channels(2)
            .build(),
        HeldAudioCase.builder()
            .name("AC-3 that turns from mono to stereo, as four channels of AC-3")
            .source(WorkerMediaSmokeTest::monoThenStereoSource)
            .segmentCount(2)
            .codec("ac3")
            .channels(4)
            .build(),
        HeldAudioCase.builder()
            .name("loud 5.1 AC-3 downmixed to stereo ALAC")
            .source(WorkerMediaSmokeTest::loudSurroundAc3Source)
            .segmentCount(2)
            .codec("alac")
            .channels(2)
            .build(),
        HeldAudioCase.builder()
            .name("16-bit 7.1(wide) FLAC as eight channels of ALAC")
            .source(WorkerMediaSmokeTest::wideSevenPointOneFlacSource)
            .segmentCount(2)
            .codec("alac")
            .channels(8)
            .build());
  }

  // A source, and the audio that a job encodes from it over this many 6 s segments.
  @Builder
  private record HeldAudioCase(
      String name,
      ThrowingSupplier<Path> source,
      int segmentCount,
      String codec,
      int channels,
      Optional<AudioChannelLayout> layout) {

    HeldAudioCase {
      layout = layout == null ? Optional.empty() : layout;
    }

    VariantJob.Builder job(Path source) {
      var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
      job.getExecutionBuilder().setMediaSegmentCount(segmentCount);
      job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(segmentCount * 6L);
      var audio =
          job.getDecisionBuilder()
              .getAudioBuilder()
              .setCodec(codec)
              .setChannels(channels)
              .setBitrateBitsPerSecond(192_000);
      layout.ifPresent(audio::setChannelLayout);
      return job;
    }

    @Override
    public String toString() {
      return name;
    }
  }

  // FFmpeg encodes -ac 4 in AC-3 as quad(side), the first four-channel layout its encoder lists,
  // where the source's side channels play 700 Hz on the left and 900 Hz on the right.
  @Test
  @DisplayName(
      "Should keep the side channels apart when an encode holds the last frame and encodes four"
          + " channels of quad(side) audio in AC-3")
  void shouldKeepTheSideChannelsApartWhenAnEncodeHoldsAndEncodesFourChannelsOfQuadSideInAc3()
      throws Exception {
    var source = videoEndsBeforeQuadSideAudioSource();
    var job = videoEndsBeforeAudioJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder()
        .getAdvertisedEndBuilder()
        .setSeconds(VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT * 6L);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("ac3")
        .setChannels(4)
        .setBitrateBitsPerSecond(384_000);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    var samples =
        ByteBuffer.wrap(decodedAudio(uploads.contentOf(List.of("init.mp4", segmentName(12)))))
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer();
    assertThat(
            IntStream.range(0, samples.limit() / 4)
                .map(frame -> Math.abs(samples.get(4 * frame + 2) - samples.get(4 * frame + 3)))
                .max()
                .orElseThrow())
        .as("the widest difference between segment 12's side left and side right samples")
        .isGreaterThan(1_000);
  }

  // The source's last frame starts at 5.983 s, inside segment 0, but FFmpeg's conversion to 24 fps
  // can place the output's last frame at 6 s, inside segment 1.
  @Test
  @DisplayName(
      "Should report the last uploaded segment as the last with source media when an encode's"
          + " frame-rate conversion moves the source's last frame into the next segment")
  void shouldReportTheLastUploadedSegmentWhenFrameRateConversionMovesTheLastFrameIntoTheNext()
      throws Exception {
    var source = sixtyFramesPerSecondEndingBeforeABoundarySource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder().setMediaSegmentCount(3);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    var lastUploaded =
        completion.uploads().names().stream()
            .filter(name -> name.startsWith("segment"))
            .map(name -> Integer.parseInt(name.substring("segment".length(), name.indexOf('.'))))
            .max(Comparator.naturalOrder())
            .orElseThrow();
    assertThat(completion.report().getSourceEndedEarly().getLastSegmentWithSourceMedia())
        .isEqualTo(lastUploaded);
    assertThat(
            completion
                .report()
                .getSourceEndedEarly()
                .getStreamIndexesWithMediaAfterLastSegmentList())
        .as("the audio runs on to 15 s, past every uploaded segment")
        .containsExactly(1);
  }

  // The truncated source's index promises 90 s, its data holds less, and its probe would say 90 s.
  @Test
  @DisplayName(
      "Should upload every advertised segment and report the segment where the source's data ends"
          + " when an encode holds and pads a source truncated before its index's end")
  void shouldUploadEverySegmentAndReportWhereTheDataEndsWhenAnEncodeHoldsAndPadsATruncatedSource()
      throws Exception {
    var source = truncatedSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    paddedTo(job, TRUNCATED_SOURCE_INDEXED_SEGMENT_COUNT);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.uploads().names())
        .containsExactlyElementsOf(uploadNames(TRUNCATED_SOURCE_INDEXED_SEGMENT_COUNT));
    var report = completion.report();
    var lastSegment = report.getSourceEndedEarly().getLastSegmentWithSourceMedia();
    assertThat(report.getSourceEndedEarly().getStreamIndexesWithMediaAfterLastSegmentList())
        .as("a held encode carries every source sample")
        .isEmpty();
    assertThat(lastSegment).isBetween(1, TRUNCATED_SOURCE_INDEXED_SEGMENT_COUNT - 2);
    assertThat(report.getStreamEndsList())
        .extracting(SourceStreamEnd::getStreamIndex)
        .containsExactlyInAnyOrder(0, 1);
    var latestEnd =
        report.getStreamEndsList().stream()
            .map(
                end ->
                    Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()))
            .max(Comparator.naturalOrder())
            .orElseThrow();
    assertThat(latestEnd)
        .as("the end of the last source sample, which starts inside segment %d", lastSegment)
        .isGreaterThan(Duration.ofSeconds(lastSegment * 6L))
        .isLessThanOrEqualTo(Duration.ofSeconds((lastSegment + 1) * 6L).plus(ONE_FRAME_AT_24_FPS));
  }

  // Before an index-less source's keyframe scan finishes, the server sends an attempt from
  // segment 4 the keyframe search time 23.5 s, past the video's end at 20 s. The source's last GOP
  // runs from 10 s to that end, so the worker reads from the keyframe at 8 s.
  @Test
  @DisplayName(
      "Should hold the video's last picture in every segment of the attempt when a held encode of a"
          + " source without an index searches for its keyframe past the video's end")
  void shouldHoldTheLastPictureInEverySegmentWhenAHeldEncodeSearchesPastTheVideosEnd()
      throws Exception {
    var source = longFinalGopTransportStreamSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    paddedTo(job, LONG_FINAL_GOP_SEGMENT_COUNT);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getExecutionBuilder().setStartSequenceNumber(4);

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.uploads().names())
        .containsExactly("init.mp4", "segment4.m4s", "segment5.m4s", "segment6.m4s");
    for (var name : List.of("segment4.m4s", "segment5.m4s", "segment6.m4s")) {
      assertThat(packetsOf(completion.uploads(), name).stream().filter(Packet::isVideo))
          .as("the held pictures of %s, 6 s at 24 fps", name)
          .hasSize(144);
    }

    assertThat(completion.report().getStreamEndsList())
        .filteredOn(end -> end.getStreamIndex() == 0)
        .extracting(
            end -> Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()))
        .as("the video's 20 s, which start 21 ms in, after the AAC priming")
        .singleElement(InstanceOfAssertFactories.DURATION)
        .isBetween(Duration.ofSeconds(20), Duration.ofSeconds(20).plus(ONE_FRAME_AT_24_FPS));
  }

  // 20 s of H.264 at 64x36 and 24 fps with IDR keyframes at 0, 2, 4, 6, 8 and 10 s only, and a
  // 440 Hz tone for 40 s, in MPEG-TS, which carries no index.
  private static synchronized Path longFinalGopTransportStreamSource() throws Exception {
    var source = seekableSources.resolve("long-final-gop.ts");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=20",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=48000:duration=40",
              "-c:v",
              "libx264",
              "-g",
              "1000",
              "-keyint_min",
              "1000",
              "-sc_threshold",
              "0",
              "-forced-idr",
              "1",
              "-force_key_frames",
              "0,2,4,6,8,10",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // With no audio frame to read, the mp4 muxer cannot write the AC-3 or E-AC-3 sample entry: FFmpeg
  // logs that it cannot write the moov before the first packet, writes the moov's header with no
  // size, and still exits 0. The framecrc shows that the attempt read no audio sample from its
  // first segment's start, at 30 s.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"ac3", "eac3"})
  @DisplayName(
      "Should fail the attempt as a stream without samples, naming the audio's stream and the first"
          + " segment's start, and upload nothing when an attempt that encodes AC-3 or E-AC-3 audio"
          + " starts after the audio's end")
  void shouldFailAsAStreamWithoutSamplesAndUploadNothingWhenAnAc3AttemptStartsAfterTheAudiosEnd(
      String codec) throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getExecutionBuilder()
        .setMediaSegmentCount(AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT)
        .setStartSequenceNumber(AFTER_THE_AUDIOS_END_SEQUENCE_NUMBER);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec(codec)
        .setChannels(2)
        .setBitrateBitsPerSecond(192_000);

    var failure =
        executeExpectingFailure(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(failure.failure().getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES);
    assertThat(failure.failure().getStreamsWithoutSamplesList())
        .containsExactly(streamWithoutSamples(1, Duration.ofSeconds(30)));
    assertThat(failure.uploads().names()).isEmpty();
  }

  @ParameterizedTest(name = "{0} from segment {2}")
  @MethodSource({
    "videoEndsBeforeAudioSourcesAndStarts",
    "halfAnHourOfAudioFromTheFirstSegmentAfterTheVideosEnd"
  })
  @DisplayName(
      "Should upload every advertised segment, each opening at a keyframe with one period of"
          + " video and only its own interval's audio, when an encode holds the last frame of video"
          + " that ends before the audio")
  void shouldUploadEveryAdvertisedSegmentWhenAnEncodeHoldsTheLastFrameOfVideoThatEndsBeforeAudio(
      ThrowingSupplier<Path> sourceOf, int segmentCount, int startSequenceNumber) throws Throwable {
    var source = sourceOf.get();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    paddedTo(job, segmentCount);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names())
        .containsExactlyElementsOf(
            uploadNames(segmentCount).stream()
                .filter(
                    name -> !name.startsWith("segment") || numberOf(name) >= startSequenceNumber)
                .toList());
    for (var number = startSequenceNumber; number < segmentCount; number++) {
      var movie = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", segmentName(number))));
      var video = movie.samplesOf(movie.videoTrack());
      assertThat(video).as("segment %d's video", number).hasSize(FRAMES_IN_A_PERIOD);
      assertThat(video.getFirst().isSync()).as("segment %d opens at a keyframe", number).isTrue();
      var interval = AudioInterval.ofDeliveredSegment(number, SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS);
      var audio = movie.samplesOf(movie.audioTrack());
      assertThat(audio)
          .as("segment %d's audio starts inside its interval", number)
          .isNotEmpty()
          .allMatch(sample -> interval.holds(sample.presentationTime()));
      if (number > VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT) {
        assertThat(audio.stream().mapToLong(Mp4Samples.Sample::duration).sum())
            .as("segment %d holds one period of audio", number)
            .isGreaterThan(SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS - LONGEST_AUDIO_FRAME_TICKS)
            .isLessThanOrEqualTo(SEEKABLE_SOURCE_AUDIO_PERIOD_TICKS + LONGEST_AUDIO_FRAME_TICKS);
      }
    }
  }

  static Stream<Arguments> videoEndsBeforeAudioSourcesAndStarts() {
    return Stream.of(
            Arguments.of(
                Named.<ThrowingSupplier<Path>>of(
                    "84 s of stereo AAC", WorkerMediaSmokeTest::videoEndsBeforeAudioSource),
                VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT),
            Arguments.of(
                Named.<ThrowingSupplier<Path>>of(
                    "84 s of AC-3 that turns from stereo to 5.1 after the video's end",
                    WorkerMediaSmokeTest::videoEndsBeforeAudioThatChangesLayoutSource),
                VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT),
            Arguments.of(
                Named.<ThrowingSupplier<Path>>of(
                    "300 s of 5.1 AC-3",
                    () -> videoEndsEarlyInItsAudioSource(FIVE_MINUTE_AUDIO_SECONDS)),
                FIVE_MINUTE_AUDIO_SEGMENT_COUNT))
        .flatMap(
            source ->
                Stream.of(
                        0,
                        VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT,
                        VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + 1)
                    .map(start -> Arguments.of(source.get()[0], source.get()[1], start)));
  }

  // One start only: an attempt from any start encodes the audio to its end and holds the last
  // frame through the same 283 segments after the video's end.
  static Stream<Arguments> halfAnHourOfAudioFromTheFirstSegmentAfterTheVideosEnd() {
    return Stream.of(
        Arguments.of(
            Named.<ThrowingSupplier<Path>>of(
                "1,764 s of 5.1 AC-3",
                () -> videoEndsEarlyInItsAudioSource(HALF_HOUR_AUDIO_SECONDS)),
            HALF_HOUR_AUDIO_SEGMENT_COUNT,
            VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + 1));
  }

  // The first segment after the video's end needs one period of held pictures and of audio, so it
  // must not wait for the downmix of the 228 s of audio after it. What FFmpeg had written when
  // that segment's upload started shows how far past it FFmpeg had encoded the audio.
  @Test
  @DisplayName(
      "Should upload the first segment after the video's end before encoding the audio after it"
          + " when an encode holds the last frame and downmixes five minutes of 5.1 audio")
  void shouldUploadTheFirstSegmentAfterTheVideosEndBeforeEncodingTheAudioAfterItWhenAHoldRuns()
      throws Exception {
    var source = videoEndsEarlyInItsAudioSource(FIVE_MINUTE_AUDIO_SECONDS);
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    paddedTo(job, FIVE_MINUTE_AUDIO_SEGMENT_COUNT);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    var firstSegmentAfterTheVideo = VIDEO_ENDS_BEFORE_AUDIO_LAST_VIDEO_SEGMENT + 1;
    job.getExecutionBuilder().setStartSequenceNumber(firstSegmentAfterTheVideo);
    var segment = segmentName(firstSegmentAfterTheVideo);
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());
    var attempt = fromProto(job.getJobAttemptId());
    var writtenWhenTheUploadStarted = new AtomicReference<byte[]>();

    var completion =
        executeToCompletion(
            engine(softwareCapabilities(), launcher),
            source.getParent(),
            job.build(),
            name -> {
              if (name.equals(segment)) {
                writtenWhenTheUploadStarted.compareAndSet(null, launcher.outputOf(attempt));
              }
            });

    assertThat(completion.uploads().names()).contains(segment);
    var written = Mp4Samples.read(wholeFragmentsOf(writtenWhenTheUploadStarted.get()));
    assertThat(written.samplesOf(written.audioTrack()))
        .as("the audio FFmpeg had written when %s's upload started", segment)
        .isNotEmpty();
    assertThat(written.latestSampleEnd())
        .as("how far FFmpeg had written when %s's upload started; the audio ends at 300 s", segment)
        .isGreaterThan(Duration.ofSeconds(6L * firstSegmentAfterTheVideo))
        .isLessThan(HALF_OF_THE_FIVE_MINUTE_AUDIO);
  }

  // The output's boxes up to the end of its last whole mdat, so that a snapshot taken while FFmpeg
  // writes reads as whole fragments.
  private static byte[] wholeFragmentsOf(byte[] output) {
    var buffer = ByteBuffer.wrap(output);
    var end = 0;
    var start = 0;
    while (start + 8 <= output.length && start + buffer.getInt(start) <= output.length) {
      if (new String(output, start + 4, 4, StandardCharsets.US_ASCII).equals("mdat")) {
        end = start + buffer.getInt(start);
      }

      start += buffer.getInt(start);
    }

    return Arrays.copyOf(output, end);
  }

  @Test
  @DisplayName(
      "Should write no held picture and no padded audio frame that starts at or after the"
          + " advertised end when it lies inside the last segment and the source's frame rate"
          + " differs from the output's")
  void shouldWriteNoPaddedMediaAtOrAfterTheAdvertisedEndWhenItLiesInsideTheLastSegment()
      throws Exception {
    var source = thirtyFramesPerSecondSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    paddedTo(job, THIRTY_FPS_SOURCE_SEGMENT_COUNT);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getExecutionBuilder()
        .getAdvertisedEndBuilder()
        .setSeconds(INSIDE_THE_LAST_SEGMENT.getSeconds())
        .setNanos(INSIDE_THE_LAST_SEGMENT.getNano());

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    var movie = Mp4Samples.read(uploads.contentOf(uploads.names()));
    var advertisedEndTicks = INSIDE_THE_LAST_SEGMENT.toMillis() * 48;
    assertThat(movie.samplesOf(movie.videoTrack()))
        .as("one picture for each slot of the 24 fps grid that starts before 15.01 s")
        .hasSize(361);
    assertThat(movie.samplesOf(movie.audioTrack()))
        .as("the padded audio frames up to the advertised end, the last one whole")
        .allMatch(sample -> sample.presentationTime() < advertisedEndTicks)
        .anyMatch(sample -> sample.presentationTime() + sample.duration() >= advertisedEndTicks);
  }

  @ParameterizedTest(name = "{0} in {1}")
  @MethodSource("paddedCodecsAndModes")
  @DisplayName(
      "Should write an initialization segment byte-identical to the normal attempt's and every"
          + " advertised segment when an attempt that pads its audio starts after the audio's end")
  void shouldWriteTheNormalAttemptsInitializationSegmentWhenAPaddedAttemptStartsAfterTheAudiosEnd(
      String codec, TranscodeMode mode) throws Exception {
    var source = audioEndsLongBeforeVideoSource();
    var normal = audioEndsLongBeforeVideoPaddedJob(source, mode, codec);
    var silenceOnly = audioEndsLongBeforeVideoPaddedJob(source, mode, codec);
    silenceOnly.getExecutionBuilder().setStartSequenceNumber(AFTER_THE_AUDIOS_END_SEQUENCE_NUMBER);

    var normalUploads = execute(engine(softwareCapabilities()), source.getParent(), normal.build());
    var silenceOnlyUploads =
        execute(engine(softwareCapabilities()), source.getParent(), silenceOnly.build());

    assertThat(silenceOnlyUploads.segments())
        .containsEntry("init.mp4", normalUploads.segments().get("init.mp4"));
    assertThat(silenceOnlyUploads.names())
        .containsExactlyElementsOf(
            uploadNames(AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT).stream()
                .filter(
                    name ->
                        !name.startsWith("segment")
                            || numberOf(name) >= AFTER_THE_AUDIOS_END_SEQUENCE_NUMBER)
                .toList());
  }

  // The audio ends at 10 s, and each attempt seeks to 12 s: one that copies the video seeks to
  // its first segment's start, and one that encodes it one 6 s period earlier and holds the last
  // frame past the video's end at 18 s. Neither reads a source sample.
  @ParameterizedTest(name = "{0} from segment {2} of {1}")
  @CsvSource({"TRANSCODE_MODE_AUDIO_TRANSCODE, 3, 2", "TRANSCODE_MODE_FULL_TRANSCODE, 4, 3"})
  @DisplayName(
      "Should write the normal attempt's initialization segment and padded audio up to the"
          + " advertised end when a padded downmix to a named layout starts after the audio's end")
  void shouldWriteTheNormalAttemptsInitializationSegmentWhenAPaddedNamedDownmixStartsAfterTheEnd(
      TranscodeMode mode, int segmentCount, int startSequenceNumber) throws Exception {
    var source = surroundAudioEndsBeforeVideoSource();
    var normal = surroundAudioEndsBeforeVideoNamedStereoJob(source, mode);
    paddedTo(normal, segmentCount);
    var silenceOnly = surroundAudioEndsBeforeVideoNamedStereoJob(source, mode);
    paddedTo(silenceOnly, segmentCount);
    silenceOnly.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);

    var normalUploads = execute(engine(softwareCapabilities()), source.getParent(), normal.build());
    var silenceOnlyUploads =
        execute(engine(softwareCapabilities()), source.getParent(), silenceOnly.build());

    assertThat(silenceOnlyUploads.segments())
        .containsEntry("init.mp4", normalUploads.segments().get("init.mp4"));
    assertThat(silenceOnlyUploads.names())
        .containsExactlyElementsOf(
            uploadNames(segmentCount).stream()
                .filter(
                    name -> !name.startsWith("segment") || numberOf(name) >= startSequenceNumber)
                .toList());
    var movie = Mp4Samples.read(silenceOnlyUploads.contentOf(silenceOnlyUploads.names()));
    var audio = movie.samplesOf(movie.audioTrack());
    var firstSegmentStartTicks = startSequenceNumber * 6L * 48_000;
    var advertisedEndTicks = segmentCount * 6L * 48_000;
    assertThat(audio.getFirst().presentationTime())
        .as("the first padded AAC frame at 48 kHz, within a frame of the first segment's start")
        .isBetween(firstSegmentStartTicks, firstSegmentStartTicks + 1023);
    assertThat(audio)
        .as("the padded AAC frames up to the advertised end, the last one whole")
        .allMatch(sample -> sample.presentationTime() < advertisedEndTicks)
        .anyMatch(sample -> sample.presentationTime() + sample.duration() >= advertisedEndTicks);
  }

  static Stream<Arguments> paddedCodecsAndModes() {
    return Stream.of("aac", "ac3", "eac3")
        .flatMap(
            codec ->
                Stream.of(
                        TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE,
                        TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
                    .map(mode -> Arguments.of(codec, mode)));
  }

  @Test
  @DisplayName(
      "Should decode to every source sample unchanged and in place, then only digital silence up to"
          + " the advertised end, when a lossless encode pads audio that ends early")
  void shouldDecodeToEverySourceSampleThenOnlySilenceWhenALosslessEncodePadsAudioThatEndsEarly()
      throws Exception {
    var source = flacAudioEndsBeforeVideoSource();
    var padded = flacAudioEndsBeforeVideoJob(source);
    paddedTo(padded, FLAC_SOURCE_SEGMENT_COUNT);
    var unpadded = flacAudioEndsBeforeVideoJob(source);

    var paddedUploads = execute(engine(softwareCapabilities()), source.getParent(), padded.build());
    var unpaddedUploads =
        execute(engine(softwareCapabilities()), source.getParent(), unpadded.build());

    var sourceSamples = decodedAudio(Files.readAllBytes(source));
    var unpaddedSamples = decodedAudio(unpaddedUploads.contentOf(unpaddedUploads.names()));
    assertThat(unpaddedSamples).as("the unpadded encode").isEqualTo(sourceSamples);
    assertSourceSamplesThenSilenceToTheAdvertisedEnd(
        decodedAudio(paddedUploads.contentOf(paddedUploads.names())), sourceSamples);
  }

  // The job names the second of two FLAC tracks, which ends at 10 s. The first runs to the video's
  // end at another pitch, so a padded encode of the first would hold no silence.
  @Test
  @DisplayName(
      "Should decode to every sample of the audio stream that the job names, then only digital"
          + " silence up to the advertised end, when a lossless encode pads the second audio stream")
  void shouldDecodeToEverySampleOfTheNamedStreamThenOnlySilenceWhenALosslessEncodePadsTheSecond()
      throws Exception {
    var source = flacSecondAudioEndsBeforeVideoSource();
    var job = flacAudioEndsBeforeVideoJob(source);
    job.getDecisionBuilder().getAudioBuilder().setStreamIndex(2);
    paddedTo(job, FLAC_SOURCE_SEGMENT_COUNT);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertSourceSamplesThenSilenceToTheAdvertisedEnd(
        decodedAudio(uploads.contentOf(uploads.names())), decodedAudio(source, "0:2"));
  }

  private static void assertSourceSamplesThenSilenceToTheAdvertisedEnd(
      byte[] paddedSamples, byte[] sourceSamples) {
    var advertisedEndBytes = FLAC_SOURCE_SEGMENT_COUNT * 6 * FLAC_SOURCE_SAMPLE_RATE * 2;
    assertThat(Arrays.copyOf(paddedSamples, sourceSamples.length))
        .as("the padded encode up to the source's end")
        .isEqualTo(sourceSamples);
    assertThat(Arrays.copyOfRange(paddedSamples, sourceSamples.length, paddedSamples.length))
        .as("the padded encode after the source's end")
        .isNotEmpty()
        .containsOnly((byte) 0);
    assertThat(paddedSamples.length)
        .isGreaterThanOrEqualTo(advertisedEndBytes)
        .isLessThanOrEqualTo(advertisedEndBytes + FLAC_SAMPLES_PAST_THE_END_AT_MOST * 2);
  }

  // The encoder takes 48 kHz stereo floats, so FFmpeg resamples and downmixes the 96 kHz 16-bit 5.1
  // source. AC-3 codes the same frames from the same input, so the padded encode's frames before
  // the source's end show that its encoder read the same samples there.
  @Test
  @DisplayName(
      "Should write the unpadded encode's audio frames up to the source's end when a padded encode"
          + " resamples and downmixes the audio")
  void shouldWriteTheUnpaddedEncodesAudioFramesWhenAPaddedEncodeResamplesAndDownmixesTheAudio()
      throws Exception {
    var source = surroundAudioEndsBeforeVideoSource();
    var padded = surroundAudioEndsBeforeVideoJob(source);
    paddedTo(padded, FLAC_SOURCE_SEGMENT_COUNT);
    var unpadded = surroundAudioEndsBeforeVideoJob(source);

    var paddedUploads = execute(engine(softwareCapabilities()), source.getParent(), padded.build());
    var unpaddedUploads =
        execute(engine(softwareCapabilities()), source.getParent(), unpadded.build());

    var paddedAudio = audioPacketsOf(paddedUploads);
    var unpaddedAudio = audioPacketsOf(unpaddedUploads);
    assertThat(paddedAudio).hasSizeGreaterThan(unpaddedAudio.size());
    assertThat(paddedAudio.subList(0, unpaddedAudio.size()))
        .isNotEmpty()
        .containsExactlyElementsOf(unpaddedAudio);
  }

  static Stream<Arguments> sourceContainersModesAndStarts() {
    return sourceContainersAndModes()
        .flatMap(
            arguments ->
                Stream.of(0, REPLACEMENT_START_SEQUENCE_NUMBER)
                    .map(start -> Arguments.of(arguments.get()[0], arguments.get()[1], start)));
  }

  private SeekableSourceRun runSeekableSourceJob(
      String container, TranscodeMode mode, int startSequenceNumber) throws Exception {
    var source = seekableSource(container);
    var job = seekableSourceJob(source, mode);
    job.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);
    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());

    var uploads =
        execute(engine(softwareCapabilities(), launcher), source.getParent(), job.build());

    return new SeekableSourceRun(uploads, launcher.outputOf(fromProto(job.getJobAttemptId())));
  }

  static Stream<Arguments> sourceContainersAndModes() {
    return Stream.of("mp4", "mkv", "ts")
        .flatMap(
            container ->
                Stream.of(
                        TranscodeMode.TRANSCODE_MODE_REMUX,
                        TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE,
                        TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE,
                        TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
                    .map(mode -> Arguments.of(container, mode)));
  }

  private static VariantJob.Builder seekableSourceJob(Path source, TranscodeMode mode) {
    var job = variantJobBuilder(mode);
    withVideo(job, h264VideoFor(mode, SEEKABLE_SOURCE));
    job.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(audioModeOf(mode))
        .setCodec("aac")
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000);
    job.getVariantBuilder().setWidth(64).setHeight(36).setBitrateBitsPerSecond(100_000);
    job.getExecutionBuilder().setMediaSegmentCount(SEEKABLE_SOURCE_SEGMENT_COUNT);
    return job;
  }

  private static AudioMode audioModeOf(TranscodeMode mode) {
    return switch (mode) {
      case TRANSCODE_MODE_REMUX, TRANSCODE_MODE_VIDEO_TRANSCODE -> AudioMode.AUDIO_MODE_COPY;
      default -> AudioMode.AUDIO_MODE_TRANSCODE;
    };
  }

  // The server lists a copy's starts as its opening keyframes' ticks in the source's time base,
  // here 0 s, 10 s, 20 s and 30 s, so each segment spans several 3 s slots. Segment 0 starts at 0
  // and opens at the source's first keyframe, which AAC priming can place after 0.
  @ParameterizedTest(name = "from segment {0}")
  @ValueSource(ints = {0, 2})
  @DisplayName(
      "Should upload every listed segment, each opening at its listed keyframe with only its listed"
          + " interval's audio, when a copy's keyframes lie 10 s apart on 3 s slots")
  void
      shouldUploadEveryListedSegmentOpeningAtItsListedKeyframeWhenACopysKeyframesLieTenSecondsApart(
          int startSequenceNumber) throws Exception {
    var source = tenSecondKeyframeSource();
    var timeBase = videoTimeBase(source);
    var starts = exactStarts(source);
    assertThat(starts).as("the source's keyframes 10 s apart open four segments").hasSize(4);
    var times = starts.stream().map(timeBase::times).toList();
    var openings =
        Stream.concat(Stream.of(timeBase.times(keyframeTicks(source)[0])), times.stream().skip(1))
            .toList();
    var job = exactStartJob(source, TranscodeMode.TRANSCODE_MODE_REMUX, starts);
    job.getDecisionBuilder().getAudioBuilder().setMode(AudioMode.AUDIO_MODE_COPY);
    job.getExecutionBuilder()
        .setSegmentStartTimeBase(
            Fraction.newBuilder()
                .setNumerator(timeBase.numerator().intValueExact())
                .setDenominator(timeBase.denominator().intValueExact()))
        .setStartSequenceNumber(startSequenceNumber);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names())
        .containsExactlyElementsOf(
            uploadNames(starts.size()).stream()
                .filter(
                    name -> !name.startsWith("segment") || numberOf(name) >= startSequenceNumber)
                .toList());
    for (var number = startSequenceNumber; number < starts.size(); number++) {
      assertThat(firstVideoSampleOf(uploads, number))
          .as("segment %d opens at its keyframe", number)
          .isEqualTo(openings.get(number));
      assertAudioStartsInsideItsExactInterval(uploads, number, times);
    }
  }

  @ParameterizedTest(name = "from segment {0}")
  @ValueSource(ints = {0, 2})
  @DisplayName(
      "Should upload every listed segment, each opening at a keyframe on its listed start and"
          + " keeping the encoder's other keyframes inside it, when an encode's job merges 3 s"
          + " slots between source keyframes 10 s apart")
  void shouldUploadEveryListedSegmentOpeningAtItsListedStartWhenAnEncodesJobMergesSlots(
      int startSequenceNumber) throws Exception {
    var source = tenSecondKeyframeSource();
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(SLOT_SECONDS)
        .setMediaSegmentCount(TEN_SECOND_KEYFRAME_SEGMENT_STARTS.size())
        .addAllSegmentStartTicks(tenSecondKeyframeSegmentStartSeconds())
        .setSegmentStartTimeBase(WHOLE_SECONDS)
        .setStartSequenceNumber(startSequenceNumber);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names())
        .containsExactlyElementsOf(
            uploadNames(TEN_SECOND_KEYFRAME_SEGMENT_STARTS.size()).stream()
                .filter(
                    name -> !name.startsWith("segment") || numberOf(name) >= startSequenceNumber)
                .toList());
    // Unless the muxer writes negative composition offsets, it can shift presentation times by up
    // to libx264's reordering delay of two frames; FFmpeg releases differ in what they write.
    for (var number = startSequenceNumber;
        number < TEN_SECOND_KEYFRAME_SEGMENT_STARTS.size();
        number++) {
      var movie = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", segmentName(number))));
      var timescale = movie.videoTrack().timescale();
      var reorderingDelay = 2 * timescale / 24;
      var listed = listedInterval(number, timescale);
      var video = movie.samplesOf(movie.videoTrack());
      assertThat(video.getFirst().isSync()).as("segment %d opens at a keyframe", number).isTrue();
      assertThat(video.getFirst().presentationTime())
          .as("segment %d opens on its listed start", number)
          .isBetween(listed.start(), listed.start() + reorderingDelay);
      assertThat(video)
          .as("segment %d's frames all start inside its listed interval", number)
          .allMatch(
              sample ->
                  sample.presentationTime() >= listed.start()
                      && sample.presentationTime() - reorderingDelay < listed.interval().end());
    }

    var merged = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", segmentName(2))));
    assertThat(merged.samplesOf(merged.videoTrack()))
        .as("the 12 s merged segment 2 keeps the encoder's keyframes after its first")
        .filteredOn(Mp4Samples.Sample::isSync)
        .hasSizeGreaterThan(1);
  }

  @Test
  @DisplayName(
      "Should show the source's moving pictures after a gap between pictures when an encode from"
          + " the start reads an MP4 that gives the picture after the gap the gap's duration")
  void shouldShowTheSourcesMovingPicturesAfterAPictureGapWhenAnEncodeReadsAnMp4WithBFrames()
      throws Exception {
    var source = pictureGapSource(PictureGapSource.MP4_WITH_B_FRAMES);

    var uploads =
        execute(engine(softwareCapabilities()), source.getParent(), pictureGapJob(source).build());

    // FFmpeg's constant-rate conversion repeated the picture after the gap for the 5.083 s that
    // the MP4 gives as its duration, and showed 4 distinct pictures in these 5 s.
    var afterTheGap =
        decodedPictures(uploads.contentOf(List.of("init.mp4", segmentName(3)))).stream()
            .filter(
                picture -> picture.isWithin(Duration.ofMillis(31_200), Duration.ofMillis(36_200)))
            .toList();
    assertThat(afterTheGap).as("5 s of pictures at 24 fps").hasSize(120);
    assertThat(afterTheGap.stream().map(DecodedPicture::md5).distinct().count())
        .as("the distinct pictures of the source's moving test pattern")
        .isGreaterThan(afterTheGap.size() / 2);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PictureGapSource.class)
  @DisplayName(
      "Should open the replacement's first segment on its listed start with the start attempt's"
          + " picture and frame count, and its audio on that start, when an encode reads from the"
          + " server's keyframe before a gap between pictures")
  void
      shouldOpenTheReplacementWithTheStartAttemptsPictureWhenAnEncodeReadsFromTheKeyframeBeforeAGap(
          PictureGapSource shape) throws Exception {
    var source = pictureGapSource(shape);
    var startAttempt =
        execute(engine(softwareCapabilities()), source.getParent(), pictureGapJob(source).build());
    var replacementJob = pictureGapJob(source);
    replacementJob.getExecutionBuilder().setStartSequenceNumber(3);
    setSeekPosition(
        replacementJob.getExecutionBuilder(),
        decodeTimeOfTheLastKeyframePresentedBy(source, new BigDecimal("29.5")));

    var replacement =
        execute(engine(softwareCapabilities()), source.getParent(), replacementJob.build());

    assertSegment3OpensWithTheStartAttemptsPictureAndAudio(startAttempt, replacement);
  }

  // An attempt that encodes a profile 5 source reads the server's keyframe position as every other
  // encoded replacement does. Read from one period early instead, 27 s, inside the gap, the MP4
  // demuxer landed on the keyframe after the gap, whose decode time lies before 27 s, and the
  // replacement lost the picture held from 25.958 s. Both attempts run libx264 on one thread, as
  // the encode of the copy feeds it frames at its own pace.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"mp4", "mkv", "ts"})
  @DisplayName(
      "Should open a profile 5 replacement's first segment with the start attempt's picture, frame"
          + " count and audio when it reads from the server's keyframe before a gap between"
          + " pictures longer than a period")
  void
      shouldOpenAProfile5ReplacementWithTheStartAttemptsPictureWhenItReadsFromTheServersKeyframeBeforeAGapLongerThanAPeriod(
          String container) throws Exception {
    var source = hevcPictureGapSource(container);
    var engine = engine(softwareCapabilities(), withX264ThreadsOfOne(new ProcessBuilderLauncher()));
    var startAttempt = execute(engine, source.getParent(), profile5PictureGapJob(source).build());
    var replacementJob = profile5PictureGapJob(source);
    replacementJob.getExecutionBuilder().setStartSequenceNumber(3);
    setSeekPosition(
        replacementJob.getExecutionBuilder(),
        decodeTimeOfTheLastKeyframePresentedBy(source, new BigDecimal("29.5")));

    var replacement = execute(engine, source.getParent(), replacementJob.build());

    assertSegment3OpensWithTheStartAttemptsPictureAndAudio(startAttempt, replacement);
  }

  // The gap job for a Dolby Vision profile 5 source whose RPUs may start samples, which the worker
  // encodes from a copy of its video. The source holds no RPU, so the mover leaves every sample as
  // it is.
  private static VariantJob.Builder profile5PictureGapJob(Path source) {
    var job = pictureGapJob(source);
    withProfile5Source(job, DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE);
    return job;
  }

  // The replacement's segment 3 opens on a keyframe where the start attempt's does, with the same
  // frame count and first picture, the picture held from 25.958 s, and its audio joins the start
  // attempt's on segment 3's start.
  private static void assertSegment3OpensWithTheStartAttemptsPictureAndAudio(
      MediaUploads startAttempt, MediaUploads replacement) throws Exception {
    var startSegment = startAttempt.contentOf(List.of("init.mp4", segmentName(3)));
    var replacementSegment = replacement.contentOf(List.of("init.mp4", segmentName(3)));
    var started = Mp4Samples.read(startSegment);
    var replaced = Mp4Samples.read(replacementSegment);
    var startedVideo = started.samplesOf(started.videoTrack());
    var replacedVideo = replaced.samplesOf(replaced.videoTrack());
    assertThat(replacedVideo.getFirst().isSync()).as("the segment opens at a keyframe").isTrue();
    assertThat(replacedVideo.getFirst().presentationTime())
        .as("the replacement's segment 3 opens where the start attempt's does")
        .isEqualTo(startedVideo.getFirst().presentationTime());
    assertThat(replacedVideo).as("segment 3's frames").hasSameSizeAs(startedVideo);
    assertThat(decodedPictures(replacementSegment).getFirst().md5())
        .as("segment 3's first picture, the picture held from 25.958 s")
        .isEqualTo(decodedPictures(startSegment).getFirst().md5());
    assertAudioJoinsOnSegment3sStart(startAttempt, replaced);
  }

  // MPEG-TS and MPEG-PS demuxers seek to a packet's decode time, not to a keyframe. The source's
  // keyframes lie 20 s apart and the server stores none, so the job asks the worker to read from
  // the last keyframe that presents at or before half a second before its first segment: the one
  // at 0 s, for segment 2 at 12 s and segment 3 at 18 s. A read from one period before the first
  // segment landed inside the GOP from 0 s: from segment 3 the attempt delivered segment 3 from the
  // keyframe at 20 s, and from segment 2 it skipped segment 2.
  @ParameterizedTest(name = "{0} from segment {1}")
  @CsvSource({"ts, 3", "ts, 2", "mpg, 3", "mpg, 2"})
  @DisplayName(
      "Should deliver the first segment with every picture, opening on its start, when an encode"
          + " reads a source whose keyframes lie 20 s apart and are not stored")
  void shouldDeliverTheFirstSegmentWithEveryPictureWhenAnEncodeReadsKeyframesTwentySecondsApart(
      String container, int startSequenceNumber) throws Exception {
    var source = sparseKeyframeSource(container, false);

    var uploads =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            searchingJob(source, startSequenceNumber).build());

    assertOpensOnItsStartWithEveryPicture(source, uploads, startSequenceNumber);
  }

  // x264's open GOPs start with a recovery point instead of an IDR picture. A read from one period
  // before the last segment, 30 s, landed inside the GOP from 20 s and decoded no picture.
  @Test
  @DisplayName(
      "Should deliver the last segment with every picture when an encode reads an MPEG-TS source"
          + " whose open GOPs last 20 s")
  void shouldDeliverTheLastSegmentWithEveryPictureWhenAnEncodeReadsOpenGopsTwentySecondsLong()
      throws Exception {
    var source = sparseKeyframeSource("ts", true);
    var last = SPARSE_KEYFRAME_SEGMENT_COUNT - 1;

    var uploads =
        execute(
            engine(softwareCapabilities()), source.getParent(), searchingJob(source, last).build());

    assertOpensOnItsStartWithEveryPicture(source, uploads, last);
  }

  // A stored keyframe position that lies after the keyframe that fills segment 3's start reads
  // from inside the GOP from 0 s, so the first picture that the attempt decodes is the keyframe
  // at 20 s. The job's search time lies past that keyframe, so the worker's check of the read
  // passes, and only the refusal of the first segment stands between the attempt and a segment
  // that lacks its first 2 s, or skips segment 2 entirely.
  @ParameterizedTest
  @ValueSource(ints = {3, 2})
  @DisplayName(
      "Should fail with a first segment that opened late and upload no media segment when an"
          + " encode's seek lands after the keyframe that fills its first segment's start")
  void shouldFailWithAFirstSegmentThatOpenedLateWhenAnEncodesSeekLandsAfterTheFillingKeyframe(
      int startSequenceNumber) throws Exception {
    var source = sparseKeyframeSource("ts", false);
    var job = sparseKeyframeJob(source, startSequenceNumber);
    setSeekPosition(job.getExecutionBuilder(), new BigDecimal("17.5"));
    job.getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(20)
        .setNanos(500_000_000);

    var failed =
        executeExpectingFailure(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(failed.failure().getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_FIRST_SEGMENT_OPENED_LATE);
    assertThat(failed.uploads().names())
        .as("no media segment")
        .noneMatch(name -> name.endsWith(".m4s"));
  }

  // At 1 fps a frame presents on every segment start; at 24000/1001 fps the first frame of
  // segment 5 presents 0.03 s after its start, 30 s. The worker refuses a first segment that opens
  // after its first frame, so a frame that misses the start by less than a frame must not trip it.
  @ParameterizedTest(name = "{0}/{1} fps from segment {2}")
  @CsvSource({"1, 1, 4", "24000, 1001, 5"})
  @DisplayName(
      "Should deliver the first segment with the pictures of the attempt from the source's start"
          + " when an encode at a rate whose frames need not present on segment starts searches for"
          + " its keyframe")
  void shouldDeliverTheFirstSegmentWithThePicturesFromTheStartWhenAnEncodeAtAnyRateSearches(
      int numerator, int denominator, int startSequenceNumber) throws Exception {
    var source = sparseKeyframeSourceAt(numerator, denominator);
    var fromTheStart = sparseKeyframeJob(source, 0);
    var searching = searchingJob(source, startSequenceNumber);
    for (var job : List.of(fromTheStart, searching)) {
      job.getExecutionBuilder()
          .setOutputFrameRate(
              Fraction.newBuilder().setNumerator(numerator).setDenominator(denominator));
    }

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), searching.build());

    assertThat(videoPresentationTimesOf(uploads, startSequenceNumber))
        .as("segment %d's pictures", startSequenceNumber)
        .isNotEmpty()
        .isEqualTo(
            videoPresentationTimesOf(
                execute(engine(softwareCapabilities()), source.getParent(), fromTheStart.build()),
                startSequenceNumber));
  }

  // x264's periodic intra refresh writes no IDR picture after the first: every 5 s a recovery
  // point, which the parser flags as a keyframe, starts a refresh that ends about 1.6 s later at
  // 320x180, when the decoder shows its first picture. The decoder that starts at the last
  // recovery point before 35.5 s shows nothing until after segment 6's start, 36 s; the one 5 s
  // earlier fills it. Before segment 1 only the first picture, an IDR picture, fills its start.
  @ParameterizedTest(name = "from segment {0}")
  @ValueSource(ints = {1, 6})
  @DisplayName(
      "Should deliver the first segment with the pictures of the attempt from the source's start"
          + " when an encode searches a source whose keyframes are intra refresh recovery points")
  void shouldDeliverTheFirstSegmentWithThePicturesFromTheStartWhenKeyframesAreRecoveryPoints(
      int startSequenceNumber) throws Exception {
    var source = intraRefreshSource();

    var uploads =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            searchingJob(source, startSequenceNumber).build());

    assertThat(videoPresentationTimesOf(uploads, startSequenceNumber))
        .as("segment %d's pictures", startSequenceNumber)
        .isNotEmpty()
        .isEqualTo(
            videoPresentationTimesOf(
                execute(
                    engine(softwareCapabilities()),
                    source.getParent(),
                    sparseKeyframeJob(source, 0).build()),
                startSequenceNumber));
  }

  // The source's timestamps start again after its first 10 s, and the 10 s after them carry most of
  // its bytes. FFmpeg's MPEG-TS seek interpolates a byte position from the target time, so a seek
  // to the keyframe at 2 s lands in the later 10 s, whose pictures carry the same times. The
  // attempt from the source's start shows the first 10 s in segment 1 on a 3 s grid. The search
  // for segment 1 starts one period, 3 s, before its search time of 2.5 s, at the source's start.
  @Test
  @DisplayName(
      "Should deliver segment 1 with the pictures of the attempt from the source's start when the"
          + " search's first interval reaches the start of a source whose timestamps start again")
  void shouldDeliverSegment1WithThePicturesFromTheStartWhenTheSourcesTimestampsStartAgain()
      throws Exception {
    var source = timestampsStartingAgainSource();
    var fromSegment1 = timestampsStartingAgainJob(source, 1);
    fromSegment1
        .getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(2)
        .setNanos(500_000_000);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), fromSegment1.build());

    assertThat(meanLumaOfEachPicture(uploads, 1))
        .as("segment 1's pictures, each as its mean luma")
        .isNotEmpty()
        .usingElementComparator(WITHIN_EIGHT_LUMA_LEVELS)
        .isEqualTo(
            meanLumaOfEachPicture(
                execute(
                    engine(softwareCapabilities()),
                    source.getParent(),
                    timestampsStartingAgainJob(source, 0).build()),
                1));
  }

  private static VariantJob.Builder timestampsStartingAgainJob(Path source, int number) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(3)
        .setMediaSegmentCount(3)
        .setStartSequenceNumber(number);
    return job;
  }

  private List<Integer> meanLumaOfEachPicture(MediaUploads uploads, int number) throws Exception {
    var media = playable(uploads.contentOf(List.of("init.mp4", segmentName(number))));
    var lumas = Files.createTempFile(root, "lumas", ".gray");
    runFfmpeg(
        List.of(
            "-i", media.toString(), "-vf", "scale=1:1:flags=area,format=gray", "-f", "rawvideo"),
        lumas);
    var bytes = Files.readAllBytes(lumas);
    var result = new ArrayList<Integer>();
    for (var luma : bytes) {
      result.add(Byte.toUnsignedInt(luma));
    }

    return result;
  }

  // 10 s of H.264 at 64x36 and 24 fps with keyframes 2 s apart, beside AAC, in MPEG-TS, followed by
  // 10 s whose times start again: the same pattern at a bright luma under noise, encoded
  // losslessly.
  private static synchronized Path timestampsStartingAgainSource() throws Exception {
    var source = seekableSources.resolve("timestamps-starting-again.ts");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var first = seekableSources.resolve("timestamps-first.ts");
    var again = seekableSources.resolve("timestamps-again.ts");
    for (var part : List.of(first, again)) {
      var arguments =
          new ArrayList<>(
              List.of(
                  "-f",
                  "lavfi",
                  "-i",
                  "testsrc=size=64x36:rate=24",
                  "-f",
                  "lavfi",
                  "-i",
                  PINK_NOISE,
                  "-t",
                  "10"));
      if (part.equals(again)) {
        arguments.addAll(List.of("-vf", "lutyuv=y=235,noise=alls=20:allf=t+u", "-qp", "0"));
      }

      arguments.addAll(
          List.of(
              "-c:v",
              "libx264",
              "-bf",
              "3",
              "-x264-params",
              "keyint=48:min-keyint=48:scenecut=0",
              "-c:a",
              "aac",
              "-f",
              "mpegts"));
      runFfmpeg(arguments, part);
    }

    var bytes = new ByteArrayOutputStream();
    bytes.write(Files.readAllBytes(first));
    bytes.write(Files.readAllBytes(again));
    Files.write(source, bytes.toByteArray());
    generatedSeekableSources.add(source);
    return source;
  }

  // A capture that starts inside a GOP holds no parameter set before its first keyframe, 8 s in,
  // so FFmpeg's probe decodes no picture in its 5 s, misses the B-frames and does not move a seek
  // 3/23 s earlier. The seek to the server's stored keyframe, at its decode time, then reads from
  // the packet after it, and the decoder shows nothing until the keyframe 10 s later. An attempt
  // from the source's start opens no segment 0, so the attempt from segment 2, which decodes from
  // the capture's first keyframe on, gives the pictures to compare.
  @Test
  @DisplayName(
      "Should deliver the first segment with the pictures of an attempt from an earlier segment"
          + " when the seek to the server's stored keyframe reads from the packet after it")
  void shouldDeliverTheFirstSegmentWithThePicturesFromTheStartWhenTheStoredKeyframesSeekMissesIt()
      throws Exception {
    var source = captureStartingInsideAGop();
    var keyframe = fourthKeyframeOf(source);
    var startSequenceNumber =
        keyframe
            .presentationTime()
            .add(new BigDecimal("0.5"))
            .divide(BigDecimal.valueOf(6), 0, RoundingMode.CEILING)
            .intValueExact();
    var stored =
        decodeTimeOfTheLastKeyframePresentedBy(
            source, BigDecimal.valueOf(startSequenceNumber * 6L).subtract(new BigDecimal("0.5")));
    assertThat(stored).as("the stored keyframe").isEqualTo(keyframe.decodeTime());
    // ffprobe prints the stored time to the microsecond, so a read from the stored keyframe itself
    // starts within half a microsecond of it, on either side.
    assertThat(firstVideoDecodeTimeReadFrom(source, stored))
        .as("where a read from the stored position starts")
        .isGreaterThan(stored.add(new BigDecimal("0.000001")));
    var job = searchingJob(source, startSequenceNumber);
    job.getExecutionBuilder().setMediaSegmentCount(CAPTURE_SEGMENT_COUNT);
    setSeekPosition(job.getExecutionBuilder(), stored);
    var fromSegment2 = searchingJob(source, 2);
    fromSegment2.getExecutionBuilder().setMediaSegmentCount(CAPTURE_SEGMENT_COUNT);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(videoPresentationTimesOf(uploads, startSequenceNumber))
        .as("segment %d's pictures", startSequenceNumber)
        .isNotEmpty()
        .isEqualTo(
            videoPresentationTimesOf(
                execute(engine(softwareCapabilities()), source.getParent(), fromSegment2.build()),
                startSequenceNumber));
  }

  private static VideoPacket fourthKeyframeOf(Path source) throws Exception {
    return videoPacketsOnZeroBasedTimeline(source).stream()
        .filter(VideoPacket::keyframe)
        .skip(3)
        .findFirst()
        .orElseThrow();
  }

  // The decode time of the first video packet that FFmpeg reads after a seek to the position, on
  // the timeline of the attempt's own streams.
  private static BigDecimal firstVideoDecodeTimeReadFrom(Path source, BigDecimal position)
      throws Exception {
    var framecrc = Files.createTempFile(seekableSources, "first-packet", ".framecrc");
    runFfmpeg(
        List.of(
            "-copyts",
            "-start_at_zero",
            "-ss",
            position.toPlainString(),
            "-i",
            source.toString(),
            "-map",
            "0:v:0",
            "-map",
            "0:a:0",
            "-c",
            "copy",
            "-copyinkf",
            "-frames:v",
            "1",
            "-f",
            "framecrc"),
        framecrc);
    var lines = Files.readAllLines(framecrc);
    var timeBase =
        lines.stream()
            .filter(line -> line.startsWith("#tb 0: "))
            .map(line -> line.substring("#tb 0: ".length()).split("/"))
            .findFirst()
            .orElseThrow();
    var decodeTicks =
        lines.stream()
            .filter(line -> line.startsWith("0,"))
            .map(line -> line.split(",")[1].strip())
            .findFirst()
            .orElseThrow();
    return new BigDecimal(decodeTicks)
        .multiply(new BigDecimal(timeBase[0]))
        .divide(new BigDecimal(timeBase[1]), 9, RoundingMode.HALF_EVEN);
  }

  // The segment's first picture, a keyframe, presents on its start, and the segment holds the
  // pictures, at the same times, that the attempt from the source's start delivers in it.
  private void assertOpensOnItsStartWithEveryPicture(Path source, MediaUploads uploads, int number)
      throws Exception {
    var fromTheStart =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            sparseKeyframeJob(source, 0).build());
    assertThat(firstVideoSampleOf(uploads, number))
        .as("segment %d opens on its start", number)
        .isEqualTo(new BigFraction(number * 6L, 1));
    assertThat(videoPresentationTimesOf(uploads, number))
        .as("segment %d's pictures", number)
        .isNotEmpty()
        .isEqualTo(videoPresentationTimesOf(fromTheStart, number));
  }

  private static List<Long> videoPresentationTimesOf(MediaUploads uploads, int number) {
    var segment = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", segmentName(number))));
    return segment.samplesOf(segment.videoTrack()).stream()
        .map(Mp4Samples.Sample::presentationTime)
        .toList();
  }

  // The encode from the segment, which reads from the last keyframe that presents at or before
  // half a second before that segment's start.
  private static VariantJob.Builder searchingJob(Path source, int startSequenceNumber) {
    var job = sparseKeyframeJob(source, startSequenceNumber);
    var searchTime = Duration.ofSeconds(startSequenceNumber * 6L).minusMillis(500);
    job.getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(searchTime.getSeconds())
        .setNanos(searchTime.getNano());
    return job;
  }

  private static VariantJob.Builder sparseKeyframeJob(Path source, int startSequenceNumber) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder()
        .setMediaSegmentCount(SPARSE_KEYFRAME_SEGMENT_COUNT)
        .setStartSequenceNumber(startSequenceNumber);
    return job;
  }

  // 40 s of H.264 at the rate with keyframes about 20 s apart, beside AAC, in MPEG-TS. At 1 fps
  // libx264's lookahead holds the video back for tens of seconds, and the muxer would stop waiting
  // for it after 10 s and store the audio up to 15.7 s ahead of the video beside it. A seek to a
  // keyframe's byte position would then skip the audio before it. The muxer waits instead.
  private static synchronized Path sparseKeyframeSourceAt(int numerator, int denominator)
      throws Exception {
    var source =
        seekableSources.resolve(
            "keyframes-20-s-apart-at-" + numerator + "-" + denominator + "-fps.ts");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var keyint = String.valueOf(20 * numerator / denominator);
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=64x36:rate=" + numerator + "/" + denominator,
            "-f",
            "lavfi",
            "-i",
            PINK_NOISE,
            "-t",
            String.valueOf(SPARSE_KEYFRAME_SOURCE_SECONDS),
            "-c:v",
            "libx264",
            "-bf",
            "3",
            "-x264-params",
            "keyint=" + keyint + ":min-keyint=" + keyint + ":scenecut=0",
            "-c:a",
            "aac",
            "-max_interleave_delta",
            "0",
            "-f",
            "mpegts"),
        source);
    generatedSeekableSources.add(source);
    return source;
  }

  // 40 s of H.264 at 320x180 and 24 fps whose only IDR picture is the first, with a recovery point
  // every 5 s that starts a periodic intra refresh, beside AAC, in MPEG-TS. A picture as small as
  // the other sources' refreshes in a few frames.
  private static synchronized Path intraRefreshSource() throws Exception {
    var source = seekableSources.resolve("intra-refresh-every-5-s.ts");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=320x180:rate=24",
            "-f",
            "lavfi",
            "-i",
            PINK_NOISE,
            "-t",
            String.valueOf(SPARSE_KEYFRAME_SOURCE_SECONDS),
            "-c:v",
            "libx264",
            "-bf",
            "3",
            "-x264-params",
            "keyint=120:intra-refresh=1:scenecut=0",
            "-c:a",
            "aac",
            "-f",
            "mpegts"),
        source);
    generatedSeekableSources.add(source);
    return source;
  }

  // 60 s of H.264 at 24 fps with keyframes 10 s apart, beside AAC, in MPEG-TS, cut at the 188-byte
  // packet that holds the start of the first video packet that presents at or after 2 s, inside
  // the first GOP.
  private static synchronized Path captureStartingInsideAGop() throws Exception {
    var source = seekableSources.resolve("capture-starting-inside-a-gop.ts");
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var whole = seekableSources.resolve("capture-whole.ts");
    runFfmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=64x36:rate=24",
            "-f",
            "lavfi",
            "-i",
            PINK_NOISE,
            "-t",
            "60",
            "-c:v",
            "libx264",
            "-bf",
            "3",
            "-x264-params",
            "keyint=240:min-keyint=240:scenecut=0",
            "-c:a",
            "aac",
            "-f",
            "mpegts"),
        whole);
    var packets =
        ffprobe(List.of("-select_streams", "v:0", "-show_entries", "packet=pts_time,pos"), whole)
            .lines()
            .map(line -> line.split(","))
            .toList();
    var cutTime =
        packets.stream()
            .map(fields -> new BigDecimal(fields[0]))
            .min(Comparator.naturalOrder())
            .orElseThrow()
            .add(BigDecimal.valueOf(2));
    var packetStart =
        packets.stream()
            .filter(fields -> new BigDecimal(fields[0]).compareTo(cutTime) >= 0)
            .mapToLong(fields -> Long.parseLong(fields[1]))
            .findFirst()
            .orElseThrow();
    var bytes = Files.readAllBytes(whole);
    var cut = (int) (packetStart / 188 * 188);
    Files.write(source, Arrays.copyOfRange(bytes, cut, bytes.length));
    generatedSeekableSources.add(source);
    return source;
  }

  // 40 s of video at 24 fps with keyframes 20 s apart, beside AAC, or in MPEG-PS the MPEG-2 video
  // and MP2 audio that a DVD carries. An open-GOP source opens each GOP after the first with a
  // recovery point that its B-frames reference across.
  private static synchronized Path sparseKeyframeSource(String container, boolean openGops)
      throws Exception {
    var source =
        seekableSources.resolve(
            "keyframes-20-s-apart" + (openGops ? "-open-gops." : ".") + container);
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var arguments =
        new ArrayList<>(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc=size=64x36:rate=24",
                "-f",
                "lavfi",
                "-i",
                PINK_NOISE,
                "-t",
                String.valueOf(SPARSE_KEYFRAME_SOURCE_SECONDS)));
    arguments.addAll(
        switch (container) {
          case "mpg" ->
              List.of(
                  "-c:v",
                  "mpeg2video",
                  "-g",
                  "480",
                  "-bf",
                  "2",
                  "-sc_threshold",
                  "1000000000",
                  "-c:a",
                  "mp2",
                  "-f",
                  "mpeg");
          default ->
              List.of(
                  "-c:v",
                  "libx264",
                  "-bf",
                  "3",
                  "-x264-params",
                  "keyint=480:min-keyint=480:scenecut=0" + (openGops ? ":open-gop=1" : ""),
                  "-c:a",
                  "aac",
                  "-f",
                  "mpegts");
        });
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  // With the server's keyframe positions 20 s and 21 s, the 48 kHz source's AAC and AC-3 audio
  // starts 9 s and 8 s of whole frames before 30 s. A job that names stereo encodes Opus with
  // libopus and FLAC in frames of 2,400 samples.
  @ParameterizedTest(name = "{0}, keyframe {1}, named stereo {2}")
  @CsvSource({
    "ac3,, false",
    "eac3,, false",
    "libopus,, false",
    "flac,, false",
    "alac,, false",
    "aac, 20, false",
    "ac3, 21, false",
    "opus,, true",
    "flac,, true",
    "aac, 20, true"
  })
  @DisplayName(
      "Should open the replacement's audio with a frame on its first segment's start and leave no"
          + " gap after the start attempt's audio when an encoded replacement attempt encodes its"
          + " audio")
  void shouldOpenTheReplacementsAudioOnItsFirstSegmentsStartWhenAnEncodedReplacementEncodesAudio(
      String codec, BigDecimal keyframePosition, boolean namedStereo) throws Exception {
    var source = pictureGapSource(PictureGapSource.MP4_WITHOUT_B_FRAMES);
    var startAttempt =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            namingStereoWhen(namedStereo, pictureGapAudioJob(source, codec)).build());

    var replacement =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            namingStereoWhen(
                    namedStereo, pictureGapAudioReplacementJob(source, codec, keyframePosition))
                .build());

    var replaced = Mp4Samples.read(replacement.contentOf(List.of("init.mp4", segmentName(3))));
    assertAudioJoinsOnSegment3sStart(startAttempt, replaced);
  }

  // Segment 3 starts at 2,700,012/90,000 s, 30.0001333... s, which falls between two samples of the
  // 48 kHz source: sample 1,440,006.4. The replacement's audio must open on sample 1,440,007, the
  // first at or after that start, as a lower variant that starts beside a copy does. A trim at the
  // start rounded to a microsecond, 30.000134 s, rounds to sample 1,440,006, before the start.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"aac", "ac3", "libopus", "flac"})
  @DisplayName(
      "Should open the replacement's audio on the first sample at or after its first segment's"
          + " exact start and leave no gap after the start attempt's audio")
  void shouldOpenTheReplacementsAudioOnTheFirstSampleAtOrAfterItsFirstSegmentsExactStart(
      String codec) throws Exception {
    var source = pictureGapSource(PictureGapSource.MP4_WITHOUT_B_FRAMES);
    var startAttempt =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            exactStartGapAudioJob(source, codec).build());
    var replacementJob = exactStartGapAudioJob(source, codec);
    replacementJob.getExecutionBuilder().setStartSequenceNumber(3);

    var replacement =
        execute(engine(softwareCapabilities()), source.getParent(), replacementJob.build());

    var replaced = Mp4Samples.read(replacement.contentOf(List.of("init.mp4", segmentName(3))));
    var sample = new BigFraction(1, replaced.audioTrack().timescale());
    var firstSampleAtOrAfterTheStart =
        sample.ticksIn(new BigFraction(2_700_012, MPEG_TS_TICKS_PER_SECOND).ceilingIn(sample));
    assertThat(replaced.audioTrack().timescale()).isEqualTo(48_000);
    assertThat(replaced.samplesOf(replaced.audioTrack()).getFirst().presentationTime())
        .as("the replacement's audio opens on the first sample at or after the exact start")
        .isEqualTo(firstSampleAtOrAfterTheStart);
    var before = Mp4Samples.read(startAttempt.contentOf(List.of("init.mp4", segmentName(2))));
    var lastAudioBefore = before.samplesOf(before.audioTrack()).getLast();
    assertThat(lastAudioBefore.end())
        .as("the start attempt's segment 2 audio reaches the replacement's, by less than a frame")
        .isGreaterThanOrEqualTo(firstSampleAtOrAfterTheStart)
        .isLessThan(firstSampleAtOrAfterTheStart + lastAudioBefore.duration());
  }

  // The gap source's job on exact starts in place of slots 0, 3, 6 and 10: segment 3 starts 12
  // ticks of 1/90,000 s after 30 s.
  private static VariantJob.Builder exactStartGapAudioJob(Path source, String codec) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getAudioBuilder().setCodec(codec);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(SLOT_SECONDS)
        .setMediaSegmentCount(4)
        .addAllSegmentStartTicks(List.of(0L, 810_000L, 1_620_000L, 2_700_012L))
        .setSegmentStartTimeBase(
            Fraction.newBuilder().setNumerator(1).setDenominator(MPEG_TS_TICKS_PER_SECOND));
    return job;
  }

  // FLAC and ALAC are lossless, so the replacement's audio decodes to the start attempt's samples
  // only when its frames carry the source's samples from the listed start on, at the times that
  // the start attempt gives them. Timestamps alone would also pass audio taken from a frame
  // earlier.
  @ParameterizedTest(name = "{0}, keyframe {1}")
  @CsvSource({"flac,", "alac,", "flac, 20"})
  @DisplayName(
      "Should decode the replacement's audio from its first segment's start to the start attempt's"
          + " samples when an encoded replacement attempt encodes lossless audio")
  void
      shouldDecodeTheReplacementsAudioToTheStartAttemptsSamplesWhenAReplacementEncodesLosslessAudio(
          String codec, BigDecimal keyframePosition) throws Exception {
    var source = pictureGapSource(PictureGapSource.MP4_WITHOUT_B_FRAMES);
    var startAttempt =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            pictureGapAudioJob(source, codec).build());

    var replacement =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            pictureGapAudioReplacementJob(source, codec, keyframePosition).build());

    assertThat(
            decodedAudioFrom30To36Seconds(
                replacement.contentOf(List.of("init.mp4", segmentName(3)))))
        .as("the MD5 of the replacement's decoded samples from 30 s to 36 s")
        .isEqualTo(
            decodedAudioFrom30To36Seconds(
                startAttempt.contentOf(List.of("init.mp4", segmentName(2), segmentName(3)))));
  }

  // White noise in eight 24-bit channels at 96 kHz leaves FLAC nothing to compress, about 2.3 MB of
  // audio a second. The source's only keyframe lies 96 s before the replacement's first segment,
  // so audio encoded from a second after that keyframe, or copied from it, would fill the first
  // fragment far past the producer's 128 MiB cap before the first picture. Without the server's
  // keyframe position, the seek one period early lands on that keyframe too, also for an attempt
  // that holds the last frame and so starts its video and audio at that seek.
  @ParameterizedTest(name = "{0}, keyframe position {1}, holds the last frame: {2}")
  @CsvSource({
    "TRANSCODE_MODE_FULL_TRANSCODE, 0, false",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, 0, false",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, , false",
    "TRANSCODE_MODE_FULL_TRANSCODE, , true",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, , true"
  })
  @DisplayName(
      "Should complete an encoded replacement attempt of high-bitrate lossless audio, encoded or"
          + " copied, when the keyframe its seek reads lies far before its first segment")
  void shouldCompleteAReplacementOfHighBitrateLosslessAudioWhenTheKeyframeLiesFarBeforeIt(
      TranscodeMode mode, BigDecimal keyframePosition, boolean holdsLastFrame) throws Exception {
    var source = oneKeyframeEightChannelNoiseSource();
    var job = seekableSourceJob(source, mode);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("flac")
        .setChannels(8)
        .setBitrateBitsPerSecond(0);
    job.getExecutionBuilder().setMediaSegmentCount(17).setStartSequenceNumber(16);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(102);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(holdsLastFrame);
    if (keyframePosition != null) {
      setSeekPosition(job.getExecutionBuilder(), keyframePosition);
    }

    var completion =
        executeToCompletion(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(completion.uploads().names()).contains(segmentName(16));
  }

  // The replacement decodes its video from a keyframe far before its first segment at 24 s: the
  // server's keyframe at zero, or, without it, the keyframe that its seek one period early reads.
  // FFmpeg's whole output must start the copied audio at or after 18 s, one period before that
  // segment, and its copied packets in segment 4 must match the start attempt's, which one FFmpeg
  // reads from one input, on that attempt's timeline. The replacement reads its audio from the
  // input that its video seeks: the source input of one FFmpeg, or of the encode of a profile 5
  // copy. The MPEG-TS sources start at 11.4 s, and their audio starts 0.5 s after their video.
  @ParameterizedTest(name = "{0} with {1}, {2}, keyframe position {3}")
  @CsvSource({
    "mp4, aac, libx264, 0",
    "mkv, flac, libx264, 0",
    "ts, aac, libx264, 0",
    "ts, ac3, libx264, 0",
    "mp4, aac, libx264,",
    "mkv, flac, libx265, 0",
    "ts, ac3, libx265, 0",
    "mkv, flac, libx265,"
  })
  @DisplayName(
      "Should start the copied audio one period before the first segment and copy the start"
          + " attempt's packets at its times when an encoded replacement's keyframe lies far back")
  void shouldStartTheCopiedAudioOnePeriodBackAndMatchTheStartAttemptWhenTheKeyframeLiesFarBack(
      String container, String codec, String videoEncoder, BigDecimal keyframePosition)
      throws Exception {
    var source = oneKeyframeDelayedAudioSource(container, codec, videoEncoder);
    var startAttempt =
        execute(engine(softwareCapabilities()), source.getParent(), copiedAudioJob(source, codec));
    var replacementJob = copiedAudioJob(source, codec).toBuilder();
    replacementJob.getExecutionBuilder().setStartSequenceNumber(4);
    if (keyframePosition != null) {
      setSeekPosition(replacementJob.getExecutionBuilder(), keyframePosition);
    }

    if (videoEncoder.equals("libx265")) {
      withProfile5Source(
          replacementJob, DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE);
    }

    var launcher = new TeeingProcessLauncher(new ProcessBuilderLauncher());

    var replacement =
        execute(
            engine(softwareCapabilities(), launcher), source.getParent(), replacementJob.build());

    var output = Mp4Samples.read(launcher.outputOf(fromProto(replacementJob.getJobAttemptId())));
    assertThat(output.samplesOf(output.audioTrack()).getFirst().presentationTime())
        .as("the start of FFmpeg's first copied audio packet")
        .isGreaterThanOrEqualTo(18 * output.audioTrack().timescale());
    var replaced = Mp4Samples.read(replacement.contentOf(List.of("init.mp4", segmentName(4))));
    var started = Mp4Samples.read(startAttempt.contentOf(List.of("init.mp4", segmentName(4))));
    assertThat(replaced.samplesOf(replaced.audioTrack()))
        .as("the replacement's copied audio packets in segment 4")
        .isNotEmpty()
        .isEqualTo(started.samplesOf(started.audioTrack()));
  }

  // A job that encodes the source's video and copies its audio over five 6 s segments.
  private static VariantJob copiedAudioJob(Path source, String codec) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE);
    job.getDecisionBuilder().getAudioBuilder().setCodec(codec).setBitrateBitsPerSecond(0);
    job.getExecutionBuilder().setMediaSegmentCount(5);
    return job.build();
  }

  // 30 s of video from the encoder whose only keyframe is its first picture, and stereo pink noise
  // in the codec from 0.5 s on. An MPEG-TS source starts 10 s after the muxer's own start.
  private static synchronized Path oneKeyframeDelayedAudioSource(
      String container, String codec, String videoEncoder) throws Exception {
    var source =
        seekableSources.resolve(
            "one-keyframe-" + videoEncoder + "-delayed-" + codec + "." + container);
    if (!generatedSeekableSources.contains(source)) {
      var arguments =
          new ArrayList<>(
              List.of(
                  "-f",
                  "lavfi",
                  "-i",
                  "testsrc=size=64x36:rate=24:duration=30",
                  "-itsoffset",
                  "0.5",
                  "-f",
                  "lavfi",
                  "-i",
                  PINK_NOISE + ":duration=29.5,aformat=channel_layouts=stereo",
                  "-c:v",
                  videoEncoder));
      arguments.addAll(
          switch (videoEncoder) {
            case "libx265" -> List.of("-x265-params", "keyint=-1:scenecut=0:log-level=error");
            default -> List.of("-x264-params", "keyint=infinite:scenecut=0");
          });
      arguments.addAll(List.of("-c:a", codec));
      arguments.addAll(
          switch (container) {
            case "ts" -> List.of("-output_ts_offset", "10");
            default -> List.<String>of();
          });
      runFfmpeg(arguments, source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // 102 s of H.264 whose only keyframe is its first picture, and independent white noise in eight
  // 24-bit FLAC channels at 96 kHz.
  private static synchronized Path oneKeyframeEightChannelNoiseSource() throws Exception {
    var source = seekableSources.resolve("one-keyframe-eight-channel-noise.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24",
              "-f",
              "lavfi",
              "-i",
              "aevalsrc=random(0)*2-1|random(1)*2-1|random(2)*2-1|random(3)*2-1"
                  + "|random(4)*2-1|random(5)*2-1|random(6)*2-1|random(7)*2-1:s=96000:c=7.1",
              "-t",
              "102",
              "-c:v",
              "libx264",
              "-x264-params",
              "keyint=infinite:scenecut=0",
              "-c:a",
              "flac",
              "-sample_fmt",
              "s32",
              "-bits_per_raw_sample",
              "24"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The encode of a profile 5 source's copy reads the audio from the source, a second input beside
  // the copy's video, so its FLAC frames carry the source's samples at the start attempt's times
  // only when that input's seek and timestamps match the single FFmpeg's.
  @ParameterizedTest(name = "keyframe {0}")
  @NullSource
  @ValueSource(strings = "20")
  @DisplayName(
      "Should decode a profile 5 replacement's audio from its first segment's start to the start"
          + " attempt's samples when the encode of the source's copy reads lossless audio from the"
          + " source")
  void
      shouldDecodeAProfile5ReplacementsAudioToTheStartAttemptsSamplesWhenTheEncodeOfTheCopyReadsLosslessAudioFromTheSource(
          BigDecimal keyframePosition) throws Exception {
    var source = hevcPictureGapSource("mp4");
    var startJob = pictureGapAudioJob(source, "flac");
    withProfile5Source(startJob, DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE);
    var startAttempt =
        execute(engine(softwareCapabilities()), source.getParent(), startJob.build());
    var replacementJob = pictureGapAudioReplacementJob(source, "flac", keyframePosition);
    withProfile5Source(
        replacementJob, DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE);

    var replacement =
        execute(engine(softwareCapabilities()), source.getParent(), replacementJob.build());

    assertThat(
            decodedAudioFrom30To36Seconds(
                replacement.contentOf(List.of("init.mp4", segmentName(3)))))
        .as("the MD5 of the replacement's decoded samples from 30 s to 36 s")
        .isEqualTo(
            decodedAudioFrom30To36Seconds(
                startAttempt.contentOf(List.of("init.mp4", segmentName(2), segmentName(3)))));
  }

  // The job, naming the stereo layout for its audio when namedStereo holds.
  private static VariantJob.Builder namingStereoWhen(boolean namedStereo, VariantJob.Builder job) {
    if (namedStereo) {
      job.getDecisionBuilder()
          .getAudioBuilder()
          .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    }

    return job;
  }

  // A job that encodes the gap source's audio into this codec from the start.
  private static VariantJob.Builder pictureGapAudioJob(Path source, String codec) {
    var job = pictureGapJob(source);
    job.getDecisionBuilder().getAudioBuilder().setCodec(codec);
    return job;
  }

  // That job's replacement attempt from segment 3, which carries the server's keyframe position
  // when one is given.
  private static VariantJob.Builder pictureGapAudioReplacementJob(
      Path source, String codec, BigDecimal keyframePosition) {
    var job = pictureGapAudioJob(source, codec);
    job.getExecutionBuilder().setStartSequenceNumber(3);
    if (keyframePosition != null) {
      setSeekPosition(job.getExecutionBuilder(), keyframePosition);
    }

    return job;
  }

  // The MD5 of the media's decoded audio samples from 30 s to 36 s on the media's own timeline.
  private static String decodedAudioFrom30To36Seconds(byte[] media) throws Exception {
    var file = Files.createTempFile(longSources, "decoded", ".mp4");
    Files.write(file, media);
    return runToCompletion(
            List.of(
                "ffmpeg",
                "-nostdin",
                "-v",
                "error",
                "-copyts",
                "-i",
                file.toString(),
                "-map",
                "0:a:0",
                "-af",
                "atrim=start=30:end=36",
                "-f",
                "md5",
                "-"))
        .strip();
  }

  // Segment 3's listed start, 30 s, opens the replacement's audio with a frame, and the start
  // attempt's segment 2 audio reaches that start, by less than a frame, so the junction has no gap.
  private static void assertAudioJoinsOnSegment3sStart(
      MediaUploads startAttempt, Mp4Samples.Movie replaced) {
    var listedStart = 30 * replaced.audioTrack().timescale();
    assertThat(replaced.samplesOf(replaced.audioTrack()).getFirst().presentationTime())
        .as("the replacement's audio opens on the listed start")
        .isEqualTo(listedStart);
    var before = Mp4Samples.read(startAttempt.contentOf(List.of("init.mp4", segmentName(2))));
    var lastAudioBefore = before.samplesOf(before.audioTrack()).getLast();
    assertThat(lastAudioBefore.end())
        .as("the start attempt's segment 2 audio reaches the listed start, by less than a frame")
        .isGreaterThanOrEqualTo(listedStart)
        .isLessThan(listedStart + lastAudioBefore.duration());
  }

  // The decode time, as the worker's keyframe probe reports it, of the last keyframe that
  // presents at or before the time: the keyframe that the server sends an encoded replacement
  // attempt whose first segment starts 0.5 s after that time.
  private static BigDecimal decodeTimeOfTheLastKeyframePresentedBy(Path source, BigDecimal time)
      throws Exception {
    var keyframe =
        videoPacketsOnZeroBasedTimeline(source).stream()
            .filter(VideoPacket::keyframe)
            .filter(packet -> packet.presentationTime().compareTo(time) <= 0)
            .max(Comparator.comparing(VideoPacket::presentationTime))
            .orElseThrow();
    return probedDecodeTime(source, keyframe);
  }

  // A source whose pictures stop at 25.958 s and resume at 31.042 s, cut on the list [0, 3, 6, 10]
  // of 3 s slots: segment 3 starts at 30 s inside the gap, and the gap covers all of slot 9.
  private static VariantJob.Builder pictureGapJob(Path source) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(SLOT_SECONDS)
        .setMediaSegmentCount(TEN_SECOND_KEYFRAME_SEGMENT_STARTS.size())
        .addAllSegmentStartTicks(tenSecondKeyframeSegmentStartSeconds())
        .setSegmentStartTimeBase(WHOLE_SECONDS);
    return job;
  }

  private enum PictureGapSource {
    // libx264's B-frames give the keyframe after the gap a decode time 5 s before its presentation
    // time, and the MP4 muxer gives the picture after the gap the gap's 5.083 s duration.
    MP4_WITH_B_FRAMES("gap.mp4"),
    MP4_WITHOUT_B_FRAMES("gap-without-b-frames.mp4"),
    MATROSKA("gap.mkv"),
    MPEG_TS("gap.ts");

    private final String fileName;

    PictureGapSource(String fileName) {
      this.fileName = fileName;
    }
  }

  // 40 s of a moving test pattern at 24 fps and a 440 Hz tone. Every picture in [26 s, 31 s) is
  // dropped and the stream keeps variable-rate timestamps, so the picture at 25.958 s lasts until
  // 31.042 s. Keyframes lie at 0, 10 and 20 s and on the first picture after the gap. The Matroska
  // and MPEG-TS sources carry the B-frame MP4's streams unchanged.
  private static synchronized Path pictureGapSource(PictureGapSource shape) throws Exception {
    var withBFrames = seekableSources.resolve(PictureGapSource.MP4_WITH_B_FRAMES.fileName);
    if (!generatedSeekableSources.contains(withBFrames)) {
      runFfmpeg(pictureGapArguments(2), withBFrames);
      generatedSeekableSources.add(withBFrames);
    }

    var source = seekableSources.resolve(shape.fileName);
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    switch (shape) {
      case MP4_WITHOUT_B_FRAMES -> runFfmpeg(pictureGapArguments(0), source);
      case MATROSKA, MPEG_TS ->
          runFfmpeg(List.of("-i", withBFrames.toString(), "-map", "0", "-c", "copy"), source);
      case MP4_WITH_B_FRAMES -> throw new IllegalStateException("generated above");
    }

    generatedSeekableSources.add(source);
    return source;
  }

  private static List<String> pictureGapArguments(int bFrames) {
    return pictureGapArguments(
        List.of(
            "-c:v",
            "libx264",
            "-preset",
            "veryfast",
            "-x264-params",
            "keyint=100000:min-keyint=1:scenecut=0:bframes=" + bFrames));
  }

  // The gap source's pictures, tone and keyframes, with the arguments of its video encoder.
  private static List<String> pictureGapArguments(List<String> videoEncoder) {
    var arguments =
        new ArrayList<>(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x36:rate=24",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=48000",
                "-t",
                "40",
                "-vf",
                "select=not(between(t\\,26\\,31))",
                "-fps_mode",
                "passthrough"));
    arguments.addAll(videoEncoder);
    arguments.addAll(List.of("-force_key_frames", "0,10,20,31", "-c:a", "aac", "-b:a", "96k"));
    return arguments;
  }

  // The gap source's pictures and tone as 10-bit HEVC from libx265 with 2 B-frames, in MP4, and
  // that MP4's streams unchanged in Matroska and MPEG-TS.
  private static synchronized Path hevcPictureGapSource(String container) throws Exception {
    var mp4 =
        buildFixtureOnce(
            seekableSources.resolve("gap-hevc.mp4"),
            output ->
                runFfmpeg(
                    pictureGapArguments(
                        List.of(
                            "-pix_fmt",
                            "yuv420p10le",
                            "-c:v",
                            "libx265",
                            "-x265-params",
                            "keyint=100000:min-keyint=1:scenecut=0:bframes=2:log-level=error",
                            "-forced-idr",
                            "1",
                            "-tag:v",
                            "hvc1")),
                    output));
    if (container.equals("mp4")) {
      return mp4;
    }

    return buildFixtureOnce(
        seekableSources.resolve("gap-hevc." + container),
        output -> runFfmpeg(List.of("-i", mp4.toString(), "-map", "0", "-c", "copy"), output));
  }

  // The media's decoded pictures in presentation order, each with its presentation time and the
  // MD5 of its picture.
  private static List<DecodedPicture> decodedPictures(byte[] media) throws Exception {
    var file = Files.createTempFile(longSources, "decoded", ".mp4");
    Files.write(file, media);
    var lines =
        runToCompletion(
                List.of(
                    "ffmpeg",
                    "-nostdin",
                    "-v",
                    "error",
                    "-copyts",
                    "-i",
                    file.toString(),
                    "-map",
                    "0:v:0",
                    "-fps_mode",
                    "passthrough",
                    "-f",
                    "framemd5",
                    "-"))
            .lines()
            .toList();
    var timeBase =
        lines.stream()
            .filter(line -> line.startsWith("#tb 0: "))
            .map(line -> line.substring("#tb 0: ".length()).split("/"))
            .findFirst()
            .orElseThrow();
    return lines.stream()
        .filter(line -> line.startsWith("0,"))
        .map(line -> line.split(",\\s*"))
        .map(
            fields ->
                new DecodedPicture(
                    Duration.ofNanos(
                        new BigDecimal(fields[1])
                            .multiply(new BigDecimal(timeBase[0]))
                            .movePointRight(9)
                            .divide(new BigDecimal(timeBase[1]), 0, RoundingMode.HALF_EVEN)
                            .longValueExact()),
                    fields[5]))
        .toList();
  }

  private record DecodedPicture(Duration presentationTime, String md5) {

    private boolean isWithin(Duration from, Duration until) {
      return presentationTime.compareTo(from) >= 0 && presentationTime.compareTo(until) < 0;
    }
  }

  @ParameterizedTest(name = "encoded at {0}/1001 fps")
  @ValueSource(ints = {30_000, 24_000})
  @DisplayName(
      "Should start each encoded segment on the first output frame at or after the copied"
          + " segment's exact start when an encode and a copy of an MPEG-TS source carry the copy's"
          + " exact starts")
  void shouldStartEachEncodedSegmentOnTheFirstOutputFrameAtOrAfterTheCopiedSegmentsExactStart(
      int frameRateNumerator) throws Exception {
    var source = exactStartMpegTsSource();
    var starts = exactStarts(source);
    var copy = exactStartJob(source, TranscodeMode.TRANSCODE_MODE_REMUX, starts);
    var encode = exactStartJob(source, TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE, starts);
    encode
        .getExecutionBuilder()
        .setOutputFrameRate(
            Fraction.newBuilder().setNumerator(frameRateNumerator).setDenominator(1001));
    var engine = engine(softwareCapabilities());

    var copied = execute(engine, source.getParent(), copy.build());
    var encoded = execute(engine, source.getParent(), encode.build());

    assertThat(copied.names()).containsExactlyElementsOf(uploadNames(starts.size()));
    assertThat(encoded.names()).containsExactlyElementsOf(uploadNames(starts.size()));
    for (var number = 0; number < starts.size(); number++) {
      var start = new BigFraction(starts.get(number), MPEG_TS_TICKS_PER_SECOND);
      var copiedStart = firstVideoSampleOf(copied, number);
      var encodedStart = firstVideoSampleOf(encoded, number);
      var frame = new BigFraction(1001, frameRateNumerator);
      assertThat(copiedStart)
          .as("copied segment %d opens at its exact start", number)
          .isEqualTo(start);
      assertThat(encodedStart)
          .as("encoded segment %d opens on the first output frame at or after its start", number)
          .isEqualTo(start.ceilingIn(frame));
      assertThat(encodedStart.minus(copiedStart))
          .as("encoded segment %d starts less than one output frame after the copied one", number)
          .isLessThan(frame);
    }
  }

  @Test
  @DisplayName(
      "Should open every copied segment at its listed keyframe and split the audio at the exact"
          + " starts when a copy of an MPEG-TS source with audio carries exact starts")
  void shouldOpenEveryCopiedSegmentAtItsListedKeyframeWhenAnMpegTsCopyWithAudioCarriesExactStarts()
      throws Exception {
    var source = exactStartMpegTsSourceWithAudio();
    var starts = exactStarts(source);
    var mpegTsTick = new BigFraction(1, MPEG_TS_TICKS_PER_SECOND);
    var times = starts.stream().map(mpegTsTick::times).toList();
    var job = exactStartJob(source, TranscodeMode.TRANSCODE_MODE_REMUX, starts);
    job.getDecisionBuilder().getAudioBuilder().setMode(AudioMode.AUDIO_MODE_COPY);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(starts.size()));
    assertThat(firstVideoSampleOf(uploads, 0))
        .as("segment 0 opens at the first keyframe, after the AAC priming that starts the timeline")
        .isGreaterThan(new BigFraction(0, 1));
    assertAudioStartsInsideItsExactInterval(uploads, 0, times);
    for (var number = 1; number < starts.size(); number++) {
      assertThat(firstVideoSampleOf(uploads, number))
          .as("segment %d opens at its listed keyframe", number)
          .isEqualTo(times.get(number));
      assertAudioStartsInsideItsExactInterval(uploads, number, times);
    }
  }

  // A replacement attempt that copies the video seeks to its first segment's keyframe, whose exact
  // start lies between two samples of the 48 kHz audio. Its encoded audio must open on the first
  // sample at or after that start, where the start attempt's audio reaches, so the junction has no
  // gap. AC-3, E-AC-3 and Opus encoders need samples before that start for their lead, with or
  // without the server's keyframe position.
  @ParameterizedTest(name = "{0}, server position {1}")
  @CsvSource({
    "aac, true",
    "ac3, true",
    "eac3, true",
    "libopus, true",
    "ac3, false",
    "eac3, false",
    "libopus, false"
  })
  @DisplayName(
      "Should open a copy's encoded audio on the first sample at or after each segment's exact"
          + " start when a replacement attempt copies the video and encodes the audio")
  void shouldOpenACopysEncodedAudioOnTheFirstSampleAtOrAfterEachExactStartWhenAReplacementStarts(
      String codec, boolean sendsTheServersPosition) throws Exception {
    var source = exactStartMpegTsSourceWithAudio();
    var starts = exactStarts(source);
    var startAttempt =
        execute(
            engine(softwareCapabilities()),
            source.getParent(),
            copyEncodingAudioJob(source, starts, codec).build());

    for (var number = 1; number < starts.size(); number++) {
      var start = new BigFraction(starts.get(number), MPEG_TS_TICKS_PER_SECOND);
      var replacementJob = copyEncodingAudioJob(source, starts, codec);
      replacementJob.getExecutionBuilder().setStartSequenceNumber(number);
      if (sendsTheServersPosition) {
        setSeekPosition(
            replacementJob.getExecutionBuilder(),
            new BigDecimal(starts.get(number))
                .divide(BigDecimal.valueOf(MPEG_TS_TICKS_PER_SECOND), 9, RoundingMode.CEILING));
      }

      var replacement =
          execute(engine(softwareCapabilities()), source.getParent(), replacementJob.build());

      var replaced =
          Mp4Samples.read(replacement.contentOf(List.of("init.mp4", segmentName(number))));
      var sample = new BigFraction(1, replaced.audioTrack().timescale());
      var firstSampleAtOrAfterTheStart = sample.ticksIn(start.ceilingIn(sample));
      assertThat(replaced.samplesOf(replaced.audioTrack()).getFirst().presentationTime())
          .as("segment %d's audio opens on the first sample at or after its exact start", number)
          .isEqualTo(firstSampleAtOrAfterTheStart);
      var before =
          Mp4Samples.read(startAttempt.contentOf(List.of("init.mp4", segmentName(number - 1))));
      var lastAudioBefore = before.samplesOf(before.audioTrack()).getLast();
      assertThat(lastAudioBefore.end())
          .as("segment %d's audio in the start attempt reaches the replacement's", number - 1)
          .isGreaterThanOrEqualTo(firstSampleAtOrAfterTheStart)
          .isLessThan(firstSampleAtOrAfterTheStart + lastAudioBefore.duration());
    }
  }

  // The source's AAC priming starts 21 ms before its video. On a timeline that started at the
  // video instead, every keyframe lay 21 ms before its listed start, so the producer kept it in
  // the segment before and opened each segment one keyframe, 3.37 s, late.
  @ParameterizedTest(name = "from segment {0}")
  @ValueSource(ints = {0, 2})
  @DisplayName(
      "Should open every copied segment after the first at its listed keyframe when a copy that"
          + " encodes the audio of an MPEG-TS source whose audio starts before its video carries"
          + " exact starts")
  void
      shouldOpenEveryCopiedSegmentAtItsListedKeyframeWhenAnMpegTsCopyEncodingAudioCarriesExactStarts(
          int startSequenceNumber) throws Exception {
    var source = exactStartMpegTsSourceWithAudio();
    var starts = exactStarts(source);
    var job = copyEncodingAudioJob(source, starts, "aac");
    job.getExecutionBuilder().setStartSequenceNumber(startSequenceNumber);

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(starts).as("the source's listed starts").hasSizeGreaterThan(3);
    for (var number = Math.max(1, startSequenceNumber); number < starts.size(); number++) {
      assertThat(firstVideoSampleOf(uploads, number))
          .as("segment %d opens at its listed keyframe", number)
          .isEqualTo(new BigFraction(starts.get(number), MPEG_TS_TICKS_PER_SECOND));
    }
  }

  // A copy of the source's video on its exact starts that encodes its audio in stereo.
  private static VariantJob.Builder copyEncodingAudioJob(
      Path source, List<Long> starts, String codec) {
    var job = exactStartJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, starts);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec(codec)
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000);
    return job;
  }

  // Each segment's exact start in seconds. Segment 0's audio may start before zero with the AAC
  // priming frame; the last segment's audio runs to the end of the media.
  private static void assertAudioStartsInsideItsExactInterval(
      MediaUploads uploads, int number, List<BigFraction> starts) {
    var movie = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", segmentName(number))));
    var audioTimescale = movie.audioTrack().timescale();
    var start = starts.get(number);
    var end = Optional.of(number + 1).filter(next -> next < starts.size()).map(starts::get);
    assertThat(movie.samplesOf(movie.audioTrack()))
        .extracting(sample -> new BigFraction(sample.presentationTime(), audioTimescale))
        .as("segment %d's audio starts inside its exact interval", number)
        .isNotEmpty()
        .allMatch(time -> number == 0 || time.compareTo(start) >= 0)
        .allMatch(time -> end.isEmpty() || time.compareTo(end.orElseThrow()) < 0);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"mkv", "avi"})
  @DisplayName(
      "Should open every copied segment at its listed keyframe when a copy carries exact starts in"
          + " the source's own time base")
  void shouldOpenEveryCopiedSegmentAtItsListedKeyframeWhenACopyCarriesExactStartsInItsTimeBase(
      String container) throws Exception {
    var source = exactStartSource(container);
    var timeBase = videoTimeBase(source);
    var starts = exactStarts(source);
    var job = exactStartJob(source, TranscodeMode.TRANSCODE_MODE_REMUX, starts);
    job.getExecutionBuilder()
        .setSegmentStartTimeBase(
            Fraction.newBuilder()
                .setNumerator(timeBase.numerator().intValueExact())
                .setDenominator(timeBase.denominator().intValueExact()));

    var uploads = execute(engine(softwareCapabilities()), source.getParent(), job.build());

    assertThat(uploads.names()).containsExactlyElementsOf(uploadNames(starts.size()));
    for (var number = 0; number < starts.size(); number++) {
      assertThat(firstVideoSampleOf(uploads, number))
          .as("segment %d opens at its listed keyframe", number)
          .isEqualTo(timeBase.times(starts.get(number)));
    }
  }

  // The job copies or encodes the source on 3 s slots with the given exact starts, which the
  // caller lists in the source video stream's time base: 1/90000 unless it sets another.
  private static VariantJob.Builder exactStartJob(
      Path source, TranscodeMode mode, List<Long> starts) {
    var job = seekableSourceJob(source, mode);
    job.getDecisionBuilder().getAudioBuilder().setMode(AudioMode.AUDIO_MODE_NONE);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(SLOT_SECONDS)
        .setMediaSegmentCount(starts.size())
        .addAllSegmentStartTicks(starts)
        .setSegmentStartTimeBase(
            Fraction.newBuilder().setNumerator(1).setDenominator(MPEG_TS_TICKS_PER_SECOND));
    return job;
  }

  // The first video sample of the segment, which must be a keyframe, at its exact time in seconds.
  private static BigFraction firstVideoSampleOf(MediaUploads uploads, int number) {
    var movie = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", segmentName(number))));
    var first = movie.samplesOf(movie.videoTrack()).getFirst();
    assertThat(first.isSync()).as("segment %d opens at a keyframe", number).isTrue();
    return new BigFraction(first.presentationTime(), movie.videoTrack().timescale());
  }

  // The server's exact starts for the source: 0, then each later keyframe's presentation tick on
  // the zero-based timeline, as ADR 0032 stores it, that presents at least 2 s after the previous
  // start and 2 s before the end of the media.
  private static List<Long> exactStarts(Path source) throws Exception {
    var timeBase = videoTimeBase(source);
    var end = timeBase.ticksIn(mediaDuration(source));
    var twoSeconds = timeBase.ticksIn(new BigFraction(2, 1));
    var starts = new ArrayList<Long>();
    starts.add(0L);
    for (var tick : keyframeTicks(source)) {
      if (tick >= starts.getLast() + twoSeconds && tick <= end - twoSeconds) {
        starts.add(tick);
      }
    }

    return List.copyOf(starts);
  }

  // Each video keyframe's presentation tick on the zero-based timeline, in decode order.
  private static long[] keyframeTicks(Path source) throws Exception {
    var origin = earliestStreamStart(source);
    return ffprobe(VIDEO_KEYFRAME_PTS, source)
        .lines()
        .map(line -> line.split(","))
        .filter(parts -> parts[2].startsWith("K"))
        .mapToLong(parts -> presentationTick(parts) - origin)
        .toArray();
  }

  private static final List<String> VIDEO_KEYFRAME_PTS =
      List.of("-select_streams", "v:0", "-show_entries", "packet=pts,dts,flags");

  // AVI packets carry only a decode time, which equals the presentation time without B-frames.
  private static long presentationTick(String[] packet) {
    if (packet[0].equals("N/A")) {
      return Long.parseLong(packet[1]);
    }

    return Long.parseLong(packet[0]);
  }

  // The earliest start of the source's streams in ticks of its video time base, which
  // -start_at_zero subtracts; every stream of these sources shares that time base.
  private static long earliestStreamStart(Path source) throws Exception {
    return ffprobe(List.of("-show_entries", "stream=start_pts"), source)
        .lines()
        .map(String::strip)
        .filter(line -> !line.isEmpty())
        .mapToLong(line -> Long.parseLong(line.replace(",", "")))
        .min()
        .orElseThrow();
  }

  private static BigFraction mediaDuration(Path source) throws Exception {
    var seconds = new BigDecimal(ffprobe(List.of("-show_entries", "format=duration"), source));
    return new BigFraction(
        seconds.unscaledValue().longValueExact(),
        BigInteger.TEN.pow(seconds.scale()).longValueExact());
  }

  private static BigFraction videoTimeBase(Path source) throws Exception {
    var parts =
        ffprobe(List.of("-select_streams", "v:0", "-show_entries", "stream=time_base"), source)
            .lines()
            .findFirst()
            .orElseThrow()
            .split("/");
    return new BigFraction(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
  }

  // An H.264 source at 30000/1001 fps with a keyframe every 101 frames, 3.37003... s, which is not
  // a whole number of microseconds and falls between two frames at 24000/1001 fps, and no B-frames,
  // so that every frame lies on the 30000/1001 grid from zero.
  private static Path exactStartMpegTsSource() throws Exception {
    return exactStartSource("exact-starts.ts", List.of(), List.of("-f", "mpegts"));
  }

  // The same video with AAC audio, whose priming starts the timeline before the first frame, so
  // that its keyframes fall on no slot boundary.
  private static Path exactStartMpegTsSourceWithAudio() throws Exception {
    return exactStartSource(
        "exact-starts-audio.ts",
        List.of("-f", "lavfi", "-i", PINK_NOISE),
        List.of("-c:a", "aac", "-f", "mpegts"));
  }

  // The same video in Matroska, whose time base is 1/1000, or AVI, whose time base is the frame
  // rate's inverse, 1001/30000.
  private static Path exactStartSource(String container) throws Exception {
    return exactStartSource("exact-starts." + container, List.of(), List.of());
  }

  private static synchronized Path exactStartSource(
      String name, List<String> audioInput, List<String> output) throws Exception {
    var source = seekableSources.resolve(name);
    if (generatedSeekableSources.contains(source)) {
      return source;
    }

    var arguments =
        Stream.of(
                List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=30000/1001"),
                audioInput,
                List.of("-t", "14", "-c:v", "libx264", "-bf", "0"),
                List.of("-x264-params", "keyint=101:min-keyint=101:scenecut=0"),
                output)
            .flatMap(List::stream)
            .toList();
    runFfmpeg(arguments, source);
    generatedSeekableSources.add(source);
    return source;
  }

  private static final int MPEG_TS_TICKS_PER_SECOND = 90_000;

  // An exact non-negative fraction of seconds.
  private record BigFraction(BigInteger numerator, BigInteger denominator)
      implements Comparable<BigFraction> {

    BigFraction(long numerator, long denominator) {
      this(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
    }

    BigFraction {
      var divisor = numerator.gcd(denominator);
      numerator = numerator.divide(divisor);
      denominator = denominator.divide(divisor);
    }

    BigFraction times(long ticks) {
      return new BigFraction(numerator.multiply(BigInteger.valueOf(ticks)), denominator);
    }

    BigFraction minus(BigFraction other) {
      return new BigFraction(
          numerator.multiply(other.denominator).subtract(other.numerator.multiply(denominator)),
          denominator.multiply(other.denominator));
    }

    // The first whole multiple of the step at or after this time.
    BigFraction ceilingIn(BigFraction step) {
      var steps = numerator.multiply(step.denominator);
      var size = denominator.multiply(step.numerator);
      var count = steps.add(size).subtract(BigInteger.ONE).divide(size);
      return new BigFraction(step.numerator.multiply(count), step.denominator);
    }

    // This time base's ticks in a time, rounded down.
    long ticksIn(BigFraction time) {
      return time.numerator
          .multiply(denominator)
          .divide(time.denominator.multiply(numerator))
          .longValueExact();
    }

    @Override
    public int compareTo(BigFraction other) {
      return numerator.multiply(other.denominator).compareTo(other.numerator.multiply(denominator));
    }
  }

  // Where each segment's first slot starts, in whole seconds.
  private static List<Long> tenSecondKeyframeSegmentStartSeconds() {
    return TEN_SECOND_KEYFRAME_SEGMENT_STARTS.stream()
        .map(slot -> (long) slot * SLOT_SECONDS)
        .toList();
  }

  // Segment N's listed interval in ticks of the timescale; segment 0 keeps the AAC priming frame
  // from before zero, and the last runs to the end of the media.
  private static ListedInterval listedInterval(int number, long timescale) {
    var starts = TEN_SECOND_KEYFRAME_SEGMENT_STARTS;
    var start = starts.get(number) * SLOT_SECONDS * timescale;
    var end = Long.MAX_VALUE;
    if (number + 1 < starts.size()) {
      end = starts.get(number + 1) * SLOT_SECONDS * timescale;
    }

    var from = start;
    if (number == 0) {
      from = Long.MIN_VALUE;
    }

    return new ListedInterval(start, new AudioInterval(from, end));
  }

  private record ListedInterval(long start, AudioInterval interval) {}

  // The seekable source's frames and noise for 35 s with a keyframe every 240 frames, 10 s at
  // 24 fps, which libx264 with the default keyint=250 also leaves for a static scene: on 3 s slots,
  // slots 1, 2, 4, 5, 7, 8, 9 and 11 hold no keyframe.
  private static synchronized Path tenSecondKeyframeSource() throws Exception {
    var matroska = seekableSources.resolve("ten-second-keyframes.mkv");
    if (!generatedSeekableSources.contains(matroska)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE,
              "-t",
              "35",
              "-c:v",
              "libx264",
              "-x264-params",
              "keyint=240:min-keyint=240:scenecut=0",
              "-c:a",
              "aac"),
          matroska);
      generatedSeekableSources.add(matroska);
    }

    return matroska;
  }

  // H.264 with a keyframe every 2 s, so that a stream copy's seek to a segment boundary lands on
  // one, and pink noise, whose AAC frames vary in size as a real soundtrack's do. The MP4 and
  // MPEG-TS sources carry the Matroska source's streams unchanged.
  private static synchronized Path seekableSource(String container) throws Exception {
    var matroska = seekableSources.resolve("seekable.mkv");
    if (!generatedSeekableSources.contains(matroska)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE,
              "-t",
              String.valueOf(SEEKABLE_SOURCE_SECONDS),
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-c:a",
              "aac"),
          matroska);
      generatedSeekableSources.add(matroska);
    }

    var source = seekableSources.resolve("seekable." + container);
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(List.of("-i", matroska.toString(), "-c", "copy"), source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The seekable source's frames and noise as libx265 HEVC, which reorders frames, with the same
  // keyframes. The MP4 and MPEG-TS sources carry the Matroska source's streams unchanged.
  private static synchronized Path seekableHevcSource(String container) throws Exception {
    var matroska = seekableSources.resolve("seekable-hevc.mkv");
    if (!generatedSeekableSources.contains(matroska)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE,
              "-t",
              String.valueOf(SEEKABLE_SOURCE_SECONDS),
              "-c:v",
              "libx265",
              "-x265-params",
              "keyint=48:min-keyint=48:log-level=error",
              "-c:a",
              "aac"),
          matroska);
      generatedSeekableSources.add(matroska);
    }

    var source = seekableSources.resolve("seekable-hevc." + container);
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(List.of("-i", matroska.toString(), "-c", "copy"), source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // libx265 HEVC with B-frames whose every third picture starts about 0.2 s late, and pink noise,
  // in Matroska. Its demuxer gives every video packet the track's default duration, whatever the
  // gap to the next picture, and FFmpeg's frame-rate conversion repeats and drops pictures by
  // those durations.
  private static synchronized Path variableFrameRateHevcSource() throws Exception {
    var source = seekableSources.resolve("variable-frame-rate-hevc.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc2=size=64x36:rate=24",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE,
              "-frames:v",
              "72",
              "-t",
              "8",
              "-vf",
              "setpts=PTS+0.2*floor(N/3)/TB",
              "-c:v",
              "libx265",
              "-x265-params",
              "keyint=12:min-keyint=12:bframes=4:log-level=error",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 4 fps with B-frames, whose keyframes fall at irregular times. Segment 2 holds two
  // keyframes, so that a seek past its first one shows, and segment 1 holds the keyframe before
  // them. libx264 reorders two frames, so a keyframe's decode time lies 0.5 s before its
  // presentation time. FFmpeg moves the -ss target of such a stream 3/23 s earlier, and an MPEG-TS
  // seek reads from the last packet whose decode time is at or before that target. A seek to
  // segment 2's boundary at 12 s therefore reads past the decode time of segment 2's first
  // keyframe, and the copy starts at the keyframe after it.
  private static synchronized Path irregularKeyframeSource(String container) throws Exception {
    var matroska = irregularKeyframeSources.resolve("irregular.mkv");
    if (!generatedSeekableSources.contains(matroska)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=4",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE,
              "-t",
              String.valueOf(SEEKABLE_SOURCE_SECONDS),
              "-c:v",
              "libx264",
              "-g",
              "1000",
              "-sc_threshold",
              "0",
              "-force_key_frames",
              "0,2.5,5.25,7.25,9.5,11.5,12,13.25,15.5",
              "-c:a",
              "aac"),
          matroska);
      generatedSeekableSources.add(matroska);
    }

    var source = irregularKeyframeSources.resolve("irregular." + container);
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(List.of("-i", matroska.toString(), "-c", "copy"), source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  private static VariantJob.Builder videoEndsBeforeAudioJob(Path source, TranscodeMode mode) {
    var job = seekableSourceJob(source, mode);
    job.getExecutionBuilder().setMediaSegmentCount(VIDEO_ENDS_BEFORE_AUDIO_SEGMENT_COUNT);
    return job;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s for 64 s, and pink noise for 84 s: the
  // video ends inside segment 10, and the audio runs on through segment 13.
  private static synchronized Path videoEndsBeforeAudioSource() throws Exception {
    var source = seekableSources.resolve("video-ends-before-audio.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=64",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=84",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The video of the source whose video ends before its audio, beside two 84 s tracks of AAC: its
  // pink noise, then a 440 Hz tone.
  private static synchronized Path videoEndsBeforeTwoAudioTracksSource() throws Exception {
    var source = seekableSources.resolve("video-ends-before-two-audio-tracks.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=64",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=84",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=48000:duration=84",
              "-map",
              "0:v",
              "-map",
              "1:a",
              "-map",
              "2:a",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The source whose video ends before its audio, with AC-3 audio that turns from stereo to 5.1 at
  // 70 s, inside segment 11: the audio decoder's frames change layout after the video's end.
  private static synchronized Path videoEndsBeforeAudioThatChangesLayoutSource() throws Exception {
    var source = seekableSources.resolve("video-ends-before-audio-that-changes-layout.mp4");
    if (!generatedSeekableSources.contains(source)) {
      var stereo = seekableSources.resolve("stereo-before-the-layout-change.ac3");
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=70,pan=stereo|c0=c0|c1=c0",
              "-c:a",
              "ac3"),
          stereo);
      var surround = seekableSources.resolve("surround-after-the-layout-change.ac3");
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=14,pan=5.1|c0=c0|c1=c0|c2=c0|c3=c0|c4=c0|c5=c0",
              "-c:a",
              "ac3"),
          surround);
      var audio = seekableSources.resolve("audio-that-changes-layout.ac3");
      Files.write(audio, Files.readAllBytes(stereo));
      Files.write(audio, Files.readAllBytes(surround), StandardOpenOption.APPEND);
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=64",
              "-i",
              audio.toString(),
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "copy"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s, and 5.1 AC-3 whose six channels play 300
  // to 800 Hz at half of full scale, both for 12 s: a downmix that sums them can exceed full scale.
  private static synchronized Path loudSurroundAc3Source() throws Exception {
    return toneSource("loud-surround.mp4", "5.1", List.of("-c:a", "ac3", "-b:a", "448k"));
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s, and 16-bit 7.1(wide) FLAC whose eight
  // channels play 300 to 1,000 Hz at half of full scale, both for 12 s.
  private static synchronized Path wideSevenPointOneFlacSource() throws Exception {
    return toneSource(
        "wide-seven-point-one.mkv", "7.1(wide)", List.of("-c:a", "flac", "-sample_fmt", "s16"));
  }

  // 12 s of H.264 and of a tone on each channel of the layout, from 300 Hz up in steps of 100 Hz.
  private static Path toneSource(String name, String layout, List<String> audio) throws Exception {
    var channels = layout.equals("5.1") ? 6 : 8;
    var source = seekableSources.resolve(name);
    if (!generatedSeekableSources.contains(source)) {
      var tones =
          IntStream.range(0, channels)
              .mapToObj(channel -> "0.5*sin(2*PI*" + (300 + 100 * channel) + "*t)")
              .collect(Collectors.joining("|"));
      var arguments =
          new ArrayList<>(
              List.of(
                  "-f",
                  "lavfi",
                  "-i",
                  "testsrc=size=64x36:rate=24:duration=12",
                  "-f",
                  "lavfi",
                  "-i",
                  "aevalsrc=" + tones + ":s=48000:d=12:c=" + layout,
                  "-c:v",
                  "libx264",
                  "-g",
                  "48",
                  "-keyint_min",
                  "48"));
      arguments.addAll(audio);
      runFfmpeg(arguments, source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s for 12 s, and AC-3 that plays 440 Hz in
  // mono for 6 s and then 440 Hz on the left and 880 Hz on the right for 6 s.
  private static synchronized Path monoThenStereoSource() throws Exception {
    var source = seekableSources.resolve("mono-then-stereo.mp4");
    if (!generatedSeekableSources.contains(source)) {
      var mono = seekableSources.resolve("six-seconds-of-mono.ac3");
      runFfmpeg(List.of("-f", "lavfi", "-i", "sine=f=440:r=48000:d=6", "-c:a", "ac3"), mono);
      var stereo = seekableSources.resolve("six-seconds-of-stereo.ac3");
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "sine=f=440:r=48000:d=6",
              "-f",
              "lavfi",
              "-i",
              "sine=f=880:r=48000:d=6",
              "-filter_complex",
              "[0][1]join=inputs=2:channel_layout=stereo",
              "-c:a",
              "ac3"),
          stereo);
      var audio = seekableSources.resolve("mono-then-stereo.ac3");
      Files.write(audio, Files.readAllBytes(mono));
      Files.write(audio, Files.readAllBytes(stereo), StandardOpenOption.APPEND);
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=12",
              "-i",
              audio.toString(),
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "copy"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s, and 16-bit stereo FLAC at 96 kHz of a
  // 1 kHz tone at 99% of full scale, both for 12 s.
  private static synchronized Path loudIntegerStereoFlacSource() throws Exception {
    var source = seekableSources.resolve("loud-integer-stereo-flac.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=12",
              "-f",
              "lavfi",
              "-i",
              "aevalsrc=0.99*sin(2*PI*1000*t)|0.99*sin(2*PI*1000*t):s=96000:d=12:c=stereo",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "flac",
              "-sample_fmt",
              "s16"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s, and 16-bit 5.1 FLAC at 96 kHz whose six
  // channels play 300 to 800 Hz, both for 12 s.
  private static synchronized Path integerSurroundFlacSource() throws Exception {
    var source = seekableSources.resolve("integer-surround-flac.mkv");
    if (!generatedSeekableSources.contains(source)) {
      var arguments =
          new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=24:duration=12"));
      for (var frequency = 300; frequency <= 800; frequency += 100) {
        arguments.addAll(List.of("-f", "lavfi", "-i", "sine=f=" + frequency + ":r=96000:d=12"));
      }

      arguments.addAll(
          List.of(
              "-filter_complex",
              "[1][2][3][4][5][6]join=inputs=6:channel_layout=5.1[a]",
              "-map",
              "0:v",
              "-map",
              "[a]",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "flac",
              "-sample_fmt",
              "s16"));
      runFfmpeg(arguments, source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The source whose video ends before its audio, with quad(side) AC-3 audio whose four channels
  // play 300, 500, 700 and 900 Hz.
  private static synchronized Path videoEndsBeforeQuadSideAudioSource() throws Exception {
    var source = seekableSources.resolve("video-ends-before-quad-side-audio.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=64",
              "-f",
              "lavfi",
              "-i",
              "sine=f=300:r=48000:d=84",
              "-f",
              "lavfi",
              "-i",
              "sine=f=500:r=48000:d=84",
              "-f",
              "lavfi",
              "-i",
              "sine=f=700:r=48000:d=84",
              "-f",
              "lavfi",
              "-i",
              "sine=f=900:r=48000:d=84",
              "-filter_complex",
              "[1][2][3][4]join=inputs=4:channel_layout=quad(side)[a]",
              "-map",
              "0:v",
              "-map",
              "[a]",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "ac3",
              "-b:a",
              "384k"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The source whose video ends before its audio, with AC-3 audio that plays 440 Hz in mono until
  // 70 s and then 440 Hz on the left and 880 Hz on the right.
  private static synchronized Path videoEndsBeforeAudioThatTurnsFromMonoToStereoSource()
      throws Exception {
    var source = seekableSources.resolve("video-ends-before-audio-that-turns-stereo.mp4");
    if (!generatedSeekableSources.contains(source)) {
      var mono = seekableSources.resolve("mono-before-the-turn.ac3");
      runFfmpeg(List.of("-f", "lavfi", "-i", "sine=f=440:r=48000:d=70", "-c:a", "ac3"), mono);
      var stereo = seekableSources.resolve("stereo-after-the-turn.ac3");
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "sine=f=440:r=48000:d=14",
              "-f",
              "lavfi",
              "-i",
              "sine=f=880:r=48000:d=14",
              "-filter_complex",
              "[0][1]join=inputs=2:channel_layout=stereo",
              "-c:a",
              "ac3"),
          stereo);
      var audio = seekableSources.resolve("audio-that-turns-stereo.ac3");
      Files.write(audio, Files.readAllBytes(mono));
      Files.write(audio, Files.readAllBytes(stereo), StandardOpenOption.APPEND);
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=64",
              "-i",
              audio.toString(),
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "copy"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The source whose video ends before its audio, with a title that names a time base no stream
  // has, a comment that reads as a packet of stream 0 ending far past the source's end, and a tag
  // whose name prints FFmpeg's stream mapping header on a line of its own before a packet's record.
  // FFmpeg writes all three to its error output among its logs, where the framecrc goes too.
  private static synchronized Path videoEndsBeforeAudioSourceWithFramecrcShapedMetadata()
      throws Exception {
    var source = seekableSources.resolve("video-ends-before-audio-framecrc-metadata-tags.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-i",
              videoEndsBeforeAudioSource().toString(),
              "-c",
              "copy",
              "-movflags",
              "use_metadata_tags",
              "-metadata",
              "title=Sample #tb 0: 1/1000000000",
              "-metadata",
              "comment=0, 999999999, 999999999, 1, 1000, 0x0a1b2c3d",
              "-metadata",
              "x\nStream mapping:\nrecord=0, 888888888, 888888888, 1, 1000, 0x0a1b2c3d"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // Pads the encoded audio up to the end of the job's last advertised segment of 6 s.
  private static void paddedTo(VariantJob.Builder job, int segmentCount) {
    job.getExecutionBuilder().setMediaSegmentCount(segmentCount);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(segmentCount * 6L);
    job.getDecisionBuilder().getAudioBuilder().setPadWithSilenceToAdvertisedEnd(true);
  }

  // A job that encodes the audio of the source whose audio ends 80 s before its video into this
  // codec at two channels and pads it, holding the last frame too when it encodes the video.
  private static VariantJob.Builder audioEndsLongBeforeVideoPaddedJob(
      Path source, TranscodeMode mode, String codec) {
    var job = seekableSourceJob(source, mode);
    paddedTo(job, AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT);
    if (mode == TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE) {
      job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    }

    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec(codec)
        .setChannels(2)
        .setBitrateBitsPerSecond(192_000);
    return job;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s for 64 s, and pink noise as 5.1 AC-3 at
  // 384 kb/s for the audio's seconds: the video ends inside segment 10, and the audio runs on.
  private static synchronized Path videoEndsEarlyInItsAudioSource(int audioSeconds)
      throws Exception {
    var source =
        seekableSources.resolve("video-ends-64-s-into-" + audioSeconds + "-s-of-audio.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=64",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE
                  + ":duration="
                  + audioSeconds
                  + ",pan=5.1|c0=c0|c1=c0|c2=c0|c3=c0|c4=c0|c5=c0",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "ac3",
              "-b:a",
              "384k"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 64x36 and 30 fps with a keyframe every 2 s, and pink noise, both for 10 s.
  private static synchronized Path thirtyFramesPerSecondSource() throws Exception {
    var source = seekableSources.resolve("thirty-frames-per-second.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=30:duration=10",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=10",
              "-c:v",
              "libx264",
              "-g",
              "60",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // A stream copy session that encodes the FLAC source's mono audio to FLAC, from segment 0.
  private static VariantJob.Builder flacAudioEndsBeforeVideoJob(Path source) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getExecutionBuilder().setMediaSegmentCount(FLAC_SOURCE_SEGMENT_COUNT);
    job.getDecisionBuilder().getAudioBuilder().setCodec("flac").setChannels(1);
    return job;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s for 18 s, and a 440 Hz sine that ends at
  // 10 s as 16-bit mono FLAC, which decodes to the same samples wherever FFmpeg reads it.
  private static synchronized Path flacAudioEndsBeforeVideoSource() throws Exception {
    var source = seekableSources.resolve("flac-audio-ends-before-video.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=18",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=" + FLAC_SOURCE_SAMPLE_RATE + ":duration=10",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-c:a",
              "flac",
              "-sample_fmt",
              "s16"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The video of the FLAC source above, an 880 Hz sine that runs for the video's 18 s, then the
  // 440 Hz sine that ends at 10 s, both as 16-bit mono FLAC.
  private static synchronized Path flacSecondAudioEndsBeforeVideoSource() throws Exception {
    var source = seekableSources.resolve("flac-second-audio-ends-before-video.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=18",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=880:sample_rate=" + FLAC_SOURCE_SAMPLE_RATE + ":duration=18",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=" + FLAC_SOURCE_SAMPLE_RATE + ":duration=10",
              "-map",
              "0:v",
              "-map",
              "1:a",
              "-map",
              "2:a",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-c:a",
              "flac",
              "-sample_fmt",
              "s16"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // A job that downmixes the 5.1 source whose audio ends at 10 s to named stereo AAC through the
  // limiter, holding the last frame too when it encodes the video.
  private static VariantJob.Builder surroundAudioEndsBeforeVideoNamedStereoJob(
      Path source, TranscodeMode mode) {
    var job = seekableSourceJob(source, mode);
    if (mode == TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE) {
      job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    }

    job.getDecisionBuilder()
        .getAudioBuilder()
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO)
        .setBitrateBitsPerSecond(192_000);
    return job;
  }

  // H.264 at 64x36 and 60 fps, 360 frames whose last starts at 5.983 s, and 15 s of pink noise.
  private static synchronized Path sixtyFramesPerSecondEndingBeforeABoundarySource()
      throws Exception {
    var source = seekableSources.resolve("sixty-fps-ending-before-a-boundary.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=60:duration=5.99",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=15",
              "-c:v",
              "libx264",
              "-g",
              "120",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s, and pink noise, both for 90 s, with the
  // index at the front and only the first half of the file: FFmpeg reads the streams to where the
  // data stops, partway through, and exits cleanly.
  private static synchronized Path truncatedSource() throws Exception {
    var source = seekableSources.resolve("truncated.mp4");
    if (!generatedSeekableSources.contains(source)) {
      var whole = seekableSources.resolve("whole-before-truncation.mp4");
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=90",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=90",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "aac",
              "-movflags",
              "+faststart"),
          whole);
      var bytes = Files.readAllBytes(whole);
      Files.write(source, Arrays.copyOf(bytes, bytes.length / 2));
      generatedSeekableSources.add(source);
    }

    return source;
  }

  private static VariantJob.Builder surroundAudioEndsBeforeVideoJob(Path source) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getExecutionBuilder().setMediaSegmentCount(FLAC_SOURCE_SEGMENT_COUNT);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setCodec("ac3")
        .setChannels(2)
        .setBitrateBitsPerSecond(192_000);
    return job;
  }

  // H.264 at 64x36 and 24 fps with a keyframe every 2 s for 18 s, and pink noise that ends at 10 s
  // as 96 kHz 16-bit 5.1 FLAC.
  private static synchronized Path surroundAudioEndsBeforeVideoSource() throws Exception {
    var source = seekableSources.resolve("surround-audio-ends-before-video.mkv");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24:duration=18",
              "-f",
              "lavfi",
              "-i",
              "anoisesrc=color=pink:sample_rate=96000:amplitude=0.5:seed=0:duration=10,"
                  + "aformat=sample_fmts=s16:channel_layouts=5.1(side)",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-c:a",
              "flac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  private List<Packet> audioPacketsOf(MediaUploads uploads) throws Exception {
    return FfprobePackets.of(uploads.contentOf(uploads.names()), root).stream()
        .filter(Packet::isAudio)
        .toList();
  }

  // The first audio stream of the media, decoded to 16-bit little-endian samples.
  private byte[] decodedAudio(byte[] media) throws Exception {
    var file = Files.createTempFile(root, "decoded", ".media");
    Files.write(file, media);
    return decodedAudio(file, "0:a:0");
  }

  // The stream of the media that the map names, decoded to 16-bit little-endian samples.
  private byte[] decodedAudio(Path media, String map) throws Exception {
    var samples = Files.createTempFile(root, "decoded", ".s16le");
    runFfmpeg(List.of("-i", media.toString(), "-map", map, "-f", "s16le"), samples);
    return Files.readAllBytes(samples);
  }

  private static String segmentName(int number) {
    return "segment" + number + ".m4s";
  }

  // A job of the source whose audio ends at 10 s and whose video ends at 90 s. Its seven segments
  // end at 42 s, where the worker stops FFmpeg.
  private static VariantJob.Builder stoppedAtTheAdvertisedEnd(Path source, TranscodeMode mode) {
    var job = seekableSourceJob(source, mode);
    job.getExecutionBuilder().setMediaSegmentCount(SEGMENTS_BEFORE_THE_STOP);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(SEGMENTS_BEFORE_THE_STOP * 6L);
    job.getDecisionBuilder().getAudioBuilder().setStreamIndex(1);
    return job;
  }

  // The FFmpeg that reads the source writes the framecrc of the source's streams to its error
  // output, pipe:2. The FFmpeg that finds an encode's first picture also writes a framecrc to its
  // standard output, pipe:1.
  private static ProcessLauncher capturingTheFfmpegThatReadsTheSource(List<Process> ffmpegs) {
    var launcher = new ProcessBuilderLauncher();
    return (command, jobAttemptId) -> {
      var process = launcher.launch(command, jobAttemptId);
      if (command.contains("pipe:2")
          && Collections.indexOfSubList(command, List.of("-f", "framecrc", "pipe:1")) < 0) {
        ffmpegs.add(process);
      }

      return process;
    };
  }

  private static void assertTheWorkerEndedFfmpegWithSigterm(List<Process> ffmpegs) {
    assertThat(ffmpegs)
        .singleElement()
        .extracting(ffmpeg -> ffmpeg.onExit().join().exitValue())
        .isEqualTo(EXIT_CODE_OF_FFMPEG_ENDED_BY_SIGTERM);
  }

  private static VariantJob.Builder audioEndsLongBeforeVideoJob(Path source) {
    var job = seekableSourceJob(source, TranscodeMode.TRANSCODE_MODE_REMUX);
    job.getExecutionBuilder().setMediaSegmentCount(AUDIO_ENDS_LONG_BEFORE_VIDEO_SEGMENT_COUNT);
    return job;
  }

  // Where the first fragment whose video decode end reaches this media time ends in the output.
  private static int endOfTheFragmentWhoseVideoReaches(byte[] output, long seconds) {
    var movie = Mp4Samples.read(output);
    var video = movie.videoTrack();
    var mediaDataBoxes =
        TopLevelBoxes.of(output).stream().filter(box -> box.type().equals("mdat")).toList();
    for (var index = 0; index < movie.fragments().size(); index++) {
      var reaches =
          movie.fragments().get(index).samples().stream()
              .filter(sample -> sample.trackId() == video.trackId())
              .anyMatch(sample -> sample.end() >= seconds * video.timescale());
      if (reaches) {
        return mediaDataBoxes.get(index).end();
      }
    }

    throw new AssertionError("the video never reaches " + seconds + " s");
  }

  // H.264 at 23.976 fps with a keyframe every 2 s for 90 s, and a sine tone that ends at 10 s: 80 s
  // before the video, many times FFmpeg's muxer interleave bound.
  private static synchronized Path audioEndsLongBeforeVideoSource() throws Exception {
    var source = seekableSources.resolve("audio-ends-long-before-video.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24000/1001:duration=90",
              "-f",
              "lavfi",
              "-i",
              "sine=frequency=440:sample_rate=48000:duration=10",
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The media segment's video samples, read after the initialization segment, with the times that
  // its bytes carry.
  private static List<Mp4Samples.Sample> videoSamplesOf(MediaUploads uploads, String name) {
    return videoSamples(uploads.contentOf(List.of("init.mp4", name)));
  }

  // The media segment's samples, read after the initialization segment, for each track with its
  // timescale, with the times that its bytes carry.
  private static Map<Mp4Samples.Track, List<Mp4Samples.Sample>> samplesByTrackOf(
      MediaUploads uploads, String name) {
    var movie = Mp4Samples.read(uploads.contentOf(List.of("init.mp4", name)));
    return movie.tracks().values().stream()
        .collect(Collectors.toMap(Function.identity(), movie::samplesOf));
  }

  // H.264 at one frame per second with libx264's default B-frames and a keyframe every 6 s, and
  // pink noise for the whole 18 s.
  private static synchronized Path oneFramePerSecondSource() throws Exception {
    var source = seekableSources.resolve("one-frame-per-second.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=1:duration=18",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE + ":duration=18",
              "-c:v",
              "libx264",
              "-g",
              "6",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // H.264 at 23.976 fps with a keyframe every 48 frames (2.002 s), so that a stream copy's seek
  // to a segment boundary lands on a keyframe before it, and pink noise.
  private static synchronized Path keyframeBeforeBoundarySource() throws Exception {
    var source = seekableSources.resolve("keyframe-before-boundary.mp4");
    if (!generatedSeekableSources.contains(source)) {
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24000/1001",
              "-f",
              "lavfi",
              "-i",
              PINK_NOISE,
              "-t",
              String.valueOf(SEEKABLE_SOURCE_SECONDS),
              "-c:v",
              "libx264",
              "-g",
              "48",
              "-keyint_min",
              "48",
              "-c:a",
              "aac"),
          source);
      generatedSeekableSources.add(source);
    }

    return source;
  }

  // The first keyframe whose presentation time lies in the segment's interval on the 6 s grid: the
  // keyframe whose decode time the server sends as a stream copy's seek position.
  private static int firstKeyframeIndexOfSegment(List<VideoPacket> packets, int sequenceNumber) {
    var segmentStart = BigDecimal.valueOf((long) sequenceNumber * 6);
    return IntStream.range(0, packets.size())
        .filter(index -> packets.get(index).keyframe())
        .filter(index -> packets.get(index).presentationTime().compareTo(segmentStart) >= 0)
        .findFirst()
        .orElseThrow();
  }

  // The decode time that the worker's keyframe probe reports. The probe reads a Matroska
  // keyframe's decode time from its cue time, which is the keyframe's presentation time.
  private static BigDecimal probedDecodeTime(Path source, VideoPacket keyframe) {
    if (source.toString().endsWith(".mkv")) {
      return keyframe.presentationTime();
    }

    return keyframe.decodeTime();
  }

  // The source's video packets in decode order, on the zero-based timeline the producer groups on.
  private static List<VideoPacket> videoPacketsOnZeroBasedTimeline(Path source) throws Exception {
    var startTime = new BigDecimal(ffprobe(List.of("-show_entries", "format=start_time"), source));
    return videoPackets(source).stream()
        .map(packet -> packet.onTimelineStartingAt(startTime))
        .toList();
  }

  private static List<VideoPacket> videoPackets(Path media) throws Exception {
    var lines =
        ffprobe(
            List.of("-select_streams", "v:0", "-show_entries", "packet=pts_time,dts_time,flags"),
            media);
    return lines.lines().map(VideoPacket::parse).toList();
  }

  private static String ffprobe(List<String> arguments, Path media) throws Exception {
    var command =
        Stream.of(
                List.of("ffprobe", "-v", "error"),
                arguments,
                List.of("-of", "csv=p=0", media.toString()))
            .flatMap(List::stream)
            .toList();
    var process =
        new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try {
      var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("ffprobe finished").isTrue();
      assertThat(process.exitValue()).as("ffprobe exit code").isZero();
      return output.strip();
    } finally {
      process.destroyForcibly();
    }
  }

  private static void setSeekPosition(TranscodeExecution.Builder execution, BigDecimal seconds) {
    var whole = seconds.setScale(0, RoundingMode.FLOOR);
    execution
        .getSeekPositionBuilder()
        .setSeconds(whole.longValueExact())
        .setNanos(seconds.subtract(whole).movePointRight(9).intValueExact());
  }

  // A video packet's times in seconds, as ffprobe prints them.
  private record VideoPacket(BigDecimal presentationTime, BigDecimal decodeTime, boolean keyframe) {

    private static VideoPacket parse(String line) {
      var fields = line.split(",", -1);
      var presentationTime = new BigDecimal(fields[0]);
      var decodeTime = "N/A".equals(fields[1]) ? presentationTime : new BigDecimal(fields[1]);
      return new VideoPacket(presentationTime, decodeTime, fields[2].startsWith("K"));
    }

    private VideoPacket onTimelineStartingAt(BigDecimal startTime) {
      return new VideoPacket(
          presentationTime.subtract(startTime), decodeTime.subtract(startTime), keyframe);
    }

    private boolean showsBefore(VideoPacket other) {
      return presentationTime.compareTo(other.presentationTime) < 0;
    }
  }

  private static void withVideo(VariantJob.Builder job, VideoDecision.Builder video) {
    job.getDecisionBuilder().setVideo(video);
  }

  // A copy of the source's H.264, or an H.264 encode at the level its variant needs, as the mode
  // says.
  private static VideoDecision.Builder h264VideoFor(TranscodeMode mode, H264Source source) {
    return switch (mode) {
      case TRANSCODE_MODE_VIDEO_TRANSCODE, TRANSCODE_MODE_FULL_TRANSCODE ->
          forcedSoftwareEncode("h264", source.variantLevel());
      default -> copiedVideo(source.codecString());
    };
  }

  private record H264Source(String codecString, int variantLevel) {}

  // An 8-bit encode of the codec family that forces the level, with the codec string that the
  // worker's encoder writes for it: High for H.264, and Main at the Main tier for H.265 and AV1.
  private static VideoDecision.Builder forcedSoftwareEncode(String codecFamily, int level) {
    var video =
        VideoDecision.newBuilder()
            .setStreamIndex(0)
            .setMode(VideoMode.VIDEO_MODE_ENCODE)
            .setLevel(level)
            .setSourceDynamicRange(VideoDynamicRange.getDefaultInstance())
            .setOutputDynamicRange(sdrDynamicRange());
    return switch (codecFamily) {
      case "h264" ->
          video
              .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264)
              .setCodecProfile(VideoCodecProfile.VIDEO_CODEC_PROFILE_H264_HIGH)
              .setCodecString(String.format(Locale.ROOT, "avc1.6400%02X", level));
      case "hevc" ->
          video
              .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
              .setCodecProfile(VideoCodecProfile.VIDEO_CODEC_PROFILE_HEVC_MAIN)
              .setTier(VideoCodecTier.VIDEO_CODEC_TIER_MAIN)
              .setCodecString(String.format(Locale.ROOT, "hvc1.1.6.L%d.90", level * 3));
      case "av1" ->
          video
              .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1)
              .setCodecProfile(VideoCodecProfile.VIDEO_CODEC_PROFILE_AV1_MAIN)
              .setTier(VideoCodecTier.VIDEO_CODEC_TIER_MAIN)
              .setCodecString(
                  String.format(Locale.ROOT, "av01.0.%02dM.08", av1SequenceLevelIndex(level)));
      default -> throw new AssertionError("No software encoder for " + codecFamily);
    };
  }

  // AV1 numbers levels 2.0 to 7.3 from 0, four minor levels to each major level.
  private static int av1SequenceLevelIndex(int level) {
    return (level / 10 - 2) * 4 + level % 10;
  }

  private MediaUploads execute(FfmpegTranscodeEngine engine, Path sourceRoot, VariantJob job)
      throws Exception {
    return execute(engine, sourceRoot, job, _ -> {});
  }

  // Calls uploadStarted with each upload's name once the control plane reads its metadata.
  private MediaUploads execute(
      FfmpegTranscodeEngine engine, Path sourceRoot, VariantJob job, Consumer<String> uploadStarted)
      throws Exception {
    return executeToCompletion(engine, sourceRoot, job, uploadStarted).uploads();
  }

  private CompletedExecution executeToCompletion(
      FfmpegTranscodeEngine engine, Path sourceRoot, VariantJob job) throws Exception {
    return executeToCompletion(engine, sourceRoot, job, _ -> {});
  }

  private CompletedExecution executeToCompletion(
      FfmpegTranscodeEngine engine, Path sourceRoot, VariantJob job, Consumer<String> uploadStarted)
      throws Exception {
    try (var controlPlane = new MediaControlPlane(uploadStarted);
        var worker = workerBuilder(sourceRoot).engine(engine).ffprobe(probeExecutor()).build()) {
      worker.start("127.0.0.1", controlPlane.port());
      var registeredWorker = controlPlane.registration.get(5, TimeUnit.SECONDS).getWorker();
      controlPlane.responses.onNext(
          EstablishWorkerSessionResponse.newBuilder()
              .setStartVariant(
                  StartVariantCommand.newBuilder()
                      .setTarget(registeredWorker)
                      .setJob(asTheServerSendsIt(job)))
              .build());

      var report = controlPlane.completed.get(JOB_LIMIT.toSeconds(), TimeUnit.SECONDS);
      assertThat(report.getJobAttemptId()).isEqualTo(job.getJobAttemptId());
      return new CompletedExecution(
          report,
          new MediaUploads(List.copyOf(controlPlane.names), Map.copyOf(controlPlane.segments)),
          List.copyOf(controlPlane.progress),
          controlPlane.completedAt.get());
    }
  }

  private record CompletedExecution(
      JobAttemptCompleted report,
      MediaUploads uploads,
      List<TimedProgress> progress,
      long completedAtNanos) {

    // The longest time between two progress reports, or between the last one and the completion.
    Duration longestSilence() {
      var times = new ArrayList<Long>();
      progress.forEach(report -> times.add(report.receivedAtNanos()));
      times.add(completedAtNanos);
      return IntStream.range(1, times.size())
          .mapToObj(index -> Duration.ofNanos(times.get(index) - times.get(index - 1)))
          .max(Comparator.naturalOrder())
          .orElseThrow();
    }

    // The longest time between two reports that the output's end grew, or between the last one
    // and the completion.
    Duration longestTimeWithoutOutput() {
      var times =
          new ArrayList<>(
              progress.stream()
                  .filter(timed -> timed.report().hasOutputEnd())
                  .map(TimedProgress::receivedAtNanos)
                  .toList());
      times.add(completedAtNanos);
      return IntStream.range(1, times.size())
          .mapToObj(index -> Duration.ofNanos(times.get(index) - times.get(index - 1)))
          .max(Comparator.naturalOrder())
          .orElseThrow();
    }
  }

  // A progress report and when the control plane received it, on System.nanoTime.
  private record TimedProgress(long receivedAtNanos, JobAttemptProgress report) {

    LongStream ffmpegBytesRead() {
      return report.hasFfmpegBytesRead()
          ? LongStream.of(report.getFfmpegBytesRead())
          : LongStream.empty();
    }

    Duration outputEnd() {
      var end = report.getOutputEnd();
      return Duration.ofSeconds(end.getSeconds(), end.getNanos());
    }
  }

  private static SourceStreamWithoutSamples streamWithoutSamples(
      int streamIndex, Duration readFrom) {
    var stream = SourceStreamWithoutSamples.newBuilder().setStreamIndex(streamIndex);
    stream.getReadFromBuilder().setSeconds(readFrom.getSeconds()).setNanos(readFrom.getNano());
    return stream.build();
  }

  private static SourceStreamEnd streamEnd(int streamIndex, Duration endTime) {
    var streamEnd = SourceStreamEnd.newBuilder().setStreamIndex(streamIndex);
    streamEnd.getEndTimeBuilder().setSeconds(endTime.getSeconds()).setNanos(endTime.getNano());
    return streamEnd.build();
  }

  private FailedExecution executeExpectingFailure(
      FfmpegTranscodeEngine engine, Path sourceRoot, VariantJob job) throws Exception {
    return executeExpectingFailure(workerBuilder(sourceRoot).engine(engine), job);
  }

  // The worker probes the audio stream that the job names before it starts the attempt.
  private FailedExecution executeProbedJobExpectingFailure(
      FfmpegTranscodeEngine engine, Path sourceRoot, VariantJob job) throws Exception {
    return executeExpectingFailure(
        workerBuilder(sourceRoot).engine(engine).ffprobe(probeExecutor()), job);
  }

  private FailedExecution executeExpectingFailure(
      TranscodeWorker.TranscodeWorkerBuilder workerBuilder, VariantJob job) throws Exception {
    try (var controlPlane = new MediaControlPlane(_ -> {});
        var worker = workerBuilder.build()) {
      worker.start("127.0.0.1", controlPlane.port());
      var registeredWorker = controlPlane.registration.get(5, TimeUnit.SECONDS).getWorker();
      controlPlane.responses.onNext(
          EstablishWorkerSessionResponse.newBuilder()
              .setStartVariant(
                  StartVariantCommand.newBuilder()
                      .setTarget(registeredWorker)
                      .setJob(asTheServerSendsIt(job)))
              .build());

      var report =
          CompletableFuture.anyOf(controlPlane.failed, controlPlane.completed)
              .get(JOB_LIMIT.toSeconds(), TimeUnit.SECONDS);
      assertThat(report).as("the attempt's report").isInstanceOf(JobAttemptFailed.class);
      var failure = controlPlane.failed.join();
      return new FailedExecution(
          failure,
          new MediaUploads(List.copyOf(controlPlane.names), Map.copyOf(controlPlane.segments)),
          List.copyOf(controlPlane.progress),
          controlPlane.failedAt.get());
    }
  }

  private record FailedExecution(
      JobAttemptFailed failure,
      MediaUploads uploads,
      List<TimedProgress> progress,
      long failedAtNanos) {

    // How long before the moment the last report arrived that the output's end grew.
    Duration timeWithoutOutputBefore(long nanos) {
      return progress.stream()
          .filter(timed -> timed.report().hasOutputEnd())
          .filter(timed -> timed.receivedAtNanos() < nanos)
          .map(timed -> Duration.ofNanos(nanos - timed.receivedAtNanos()))
          .min(Comparator.naturalOrder())
          .orElseThrow();
    }

    // How long after the moment the last progress report arrived; negative when it came before.
    Duration lastProgressAfter(long nanos) {
      return Duration.ofNanos(progress.getLast().receivedAtNanos() - nanos);
    }
  }

  // A job from a later segment that encodes video and names no keyframe search time carries what
  // the server sends: the search time half a second before the first segment's start, beside the
  // seek position of a keyframe that the server stores (ADR 0037, seek).
  private static VariantJob asTheServerSendsIt(VariantJob job) {
    var execution = job.getExecution();
    var mode = job.getDecision().getMode();
    var encodesVideo =
        mode == TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE
            || mode == TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE;
    if (!encodesVideo
        || execution.getStartSequenceNumber() == 0
        || execution.hasReadFromLastKeyframePresentingAtOrBefore()) {
      return job;
    }

    var searchTime = firstSegmentStartOf(execution).minus(new BigFraction(1, 2));
    var nanoseconds = new BigFraction(1, 1_000_000_000).ticksIn(searchTime);
    var sent = job.toBuilder();
    sent.getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(nanoseconds / 1_000_000_000)
        .setNanos((int) (nanoseconds % 1_000_000_000));
    return sent.build();
  }

  private static BigFraction firstSegmentStartOf(TranscodeExecution execution) {
    var number = execution.getStartSequenceNumber();
    var period = execution.getTargetSegmentDurationSeconds();
    if (execution.getSegmentStartTicksCount() > 0) {
      var timeBase = execution.getSegmentStartTimeBase();
      return new BigFraction(timeBase.getNumerator(), timeBase.getDenominator())
          .times(execution.getSegmentStartTicks(number));
    }

    return new BigFraction((long) period * number, 1);
  }

  // Runs the job until the worker reports that its attempt completed or failed.
  private EndedExecution executeToItsEnd(
      FfmpegTranscodeEngine engine, Path sourceRoot, VariantJob job) throws Exception {
    try (var controlPlane = new MediaControlPlane(_ -> {});
        var worker = workerBuilder(sourceRoot).engine(engine).ffprobe(probeExecutor()).build()) {
      worker.start("127.0.0.1", controlPlane.port());
      var registeredWorker = controlPlane.registration.get(5, TimeUnit.SECONDS).getWorker();
      controlPlane.responses.onNext(
          EstablishWorkerSessionResponse.newBuilder()
              .setStartVariant(
                  StartVariantCommand.newBuilder()
                      .setTarget(registeredWorker)
                      .setJob(asTheServerSendsIt(job)))
              .build());

      var failure = awaitTheAttemptsEnd(controlPlane);
      return new EndedExecution(
          failure.map(JobAttemptFailed::getFailure),
          new MediaUploads(List.copyOf(controlPlane.names), Map.copyOf(controlPlane.segments)));
    }
  }

  // The control plane fails the completion when the worker reports a failure, after it has taken
  // the failure, and when the stream itself fails, which is no outcome of the attempt.
  private static Optional<JobAttemptFailed> awaitTheAttemptsEnd(MediaControlPlane controlPlane)
      throws Exception {
    try {
      controlPlane.completed.get(JOB_LIMIT.toSeconds(), TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      if (!controlPlane.failed.isDone()) {
        throw e;
      }
    }

    return Optional.ofNullable(controlPlane.failed.getNow(null));
  }

  // An attempt's uploads, and the failure that it reported in place of a completion.
  private record EndedExecution(Optional<JobAttemptFailure> failure, MediaUploads uploads) {}

  private static List<String> uploadNames(int mediaSegmentCount) {
    return Stream.concat(
            Stream.of("init.mp4"),
            IntStream.range(0, mediaSegmentCount).mapToObj(number -> "segment" + number + ".m4s"))
        .toList();
  }

  private static FfmpegTranscodeEngine engine(TranscodeCapabilityService capabilities) {
    return engine(capabilities, new ProcessBuilderLauncher());
  }

  private static FfmpegTranscodeEngine engine(
      TranscodeCapabilityService capabilities, ProcessLauncher launcher) {
    return engine(capabilities, launcher, FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT);
  }

  private static FfmpegTranscodeEngine engine(
      TranscodeCapabilityService capabilities, ProcessLauncher launcher, Duration stallTimeout) {
    return FfmpegTranscodeEngine.builder()
        .commandBuilder(new FfmpegCommandBuilder("ffmpeg", DEFAULT_FRAGMENTATION_TARGET))
        .capabilityService(capabilities)
        .launcher(launcher)
        .encoderStallTimeout(stallTimeout)
        .build();
  }

  // SVT-AV1's output bytes differ from run to run under its production threading. At a level of
  // parallelism of one (lp=1), two encodes of the same input write the same bytes, which a
  // comparison with a reference encode needs.
  private static ProcessLauncher withSvtAv1ParallelismOfOne(ProcessLauncher launcher) {
    return (command, jobAttemptId) -> {
      var parameters = command.indexOf("-svtav1-params") + 1;
      assertThat(parameters).as("the SVT-AV1 command sets encoder parameters").isPositive();
      var adjusted = new ArrayList<>(command);
      adjusted.set(parameters, command.get(parameters) + ":lp=1");
      return launcher.launch(adjusted, jobAttemptId);
    };
  }

  // A tiny H.264 and AAC source for more than a thousand 1 s segments, recorded once.
  private static synchronized Path longSource() throws Exception {
    if (longSource == null) {
      var source = longSources.resolve("long.mp4");
      runFfmpeg(
          List.of(
              "-f",
              "lavfi",
              "-i",
              "testsrc=size=64x36:rate=24000/1001",
              "-f",
              "lavfi",
              "-i",
              "anullsrc=channel_layout=mono:sample_rate=48000",
              "-t",
              String.valueOf(LONG_SOURCE_SECONDS),
              "-c:v",
              "libx264",
              "-preset",
              "ultrafast",
              "-c:a",
              "aac",
              "-b:a",
              "16k"),
          source);
      longSource = source;
    }

    return longSource;
  }

  // The build writes a sibling file, which takes the fixture's name only once the build succeeds,
  // so that a later case builds the fixture again instead of reading a failed build's output.
  private static synchronized Path buildFixtureOnce(Path fixture, FixtureBuild build)
      throws Exception {
    if (Files.exists(fixture)) {
      return fixture;
    }

    try (var partial =
        new PartialFile(fixture.resolveSibling("partial-" + fixture.getFileName()))) {
      build.writeTo(partial.path());
      Files.move(partial.path(), fixture, StandardCopyOption.ATOMIC_MOVE);
    }

    return fixture;
  }

  @FunctionalInterface
  private interface FixtureBuild {
    void writeTo(Path output) throws Exception;
  }

  // Closing deletes what a failed build wrote. A failure to delete the file joins the build's own
  // failure as a suppressed exception instead of replacing that failure.
  private record PartialFile(Path path) implements AutoCloseable {
    @Override
    public void close() throws IOException {
      Files.deleteIfExists(path);
    }
  }

  private static void runFfmpeg(List<String> arguments, Path output) throws Exception {
    runToCompletion(
        Stream.of(
                List.of("ffmpeg", "-nostdin", "-v", "error", "-y"),
                arguments,
                List.of(output.toString()))
            .flatMap(List::stream)
            .toList(),
        output);
  }

  // Returns the command's combined output after it exits successfully. A command still running
  // after two minutes fails with a report of how far it got.
  private static String runToCompletion(List<String> command, Path... outputs) throws Exception {
    var log = Files.createTempFile(longSources, command.getFirst(), ".log");
    var started = System.nanoTime();
    try (var owned =
        new OwnedProcess(
            new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start())) {
      var process = owned.process();
      if (!process.waitFor(2, TimeUnit.MINUTES)) {
        throw new AssertionError(
            UnfinishedCommand.builder()
                .command(command)
                .process(process)
                .ranFor(
                    Duration.ofNanos(System.nanoTime() - started).truncatedTo(ChronoUnit.MILLIS))
                .log(log)
                .outputs(List.of(outputs))
                .build()
                .report());
      }

      var output = Files.readString(log);
      assertThat(process.exitValue()).as(output).isZero();
      return output;
    }
  }

  // Closing kills the process and waits for it to end, because buildFixtureOnce deletes a failed
  // build's file next. join() does not return on an interrupt, which stays set for the caller. A
  // process that outlasts the guard fails the call, as a suppressed exception when the call has
  // already failed.
  private record OwnedProcess(Process process) implements AutoCloseable {
    private static final Duration EXIT_AFTER_KILL_GUARD = Duration.ofMinutes(1);

    @Override
    public void close() {
      try {
        process
            .destroyForcibly()
            .onExit()
            .orTimeout(EXIT_AFTER_KILL_GUARD.toMillis(), TimeUnit.MILLISECONDS)
            .join();
      } catch (CompletionException timeout) {
        throw new AssertionError(
            "PID %d was still running %s after it was killed"
                .formatted(process.pid(), EXIT_AFTER_KILL_GUARD),
            timeout);
      }
    }
  }

  // A command that is still running, with what it has done so far: its run time and CPU time, the
  // size of each output it writes, and the end of its log. A file that cannot be read says so in
  // the report, so that the timeout still fails with the rest of the report.
  @Builder
  private record UnfinishedCommand(
      List<String> command, Process process, Duration ranFor, Path log, List<Path> outputs) {

    private static final int LOG_TAIL_LINES = 40;

    String report() {
      var report = new ArrayList<String>();
      report.add("%s did not finish: %s".formatted(command.getFirst(), String.join(" ", command)));
      report.add("It ran for %s and used %s of CPU time.".formatted(ranFor, cpuTime()));
      for (var output : outputs) {
        report.add(sizeOf(output));
      }

      report.add(sizeOf(log));
      report.add("The end of its log:");
      report.addAll(lastLines(log));
      return String.join(System.lineSeparator(), report);
    }

    private String cpuTime() {
      return process.info().totalCpuDuration().map(Duration::toString).orElse("an unknown amount");
    }

    private static String sizeOf(Path file) {
      if (Files.notExists(file)) {
        return file + " does not exist";
      }

      try {
        return "%s holds %d bytes".formatted(file, Files.size(file));
      } catch (IOException exception) {
        return "%s could not be measured: %s".formatted(file, exception);
      }
    }

    private static List<String> lastLines(Path log) {
      try {
        var lines = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).lines().toList();
        return lines.subList(Math.max(0, lines.size() - LOG_TAIL_LINES), lines.size());
      } catch (IOException exception) {
        return List.of("The log could not be read: " + exception);
      }
    }
  }

  private Path playable(byte[] content) throws Exception {
    var media = Files.createTempFile(root, "uploaded", ".mp4");
    Files.write(media, content);
    return media;
  }

  private static void assertDecodes(Path media) throws Exception {
    runFfmpeg(List.of("-xerror", "-i", media.toString(), "-f", "null"), Path.of("-"));
  }

  private static ProbeAttemptResult keyframeProbe(Path source) {
    return probeExecutor().probe(source, keyframeRequest()).getResult();
  }

  private ProbeAttemptReport packetScanThroughWorker(Path source) throws Exception {
    return BitrateScanChunks.throughWorker(source, packetScanRequest(), probeExecutor());
  }

  private static FfprobeExecutor probeExecutor() {
    return FfprobeExecutor.forBinaries(Path.of("ffprobe"), Path.of("ffmpeg"));
  }

  private static ProbeRequest packetScanRequest() {
    return keyframeRequest().toBuilder().setScanKeyframePackets(true).build();
  }

  // Each pass serves one read of the FIFO and then waits for that reader to exit. An open for
  // writing returns while any process still holds the FIFO for reading. Without the wait the next
  // pass would open against the reader just served and its write would fail once that reader
  // exits. A reader that opens the FIFO before the failed pass closes it reads the end of an empty
  // file.
  private static void serveUntilThePacketScanOpens(
      Path fifo, byte[] media, CompletableFuture<ProcessHandle> scanReady) {
    while (!Thread.currentThread().isInterrupted()) {
      var reader = Optional.<ProcessHandle>empty();
      // Opening a FIFO for writing waits for a reader.
      try (var output = Files.newOutputStream(fifo)) {
        reader = processesNaming(fifo).findFirst();
        var scan = reader.filter(WorkerMediaSmokeTest::isPacketScan);
        if (scan.isPresent()) {
          scanReady.complete(scan.get());
          new CountDownLatch(1).await();
        }

        output.write(media);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      } catch (IOException _) {
        // A reader that exits before the write closes the pipe.
      }

      reader.ifPresent(process -> process.onExit().join());
    }
  }

  private static Optional<ProcessHandle> packetScanProcess(Path source) {
    return processesNaming(source).filter(WorkerMediaSmokeTest::isPacketScan).findFirst();
  }

  private static Stream<ProcessHandle> processesNaming(Path source) {
    return ProcessHandle.current()
        .descendants()
        .filter(process -> argumentsOf(process).contains(source.toString()));
  }

  private static boolean isPacketScan(ProcessHandle process) {
    return argumentsOf(process).contains("framecrc");
  }

  private static List<String> argumentsOf(ProcessHandle process) {
    return process.info().arguments().map(List::of).orElse(List.of());
  }

  private static ProbeRequest keyframeRequest() {
    return requestBuilder().setProbeVersion(FfprobeExecutor.PROBE_VERSION).build();
  }

  // MP4 sources that FFmpeg's stream copy writes: an empty edit that delays the video by 0.5 s,
  // an edit that starts the media between two keyframes, and a container start of 0.276009 s.
  // That start is 3,391.6 ticks of the video's 1/12288 s time base. Two more sources have negative
  // composition offsets (ctts version 1), one of them behind an empty edit.
  private Path keyframeSource(String fixture) throws Exception {
    var resource = getClass().getResource("/keyframes/" + fixture);
    var base = getClass().getResource("/keyframes/mp4-bframes-editlist.mp4");
    assertThat(base).isNotNull();
    var basePath = Path.of(base.toURI()).toString();
    return switch (fixture) {
      case EMPTY_EDIT_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(
            List.of(
                "-itsoffset",
                "0.5",
                "-i",
                basePath,
                "-i",
                basePath,
                "-map",
                "0:v",
                "-map",
                "1:a",
                "-c",
                "copy"),
            output);
        yield output;
      }
      case FRACTIONAL_START_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(List.of("-itsoffset", "0.3", "-i", basePath, "-c", "copy"), output);
        yield output;
      }
      case NEGATIVE_OFFSETS_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(
            List.of("-i", basePath, "-c", "copy", "-movflags", "+negative_cts_offsets"), output);
        yield output;
      }
      case NEGATIVE_OFFSETS_EMPTY_EDIT_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(
            List.of(
                "-itsoffset",
                "0.5",
                "-i",
                basePath,
                "-i",
                basePath,
                "-map",
                "0:v",
                "-map",
                "1:a",
                "-c",
                "copy",
                "-movflags",
                "+negative_cts_offsets"),
            output);
        yield output;
      }
      case REORDERED_AVI_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x36:rate=24:duration=6",
                "-c:v",
                "libx264",
                "-bf",
                "2",
                "-g",
                "48",
                "-pix_fmt",
                "yuv420p"),
            output);
        yield output;
      }
      case MOV_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(List.of("-i", basePath, "-c", "copy"), output);
        yield output;
      }
      case TRIMMED_START_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(List.of("-ss", "1", "-i", basePath, "-c", "copy"), output);
        yield output;
      }
      // The audio starts 25 s in. ffprobe reads a source for up to 200 s or 1 GB to find each
      // stream's parameters. FFmpeg reads for 5 s or 5 MB unless it is told otherwise. With its
      // defaults, FFmpeg does not know the audio's sample rate, and it refuses to write the audio.
      case LATE_AUDIO_SOURCE -> {
        var output = root.resolve(fixture);
        runFfmpeg(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc=size=64x36:rate=24:duration=30",
                "-itsoffset",
                "25",
                "-f",
                "lavfi",
                "-i",
                "sine=r=48000:d=5",
                "-map",
                "0:v",
                "-map",
                "1:a",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-c:a",
                "aac",
                "-f",
                "mpegts"),
            output);
        yield output;
      }
      default -> {
        assertThat(resource).as("fixture %s", fixture).isNotNull();
        yield Path.of(resource.toURI());
      }
    };
  }

  private static List<KeyframeTime> keyframeTimes(ProbeAttemptReport report) {
    var times = new ArrayList<KeyframeTime>();
    long presentation = 0;
    long decode = 0;
    for (var i = 0; i < report.getKeyframePresentationTimeDeltasCount(); i++) {
      presentation += report.getKeyframePresentationTimeDeltas(i);
      decode += report.getKeyframeDecodeTimeDeltas(i);
      times.add(new KeyframeTime(presentation, decode));
    }

    return times;
  }

  // The keyframe packets of the chosen stream as FFmpeg's -copyts -start_at_zero passes them to a
  // muxer, which is the contract's zero-based timeline. Only the chosen stream is mapped, as a job
  // attempt without audio maps it. -discard none keeps an MPEG-TS source's time zero at the
  // earliest start of every stream, as ADR 0037 requires; without it, FFmpeg starts the timeline at
  // the earliest mapped stream. framecrc adds the packet flags to every line whose packet is not
  // only a keyframe, and side data after them. A Matroska keyframe's decode time is its cue time,
  // which equals its presentation time. Each packet is its framecrc line's fields: the stream,
  // decode time, presentation time, duration, size and checksum, then any flags and side data.
  private static List<List<String>> muxedPackets(Path source, KeyframePositions positions)
      throws Exception {
    var process =
        new ProcessBuilder(
                "ffmpeg",
                "-hide_banner",
                "-nostdin",
                "-loglevel",
                "error",
                "-copyts",
                "-start_at_zero",
                "-discard",
                "none",
                "-i",
                source.toString(),
                "-map",
                "0:" + positions.getStreamIndex(),
                "-c",
                "copy",
                "-f",
                "framecrc",
                "-")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    var lines =
        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
            .lines()
            .toList();
    assertThat(process.waitFor(1, TimeUnit.MINUTES)).isTrue();
    assertThat(process.exitValue()).isZero();
    assertThat(lines)
        .contains(
            "#tb 0: %d/%d"
                .formatted(positions.getTimeBaseNumerator(), positions.getTimeBaseDenominator()));
    return lines.stream()
        .filter(line -> !line.startsWith("#"))
        .map(line -> Arrays.stream(line.split(",")).map(String::trim).toList())
        .toList();
  }

  private static List<KeyframeTime> packetKeyframes(Path source, KeyframePositions positions)
      throws Exception {
    var isMatroska = source.toString().endsWith(".mkv");
    var keyframes = new ArrayList<KeyframeTime>();
    for (var fields : muxedPackets(source, positions)) {
      var flags =
          fields.stream()
              .filter(field -> field.startsWith("F="))
              .findFirst()
              .map(field -> Integer.decode(field.substring("F=".length())))
              .orElse(1);
      if ((flags & 1) != 0) {
        var presentation = Long.parseLong(fields.get(2));
        var decode = isMatroska ? presentation : Long.parseLong(fields.get(1));
        keyframes.add(new KeyframeTime(presentation, decode));
      }
    }

    return keyframes;
  }

  // A source that a measurement test builds in the test's directory, or a keyframe fixture. Each
  // built source holds 4 s of 64x36 testsrc2 video at 24 fps with keyframes at 0, 0.7, 2.1 and
  // 3.3 s, between which FFmpeg adds one every 30 frames, and a 440 Hz tone at 48 kHz and a 660 Hz
  // tone at 44.1 kHz.
  private Path measuredSource(String name) throws Exception {
    var output = root.resolve(name);
    switch (name) {
      case MPEG2_TS_SOURCE ->
          runFfmpeg(
              measuredSourceArguments(
                  List.of("-c:v", "mpeg2video", "-bf", "2", "-c:a:0", "ac3", "-c:a:1", "mp2")),
              output);
      case MPEG2_TS_INSIDE_GROUP_SOURCE ->
          Files.write(
              output,
              startingInsideAGroupOfPictures(Files.readAllBytes(measuredSource(MPEG2_TS_SOURCE))));
      case SPARSE_CUES_SOURCE -> {
        var whole = root.resolve("every-cue.mkv");
        runFfmpeg(
            measuredSourceArguments(
                List.of(
                    "-c:v",
                    "libx264",
                    "-bf",
                    "2",
                    "-c:a:0",
                    "aac",
                    "-c:a:1",
                    "ac3",
                    "-write_crc32",
                    "0")),
            whole);
        Files.write(output, withSparseCues(Files.readAllBytes(whole)));
      }
      case AUDIO_COMPOSITION_OFFSETS_SOURCE ->
          runFfmpeg(
              measuredSourceArguments(
                  List.of(
                      "-c:v",
                      "libx264",
                      "-bf",
                      "2",
                      "-c:a",
                      "aac",
                      "-bsf:a",
                      "setts=pts=PTS+3072",
                      "-movflags",
                      "frag_keyframe+empty_moov+default_base_moof")),
              output);
      case MPEG4_AVI_SOURCE ->
          runFfmpeg(
              measuredSourceArguments(
                  List.of("-map", "-1", "-c:v", "mpeg4", "-bf", "0", "-c:a", "libmp3lame")),
              output);
      // -write_crc32 0 leaves out the CRC-32 elements that a moved block start would break.
      case H264_AC3_SOURCE ->
          runFfmpeg(
              measuredSourceArguments(
                  List.of("-c:v", "libx264", "-bf", "2", "-c:a", "ac3", "-write_crc32", "0")),
              output);
      case MOVED_AUDIO_BLOCK_SOURCE ->
          Files.write(
              output,
              withAudioBlockMovedLater(Files.readAllBytes(measuredSource(H264_AC3_SOURCE))));
      case AUDIO_BLOCK_ONE_TICK_EARLY_SOURCE ->
          Files.write(output, withAudioBlockOneTickEarly(measuredSource(H264_AC3_SOURCE)));
      default -> {
        return keyframeSource(name);
      }
    }

    return output;
  }

  private static List<String> measuredSourceArguments(List<String> codecs) {
    var arguments =
        new ArrayList<>(
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x36:rate=24:duration=4",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=48000:duration=4",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=660:sample_rate=44100:duration=4",
                "-map",
                "0",
                "-map",
                "1",
                "-map",
                "2",
                "-g",
                "30",
                "-force_key_frames",
                "0,0.7,2.1,3.3"));
    arguments.addAll(codecs);
    return arguments;
  }

  // The transport stream with its first three packets, which hold FFmpeg's SDT, PAT and PMT, and
  // its last two thirds, as a recording that starts inside a group of pictures: the video's first
  // packet is no keyframe.
  private static byte[] startingInsideAGroupOfPictures(byte[] transportStream) {
    var packets = transportStream.length / 188;
    var cut = packets / 3 * 188;
    var changed = new ByteArrayOutputStream();
    changed.write(transportStream, 0, 3 * 188);
    changed.write(transportStream, cut, transportStream.length - cut);
    return changed.toByteArray();
  }

  // The Matroska bytes with every other CuePoint turned into a Void element of the same size, and
  // with a MuxingApp and a WritingApp that no longer name libavformat, whose Cues list every video
  // keyframe. FFmpeg writes the Cues after the Clusters, and -write_crc32 0 leaves out the CRC-32
  // elements that the change would break.
  private static byte[] withSparseCues(byte[] matroska) {
    var changed = matroska.clone();
    var cues = lastIndexOf(changed, new byte[] {0x1C, 0x53, (byte) 0xBB, 0x6B});
    assertThat(cues).as("the Cues element").isPositive();
    var size = EbmlSize.at(changed, cues + 4);
    var position = cues + 4 + size.length();
    var end = position + Math.toIntExact(size.value());
    var points = 0;
    while (position < end) {
      assertThat(changed[position]).as("a CuePoint at %d", position).isEqualTo((byte) 0xBB);
      var body = EbmlSize.at(changed, position + 1);
      if (points++ % 2 == 1) {
        changed[position] = (byte) 0xEC;
      }

      position += 1 + body.length() + Math.toIntExact(body.value());
    }

    assertThat(position).as("the end of the Cues").isEqualTo(end);
    assertThat(points).as("the CuePoints").isGreaterThan(2);
    renameLibavformat(changed, new byte[] {0x4D, (byte) 0x80});
    renameLibavformat(changed, new byte[] {0x57, 0x41});
    return changed;
  }

  // The first element with the ID whose string starts with "Lavf" then starts with "Muxr".
  private static void renameLibavformat(byte[] matroska, byte[] id) {
    var name = "Lavf".getBytes(StandardCharsets.US_ASCII);
    for (var at = lastIndexOf(matroska, name); at >= 3; at = lastIndexOf(matroska, name, at - 1)) {
      if (matroska[at - 3] == id[0] && matroska[at - 2] == id[1]) {
        System.arraycopy("Muxr".getBytes(StandardCharsets.US_ASCII), 0, matroska, at, name.length);
        return;
      }
    }

    throw new AssertionError("No libavformat name under element " + HexFormat.of().formatHex(id));
  }

  // The Matroska bytes with the first block of track 2, the first audio track, that starts at or
  // after 1 s moved to 2.5 s, as a muxer that misplaces one audio frame writes it.
  private static byte[] withAudioBlockMovedLater(byte[] matroska) {
    var changed = matroska.clone();
    var blocks = ByteBuffer.wrap(changed);
    audioBlocks(changed).stream()
        .filter(block -> block.start(blocks) >= 1_000)
        .findFirst()
        .orElseThrow(() -> new AssertionError("No block of track 2 starts at or after 1 s"))
        .moveTo(blocks, 2_500);
    return changed;
  }

  // The Matroska bytes with two blocks of track 2 retimed around the keyframe that ffprobe lists
  // second: the last block that presents before the keyframe presents at the keyframe, and the
  // block after it presents 1 ms before the keyframe, as a muxer that rounds audio times unevenly
  // writes them. Each block moves by the milliseconds between its listed time and its new time,
  // so the codec delay that the demuxer subtracts from every AC-3 time does not matter.
  private static byte[] withAudioBlockOneTickEarly(Path matroska) throws Exception {
    var keyframe =
        ffprobe(List.of("-select_streams", "0", "-show_entries", "packet=pts,flags"), matroska)
            .lines()
            .map(line -> line.split(","))
            .filter(fields -> fields[1].startsWith("K"))
            .map(fields -> Long.parseLong(fields[0]))
            .skip(1)
            .findFirst()
            .orElseThrow();
    var listed =
        ffprobe(List.of("-select_streams", "1", "-show_entries", "packet=pts"), matroska)
            .lines()
            .map(line -> Long.parseLong(line.split(",")[0]))
            .toList();
    var lastBefore = Math.toIntExact(listed.stream().filter(time -> time < keyframe).count()) - 1;
    var changed = Files.readAllBytes(matroska);
    var blocks = ByteBuffer.wrap(changed);
    var audio = audioBlocks(changed);
    assertThat(audio).as("the blocks of track 2").hasSameSizeAs(listed);
    var atKeyframe = audio.get(lastBefore);
    var oneTickEarly = audio.get(lastBefore + 1);
    var atKeyframeStart = atKeyframe.start(blocks) + keyframe - listed.get(lastBefore);
    var oneTickEarlyStart = oneTickEarly.start(blocks) + keyframe - 1 - listed.get(lastBefore + 1);
    atKeyframe.moveTo(blocks, atKeyframeStart);
    oneTickEarly.moveTo(blocks, oneTickEarlyStart);
    return changed;
  }

  /**
   * One SimpleBlock of track 2: the position of its start in the file's bytes, and its Cluster's
   * Timestamp. A SimpleBlock holds its track number, then its start in milliseconds after its
   * Cluster's Timestamp as a signed 16-bit value.
   */
  private record AudioBlock(int startPosition, long clusterTime) {

    long start(ByteBuffer matroska) {
      return clusterTime + matroska.getShort(startPosition);
    }

    void moveTo(ByteBuffer matroska, long start) {
      var afterCluster = Math.toIntExact(start - clusterTime);
      assertThat(afterCluster)
          .as("the moved block's start after its Cluster's Timestamp")
          .isBetween((int) Short.MIN_VALUE, (int) Short.MAX_VALUE);
      matroska.putShort(startPosition, (short) afterCluster);
    }
  }

  // The SimpleBlocks of track 2 in the order that the file holds them.
  private static List<AudioBlock> audioBlocks(byte[] matroska) {
    var segment = 0;
    while (!hasElementId(matroska, segment, MATROSKA_SEGMENT_ID)) {
      segment = elementEnd(matroska, segment);
    }

    var blocks = new ArrayList<AudioBlock>();
    for (var child = elementBody(matroska, segment);
        child < matroska.length;
        child = elementEnd(matroska, child)) {
      if (hasElementId(matroska, child, MATROSKA_CLUSTER_ID)) {
        blocks.addAll(audioBlocksOfCluster(matroska, child));
      }
    }

    return blocks;
  }

  private static List<AudioBlock> audioBlocksOfCluster(byte[] matroska, int cluster) {
    var blocks = new ArrayList<AudioBlock>();
    var clusterTime = 0L;
    var end = elementEnd(matroska, cluster);
    for (var child = elementBody(matroska, cluster);
        child < end;
        child = elementEnd(matroska, child)) {
      var body = elementBody(matroska, child);
      if (matroska[child] == CLUSTER_TIMESTAMP_ID) {
        var timestamp = Arrays.copyOfRange(matroska, body, elementEnd(matroska, child));
        clusterTime = new BigInteger(1, timestamp).longValueExact();
      }

      if (matroska[child] == SIMPLE_BLOCK_ID && matroska[body] == TRACK_2) {
        blocks.add(new AudioBlock(body + 1, clusterTime));
      }
    }

    return blocks;
  }

  private static boolean hasElementId(byte[] bytes, int element, byte[] id) {
    return Arrays.equals(bytes, element, element + id.length, id, 0, id.length);
  }

  // An EBML element ID takes as many bytes as an element size with the same first byte.
  private static int elementBody(byte[] bytes, int element) {
    var idLength = EbmlSize.at(bytes, element).length();
    return element + idLength + EbmlSize.at(bytes, element + idLength).length();
  }

  private static int elementEnd(byte[] bytes, int element) {
    var idLength = EbmlSize.at(bytes, element).length();
    var size = EbmlSize.at(bytes, element + idLength);
    return element + idLength + size.length() + Math.toIntExact(size.value());
  }

  private static int lastIndexOf(byte[] bytes, byte[] pattern) {
    return lastIndexOf(bytes, pattern, bytes.length - pattern.length);
  }

  private static int lastIndexOf(byte[] bytes, byte[] pattern, int from) {
    for (var at = Math.min(from, bytes.length - pattern.length); at >= 0; at--) {
      if (Arrays.equals(bytes, at, at + pattern.length, pattern, 0, pattern.length)) {
        return at;
      }
    }

    return -1;
  }

  // An EBML element size: its value and the bytes that hold it.
  private record EbmlSize(long value, int length) {

    static EbmlSize at(byte[] bytes, int position) {
      var first = bytes[position] & 0xFF;
      var length = Integer.numberOfLeadingZeros(first) - 23;
      long value = first & (0xFF >> length);
      for (var i = 1; i < length; i++) {
        value = value << 8 | bytes[position + i] & 0xFF;
      }

      return new EbmlSize(value, length);
    }
  }

  /**
   * One stream's measurement: its byte and packet counts, its time base, the ticks from its first
   * presentation time to the end of its last packet, and its bytes and packets in each keyframe
   * interval.
   */
  @Builder
  private record StreamCounts(
      int streamIndex,
      long bytes,
      long packets,
      String timeBase,
      long duration,
      List<Long> intervalBytes,
      List<Long> intervalPackets) {}

  private static List<StreamCounts> reportedMeasurements(ProbeAttemptReport report) {
    var counts = new ArrayList<StreamCounts>();
    for (var stream : report.getResult().getMedia().getStreamMeasurements().getStreamsList()) {
      var parts =
          report.getStreamMeasurementIntervalsList().stream()
              .filter(part -> part.getStreamIndex() == stream.getStreamIndex())
              .toList();
      counts.add(
          StreamCounts.builder()
              .streamIndex(stream.getStreamIndex())
              .bytes(stream.getMeasuredBytes())
              .packets(stream.getPacketCount())
              .timeBase(stream.getTimeBaseNumerator() + "/" + stream.getTimeBaseDenominator())
              .duration(stream.getMeasuredDuration())
              .intervalBytes(
                  parts.stream()
                      .flatMap(part -> part.getKeyframeIntervalBytesList().stream())
                      .map(Integer::toUnsignedLong)
                      .toList())
              .intervalPackets(
                  parts.stream()
                      .flatMap(part -> part.getKeyframeIntervalPacketCountsList().stream())
                      .map(Integer::toUnsignedLong)
                      .toList())
              .build());
    }

    return counts;
  }

  // ADR 0054 over ffprobe's list of every packet: a packet of the chosen video stream falls in the
  // keyframe interval of its decode order, which is its place in the list, and an audio packet in
  // the interval that holds its presentation time. A packet before the first keyframe falls in the
  // first interval. A packet without a presentation time counts at its decode time.
  private static List<StreamCounts> listedMeasurements(Path source, int chosenStream)
      throws Exception {
    // MPEG-TS lists each stream under its program, after a blank program line, and again by itself.
    var timeBases = new LinkedHashMap<Integer, String>();
    var streamList = ffprobe(List.of("-show_entries", "stream=index,codec_type,time_base"), source);
    var streamLines = streamList.lines().filter(line -> !line.isBlank());
    for (var stream : streamLines.map(line -> line.split(",")).toList()) {
      var index = Integer.parseInt(stream[0]);
      if (index == chosenStream || "audio".equals(stream[1])) {
        timeBases.putIfAbsent(index, stream[2]);
      }
    }

    var packets =
        ffprobe(List.of("-show_entries", "packet=stream_index,pts,dts,duration,size,flags"), source)
            .lines()
            .map(ListedPacket::parse)
            .toList();
    var keyframes =
        packets.stream()
            .filter(packet -> packet.streamIndex() == chosenStream && packet.isKeyframe())
            .map(packet -> seconds(packet.time(), timeBases.get(chosenStream)))
            .toList();
    var measured = new ArrayList<StreamCounts>();
    for (var entry : timeBases.entrySet()) {
      var index = entry.getKey();
      measured.add(
          ListedStream.builder()
              .index(index)
              .timeBase(entry.getValue())
              .packets(packets.stream().filter(packet -> packet.streamIndex() == index).toList())
              .build()
              .counts(keyframes, index == chosenStream));
    }

    return measured;
  }

  @Builder
  private record ListedStream(int index, String timeBase, List<ListedPacket> packets) {

    StreamCounts counts(List<BigFraction> keyframes, boolean chosenVideo) {
      var intervalBytes = new long[keyframes.size()];
      var intervalPackets = new long[keyframes.size()];
      var keyframesSeen = 0;
      for (var packet : packets) {
        int interval;
        if (chosenVideo) {
          keyframesSeen += packet.isKeyframe() ? 1 : 0;
          interval = Math.max(0, keyframesSeen - 1);
        } else {
          interval = intervalHolding(seconds(packet.time(), timeBase), keyframes);
        }

        intervalBytes[interval] += packet.size();
        intervalPackets[interval]++;
      }

      var first = packets.stream().mapToLong(ListedPacket::time).min().orElseThrow();
      var end =
          packets.stream()
              .mapToLong(packet -> packet.time() + Math.max(0, packet.duration()))
              .max()
              .orElseThrow();
      return StreamCounts.builder()
          .streamIndex(index)
          .bytes(Arrays.stream(intervalBytes).sum())
          .packets(packets.size())
          .timeBase(timeBase)
          .duration(end - first)
          .intervalBytes(Arrays.stream(intervalBytes).boxed().toList())
          .intervalPackets(Arrays.stream(intervalPackets).boxed().toList())
          .build();
    }
  }

  // One line of ffprobe's packet list: the stream, presentation time, decode time, duration, size
  // and flags. The time is the presentation time, or the decode time when the packet has none.
  @Builder
  private record ListedPacket(
      int streamIndex, long time, long duration, long size, boolean isKeyframe) {

    static ListedPacket parse(String line) {
      var fields = line.split(",", -1);
      return ListedPacket.builder()
          .streamIndex(Integer.parseInt(fields[0]))
          .time(Long.parseLong(fields["N/A".equals(fields[1]) ? 2 : 1]))
          .duration("N/A".equals(fields[3]) ? 0 : Long.parseLong(fields[3]))
          .size(Long.parseLong(fields[4]))
          .isKeyframe(fields[5].startsWith("K"))
          .build();
    }
  }

  // The last keyframe interval whose keyframe presents at or before the time, in exact seconds;
  // the first interval for a time before every keyframe.
  private static int intervalHolding(BigFraction time, List<BigFraction> keyframes) {
    var interval = 0;
    for (var i = 0; i < keyframes.size(); i++) {
      if (keyframes.get(i).compareTo(time) <= 0) {
        interval = i;
      }
    }

    return interval;
  }

  private static BigFraction seconds(long ticks, String timeBase) {
    var parts = timeBase.split("/");
    return new BigFraction(
        BigInteger.valueOf(ticks).multiply(new BigInteger(parts[0])), new BigInteger(parts[1]));
  }

  // The end that the scan reports for each source stream, by stream index.
  private static Map<Integer, Duration> scannedEnds(ProbeAttemptReport report) {
    var ends = new LinkedHashMap<Integer, Duration>();
    for (var end : report.getResult().getMedia().getStreamEndsList()) {
      ends.put(
          end.getStreamIndex(),
          Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()));
    }

    return ends;
  }

  // Where each video and audio stream ends on the keyframes' timeline, by stream index, from
  // ffprobe's packet list, less the container's start time, rounded to the nearest nanosecond
  // (ADR 0032, probe version 9). A video stream ends at the latest sum of a packet's presentation
  // time and duration. An audio stream's last packet counts at the stream's longest packet
  // duration, plus the greater of 2 ms and two source time-base ticks. MPEG-TS lists each stream
  // under its
  // program and again by itself. The named packet of stream 0 counts at its decode time.
  private static Map<Integer, Duration> listedStreamEnds(
      Path source, OptionalInt firstStreamPacketAtItsDecodeTime) throws Exception {
    var containerStart =
        new BigDecimal(
            ffprobeWithTheProbesReadLimits(List.of("-show_entries", "format=start_time"), source));
    var ends = new LinkedHashMap<Integer, Duration>();
    var streams =
        ffprobeWithTheProbesReadLimits(
                List.of("-show_entries", "stream=index,codec_type,time_base"), source)
            .lines();
    for (var stream : streams.map(line -> line.split(",")).toList()) {
      if (stream.length < 3 || !Set.of("video", "audio").contains(stream[1])) {
        continue;
      }

      var index = Integer.parseInt(stream[0]);
      var packetAtItsDecodeTime =
          index == 0 ? firstStreamPacketAtItsDecodeTime : OptionalInt.empty();
      var timeBase = stream[2].split("/");
      var packets = listedPackets(source, index, packetAtItsDecodeTime);
      var endTicks = packets.latestEnd();
      var marginSeconds = BigDecimal.ZERO;
      if ("audio".equals(stream[1])) {
        endTicks = packets.latestTime() + packets.longestDuration();
        marginSeconds =
            new BigDecimal(timeBase[0])
                .multiply(BigDecimal.valueOf(2))
                .divide(new BigDecimal(timeBase[1]), 20, RoundingMode.HALF_UP)
                .max(new BigDecimal("0.002"));
      }

      var endSeconds =
          new BigDecimal(endTicks)
              .multiply(new BigDecimal(timeBase[0]))
              .divide(new BigDecimal(timeBase[1]), 20, RoundingMode.HALF_UP)
              .add(marginSeconds)
              .subtract(containerStart)
              .setScale(9, RoundingMode.HALF_UP);
      ends.put(index, Duration.ofNanos(endSeconds.movePointRight(9).longValueExact()));
    }

    return ends;
  }

  // Each line is a packet's presentation time, decode time and duration. Every packet of the
  // keyframe fixtures has a positive duration. The AVI demuxer gives its packets a decode time
  // only, and such a packet counts at its decode time.
  private static ListedPackets listedPackets(
      Path source, int streamIndex, OptionalInt packetAtItsDecodeTime) throws Exception {
    var packets =
        ffprobeWithTheProbesReadLimits(
                List.of(
                    "-select_streams",
                    Integer.toString(streamIndex),
                    "-show_entries",
                    "packet=pts,dts,duration"),
                source)
            .lines()
            .map(line -> line.split(","))
            .toList();
    var latestEnd = Long.MIN_VALUE;
    var latestTime = Long.MIN_VALUE;
    var longestDuration = 0L;
    for (var number = 0; number < packets.size(); number++) {
      var packet = packets.get(number);
      var countsAtDecodeTime =
          "N/A".equals(packet[0])
              || (packetAtItsDecodeTime.isPresent() && packetAtItsDecodeTime.getAsInt() == number);
      var time = Long.parseLong(packet[countsAtDecodeTime ? 1 : 0]);
      var duration = Long.parseLong(packet[2]);
      latestEnd = Math.max(latestEnd, time + duration);
      latestTime = Math.max(latestTime, time);
      longestDuration = Math.max(longestDuration, duration);
    }

    return new ListedPackets(latestEnd, latestTime, longestDuration);
  }

  /**
   * One stream's packets in ffprobe's list: the latest sum of a packet's time and duration, the
   * latest packet time, and the longest packet duration, in ticks of the stream's time base.
   */
  private record ListedPackets(long latestEnd, long latestTime, long longestDuration) {}

  // The number of samples that the stream decodes to, by ffprobe's decoded frames.
  private static long decodedSampleCount(Path media, String streamSpecifier) throws Exception {
    return ffprobe(
            List.of("-select_streams", streamSpecifier, "-show_entries", "frame=nb_samples"), media)
        .lines()
        .mapToLong(Long::parseLong)
        .sum();
  }

  // ffprobe's output when it reads the source as far as the probe's own ffprobe run does. With
  // ffprobe's default limits, a stream whose first packet comes late can list packets without
  // times or durations.
  private static String ffprobeWithTheProbesReadLimits(List<String> arguments, Path media)
      throws Exception {
    var limited =
        new ArrayList<>(
            List.of("-analyzeduration", "200M", "-probesize", "1G", "-scan_all_pmts", "0"));
    limited.addAll(arguments);
    return ffprobe(limited, media);
  }

  // The MPEG-TS bytes with the presentation and decode times removed from the PES header of one
  // video packet, by its number among the video packets. The header keeps its length: the two flags
  // are cleared and the bytes that held the times become stuffing.
  private static byte[] withoutTimesOnVideoPacket(byte[] transportStream, int videoPacket) {
    var changed = transportStream.clone();
    var videoPacketsSeen = 0;
    for (var offset = 0; offset + 188 <= changed.length; offset += 188) {
      assertThat(changed[offset]).as("the sync byte at %d", offset).isEqualTo((byte) 0x47);
      var startsAPayloadUnit = (changed[offset + 1] & 0x40) != 0;
      var adaptationFieldControl = (changed[offset + 3] >> 4) & 3;
      var payload = offset + 4;
      if ((adaptationFieldControl & 2) != 0) {
        payload += 1 + (changed[offset + 4] & 0xFF);
      }

      var hasPayload = (adaptationFieldControl & 1) != 0;
      if (!hasPayload || !startsAPayloadUnit || !isVideoPesHeaderAt(changed, payload, offset)) {
        continue;
      }

      if (videoPacketsSeen++ == videoPacket) {
        changed[payload + 7] &= 0x3F;
        var headerDataLength = changed[payload + 8] & 0xFF;
        Arrays.fill(changed, payload + 9, payload + 9 + headerDataLength, (byte) 0xFF);
        return changed;
      }
    }

    throw new AssertionError("The transport stream has no video packet " + videoPacket);
  }

  private static boolean isVideoPesHeaderAt(byte[] transportStream, int payload, int packet) {
    return payload + 9 <= packet + 188
        && transportStream[payload] == 0
        && transportStream[payload + 1] == 0
        && transportStream[payload + 2] == 1
        && (transportStream[payload + 3] & 0xF0) == 0xE0;
  }

  private record KeyframeTime(long presentation, long decode) {}

  private static List<ProbeStreamInfo> streams(Path media) {
    return probeExecutor()
        .probe(media, requestBuilder().build())
        .getResult()
        .getMedia()
        .getStreamsList();
  }

  private static ProbeStreamInfo video(Path media) {
    var videos =
        streams(media).stream().filter(stream -> "video".equals(stream.getCodecType())).toList();
    assertThat(videos).hasSize(1);
    return videos.getFirst();
  }

  private void copyMedia() throws Exception {
    var source = getClass().getResource("/BigBuckBunny_320x180_10s.mp4");
    assertThat(source).isNotNull();
    Files.copy(Path.of(source.toURI()), root.resolve("movie.mkv"));
  }

  // The fields of an ISO/IEC 14496-15 AVCDecoderConfigurationRecord that name the profile, chroma
  // format and bit depth. The chroma format and bit depths follow the parameter sets and are
  // present only for the High profiles.
  private record AvcDecoderConfiguration(
      int profileIndication,
      int chromaFormatIdc,
      int bitDepthLumaMinus8,
      int bitDepthChromaMinus8) {

    private static final byte[] AVCC = "avcC".getBytes(StandardCharsets.US_ASCII);

    private static AvcDecoderConfiguration of(byte[] initializationSegment) {
      var configuration = ByteBuffer.wrap(initializationSegment);
      configuration.position(indexOfAvcc(initializationSegment) + AVCC.length);
      configuration.get();
      var profileIndication = Byte.toUnsignedInt(configuration.get());
      configuration.position(configuration.position() + 3);
      skipParameterSets(configuration, configuration.get() & 0x1f);
      skipParameterSets(configuration, Byte.toUnsignedInt(configuration.get()));
      return new AvcDecoderConfiguration(
          profileIndication,
          configuration.get() & 0x03,
          configuration.get() & 0x07,
          configuration.get() & 0x07);
    }

    private static void skipParameterSets(ByteBuffer configuration, int count) {
      for (var set = 0; set < count; set++) {
        var length = Short.toUnsignedInt(configuration.getShort());
        configuration.position(configuration.position() + length);
      }
    }

    private static int indexOfAvcc(byte[] initializationSegment) {
      for (var index = 0; index + AVCC.length <= initializationSegment.length; index++) {
        if (Arrays.equals(
            initializationSegment, index, index + AVCC.length, AVCC, 0, AVCC.length)) {
          return index;
        }
      }

      throw new AssertionError("the initialization segment carries no avcC box");
    }
  }

  // What the control plane accepted, in upload order.
  private record MediaUploads(List<String> names, Map<String, byte[]> segments) {

    private byte[] contentOf(List<String> uploadNames) {
      var content = new ByteArrayOutputStream();
      uploadNames.forEach(name -> content.writeBytes(segments.get(name)));
      return content.toByteArray();
    }
  }

  private static long numberOf(String mediaSegmentName) {
    return Long.parseLong(
        mediaSegmentName.substring("segment".length(), mediaSegmentName.indexOf(".")));
  }

  // A job's uploads and everything its FFmpeg wrote to standard output.
  private record SeekableSourceRun(MediaUploads uploads, byte[] ffmpegOutput) {

    private List<String> mediaSegmentNames() {
      return uploads.names().stream().filter(name -> name.startsWith("segment")).toList();
    }

    private byte[] uploadedOutput() {
      return uploads.contentOf(uploads.names());
    }
  }

  private static final class MediaControlPlane
      extends TranscodeWorkerServiceGrpc.TranscodeWorkerServiceImplBase implements AutoCloseable {

    private final CompletableFuture<WorkerRegistration> registration = new CompletableFuture<>();
    private final ReceivedProbeReports probeReports = new ReceivedProbeReports();
    private final CompletableFuture<JobAttemptCompleted> completed = new CompletableFuture<>();
    private final AtomicLong completedAt = new AtomicLong();
    private final CompletableFuture<JobAttemptFailed> failed = new CompletableFuture<>();
    private final AtomicLong failedAt = new AtomicLong();
    private final List<TimedProgress> progress = new CopyOnWriteArrayList<>();
    private final Map<String, byte[]> segments = new ConcurrentHashMap<>();
    private final List<String> names = new CopyOnWriteArrayList<>();
    private final Server server;
    private final Consumer<String> uploadStarted;
    private StreamObserver<EstablishWorkerSessionResponse> responses;

    private MediaControlPlane(Consumer<String> uploadStarted) throws Exception {
      this.uploadStarted = uploadStarted;
      // As Streamarr's session listener does, so that a job longer than the default ping
      // allowance keeps its session.
      server =
          NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
              .permitKeepAliveTime(PERMITTED_KEEPALIVE_SECONDS, TimeUnit.SECONDS)
              .permitKeepAliveWithoutCalls(true)
              .addService(this)
              .build()
              .start();
    }

    private int port() {
      return server.getPort();
    }

    @Override
    public StreamObserver<EstablishWorkerSessionRequest> establishWorkerSession(
        StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
      responses = responseObserver;
      return new StreamObserver<>() {
        @Override
        public void onNext(EstablishWorkerSessionRequest message) {
          if (message.hasRegistration()) {
            responseObserver.onNext(
                EstablishWorkerSessionResponse.newBuilder()
                    .setSessionAccepted(
                        WorkerSessionAccepted.newBuilder()
                            .setWorkerSessionId(toProto(UUID.randomUUID())))
                    .build());
            registration.complete(message.getRegistration());
          }

          if (message.hasJobAttemptProgress()) {
            progress.add(new TimedProgress(System.nanoTime(), message.getJobAttemptProgress()));
          }

          if (message.hasJobAttemptCompleted()) {
            completedAt.set(System.nanoTime());
            completed.complete(message.getJobAttemptCompleted());
          }

          if (message.hasJobAttemptFailed()) {
            failedAt.set(System.nanoTime());
            failed.complete(message.getJobAttemptFailed());
            completed.completeExceptionally(new AssertionError(message.getJobAttemptFailed()));
          }
        }

        @Override
        public void onError(Throwable failure) {
          completed.completeExceptionally(failure);
        }

        @Override
        public void onCompleted() {
          responseObserver.onCompleted();
        }
      };
    }

    @Override
    public StreamObserver<ReportProbeAttemptRequest> reportProbeAttempt(
        StreamObserver<ReportProbeAttemptResponse> responseObserver) {
      return probeReports.serve(responseObserver);
    }

    @Override
    public StreamObserver<UploadSegmentRequest> uploadSegment(
        StreamObserver<UploadSegmentResponse> responseObserver) {
      return new StreamObserver<>() {
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();
        private String name;

        @Override
        public void onNext(UploadSegmentRequest request) {
          if (request.hasMetadata()) {
            name = placeOf(request.getMetadata());
            uploadStarted.accept(name);
            return;
          }

          content.writeBytes(request.getData().toByteArray());
        }

        @Override
        public void onError(Throwable failure) {
          completed.completeExceptionally(failure);
        }

        @Override
        public void onCompleted() {
          segments.put(name, content.toByteArray());
          names.add(name);
          responseObserver.onNext(
              UploadSegmentResponse.newBuilder().setAcceptedLengthBytes(content.size()).build());
          responseObserver.onCompleted();
        }
      };
    }

    // A rendition's segment shares its name with the variant's segment of the same number, so the
    // rendition's source stream index comes before it.
    private static String placeOf(SegmentUploadMetadata metadata) {
      if (!metadata.hasAudioRenditionSegment()) {
        return metadata.getSegmentName();
      }

      return metadata.getAudioRenditionSegment().getStreamIndex() + "/" + metadata.getSegmentName();
    }

    @Override
    public void close() throws InterruptedException {
      server.shutdownNow();
      assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }
}
