package com.streamarr.transcode.engine.fmp4;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.stream.Stream;
import lombok.NonNull;

/** A sample and the fragment whose mdat holds its bytes. */
record CarriedSample(@NonNull Fragment fragment, @NonNull Sample sample) {

  static Stream<CarriedSample> videoOf(Fragment fragment) {
    return fragment.videoSamples().stream().map(sample -> new CarriedSample(fragment, sample));
  }

  // The memory of the fragments that hold the samples, each counted once.
  static long heldBytesOf(List<CarriedSample> samples) {
    var fragments = Collections.newSetFromMap(new IdentityHashMap<Fragment, Boolean>());
    samples.forEach(sample -> fragments.add(sample.fragment()));
    return fragments.stream().mapToLong(Fragment::heldBytes).sum();
  }

  // One view per run of samples that lie back to back in one fragment's mdat.
  static List<ByteBuffer> bytesOf(List<CarriedSample> samples) {
    var parts = new ArrayList<ByteBuffer>();
    var index = 0;
    while (index < samples.size()) {
      var first = samples.get(index);
      var end = first.sample().mediaDataPosition() + Math.toIntExact(first.sample().size());
      index++;
      while (index < samples.size() && samples.get(index).follows(first.fragment(), end)) {
        end += Math.toIntExact(samples.get(index).sample().size());
        index++;
      }

      var start = first.sample().mediaDataPosition();
      parts.add(ByteBuffer.wrap(first.fragment().mediaDataBox(), start, end - start).slice());
    }

    return parts;
  }

  boolean follows(Fragment previous, int end) {
    return fragment == previous && sample.mediaDataPosition() == end;
  }

  long videoTrackId() {
    return fragment.tracks().video().orElseThrow().trackId();
  }

  long audioTrackId() {
    return fragment.tracks().audio().orElseThrow().trackId();
  }
}
