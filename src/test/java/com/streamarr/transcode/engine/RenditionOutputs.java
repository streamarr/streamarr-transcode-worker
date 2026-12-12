package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.fmp4.IsoBoxes;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** What FFmpeg writes for a job with audio renditions, for tests in and outside the engine. */
public final class RenditionOutputs {

  private RenditionOutputs() {}

  /**
   * One fragmented MP4 output of H.264 High at level 1.0 and AAC sound tracks, one for each
   * rendition: the initialization segment, then a fragment for each second from zero, which holds a
   * keyframe of one second and one sample of one second of each sound track.
   */
  public static byte[] videoWithSoundTracks(int soundTracks, int seconds) {
    return videoWithSoundTracksOf(IsoBoxes.Track.audio(), soundTracks, seconds);
  }

  /**
   * Returns the output that {@link #videoWithSoundTracks(int, int)} returns, with the given sample
   * entry in each sound track.
   */
  static byte[] videoWithSoundTracks(int soundTracks, int seconds, byte[] sampleEntry) {
    return videoWithSoundTracksOf(
        IsoBoxes.Track.audio().sampleEntry(sampleEntry), soundTracks, seconds);
  }

  /**
   * Returns the output that {@link #videoWithSoundTracks(int, int)} returns, with an Opus sample
   * entry in each sound track. The entry holds 28 bytes of AudioSampleEntry fields and then a dOps
   * box, which names 2 channels, the given PreSkip and an input rate of 48 kHz.
   */
  public static byte[] videoWithOpusTracks(int soundTracks, int seconds, int preSkip) {
    var opus =
        IsoBoxes.box(
            "Opus",
            new byte[28],
            IsoBoxes.box(
                "dOps",
                new byte[] {
                  0,
                  2,
                  (byte) (preSkip >>> 8),
                  (byte) preSkip,
                  0,
                  0,
                  (byte) 0xBB,
                  (byte) 0x80,
                  0,
                  0,
                  0
                }));
    return videoWithSoundTracks(soundTracks, seconds, opus);
  }

  private static byte[] videoWithSoundTracksOf(
      IsoBoxes.Track.TrackBuilder soundTrack, int soundTracks, int seconds) {
    var tracks =
        Stream.concat(
                Stream.of(IsoBoxes.Track.video().build()),
                soundTrackIds(soundTracks).mapToObj(trackId -> soundTrack.trackId(trackId).build()))
            .toArray(IsoBoxes.Track[]::new);
    var initialization = IsoBoxes.concat(IsoBoxes.ftyp(), IsoBoxes.moov(tracks));
    var fragments =
        IntStream.range(0, seconds).mapToObj(second -> oneSecondFrom(second, soundTracks));
    return IsoBoxes.concat(
        Stream.concat(Stream.of(initialization), fragments).toArray(byte[][]::new));
  }

  private static byte[] oneSecondFrom(int second, int soundTracks) {
    var video =
        IsoBoxes.videoTraf()
            .baseMediaDecodeTime(second * 24_000L)
            .sampleDurations(List.of(24_000))
            .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
            .build();
    var sound =
        soundTrackIds(soundTracks)
            .mapToObj(
                trackId ->
                    IsoBoxes.audioTraf()
                        .trackId(trackId)
                        .baseMediaDecodeTime(second * 48_000L)
                        .sampleDurations(List.of(48_000))
                        .build());
    return IsoBoxes.concat(
        IsoBoxes.moof(
            Stream.concat(Stream.of(video), sound).toArray(IsoBoxes.TrackFragment[]::new)),
        IsoBoxes.mdat(1 + soundTracks));
  }

  // The sound tracks follow the video track, whose id is 1.
  private static IntStream soundTrackIds(int soundTracks) {
    return IntStream.range(0, soundTracks).map(position -> IsoBoxes.AUDIO_TRACK_ID + position);
  }
}
