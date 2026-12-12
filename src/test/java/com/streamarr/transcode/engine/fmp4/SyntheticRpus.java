package com.streamarr.transcode.engine.fmp4;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Writes Dolby Vision RPUs field by field, as the RPU syntax lays them out, so that a test can hand
 * the parser an RPU whose every value it chose: a profile 7 RPU whose NLQ parameters make its
 * enhancement layer minimal or full, with polynomial luma pieces and MMR chroma curves, CM v2.9
 * extension blocks and optionally CM v4.0 ones, or one that reuses the previous RPU's mapping. The
 * values follow the one FEL frame of a public profile 7 sample where the spec leaves a choice.
 */
public final class SyntheticRpus {

  static final int RPU_NAL_PREFIX = 25;
  static final int BL_BIT_DEPTH = 10;
  static final int COEFFICIENT_LOG2_DENOM = 23;
  // Chroma MMR coefficients repeat these integer parts and fractions.
  static final long MMR_COEFFICIENT_FRACTION = 0x2A5A5A;
  static final int FEL_NLQ_OFFSET = 512;
  static final long FEL_VDR_IN_MAX = 1_048_576;
  static final long FEL_DEADZONE_SLOPE = 2048;
  // The DM colour coefficients that no profile 8.1 conversion leaves in place: values whose bytes
  // hold no zero, so that the conversion's own zero-bearing coefficients add emulation prevention.
  static final int SOURCE_COLOR_COEFFICIENT = 0x1234;
  static final long SOURCE_COLOR_OFFSET = 0x12345678L;
  // The avg_pq of the L1 extension block, which a test can vary picture by picture.
  public static final int L1_AVERAGE_PQ = 1500;

  private static final int RPU_TYPE = 2;
  private static final int RPU_FORMAT = 18;
  private static final int FINAL_BYTE = 0x80;
  // A dynamic extension block level that the decoder skips without reading a byte of the block.
  private static final int UNREAD_BLOCK_LEVEL = 200;
  // A level the decoder keeps as a static block, reserved by the spec, and skips without reading
  // a byte of the block.
  private static final int STATIC_UNREAD_BLOCK_LEVEL = 32;
  // The DM colour matrices and offsets that libdovi writes into every profile 8.1 RPU.
  private static final List<Integer> PROFILE_81_YCC_TO_RGB =
      List.of(9574, 0, 13802, 9574, -1540, -5348, 9574, 17610, 0);
  private static final List<Long> PROFILE_81_YCC_TO_RGB_OFFSETS =
      List.of(16_777_216L, 134_217_728L, 134_217_728L);
  private static final List<Integer> PROFILE_81_RGB_TO_LMS =
      List.of(7222, 8771, 390, 2654, 12430, 1300, 0, 422, 15962);

  // Each size below counts the escaped payload after the 2-byte NAL unit header.
  // dovi_tool 2.3.4, `editor` with {"mode": 2}, on profile7(): 319 bytes in, 155 out. It writes
  // the same bytes of profile7().lumaPieces(4), 344 bytes in, as a FEL's curves give way to one
  // identity piece each.
  private static final String CONVERTED_PROFILE_7 =
      "19080908406136506F003FF801FFC00FFFD0000008000006800000400000340000030200000301"
          + "A2566000035EA2566F9FCEB1C256644CA00000100000030080000003008000000301C362243"
          + "01860A5E308E0514000001A63E5AFFFF000000300000300000300060200F80E1514300803E03"
          + "AEE00C028218008008008008004000100A0000003000F0078024180FA000040FA00640060189C"
          + "A780";
  // The same on profile7().previousRpu(0): 122 bytes in, 126 out, as the profile 8.1 colour
  // matrices take emulation prevention bytes that the source's did not.
  private static final String CONVERTED_PREVIOUS_RPU =
      "19080908406136507E895980000D7A8959BE7F3AC7095991328000004000000302000003000200"
          + "000300070D8890C06182978C23814500000300698F96BFFFC000000300000300000300180803E0"
          + "385450300803E03AEE00C028218008008008008004000100A0000003000F0078024180FA000040"
          + "FA006400B9371AD480";
  // The same on profile7().nlq(Nlq.minimal()): 322 bytes in, 287 out. A MEL keeps its curves.
  private static final String CONVERTED_MEL =
      "19080908406136506F003FF801FFC00FFFD0000008000003029AA5A5A6A9696AA969692A5A5A6A96"
          + "96AA969692A5A5A6A9696AA969692A5A5A22A5A5AAA5A5A4A969688A9696AA969692A5A5A22A5A5"
          + "A32A5A5A4A969688A96968CA969692A5A5A51552D2D354B4B554B4B4952D2D354B4B554B4B4952D"
          + "2D354B4B554B4B4952D2D1152D2D552D2D254B4B4454B4B554B4B4952D2D1152D2D1952D2D254B4"
          + "B4454B4B4654B4B4952D2D6895980000D7A8959BE7F3AC7095991328000004000000302000003000"
          + "200000300070D8890C06182978C23814500000300698F96BFFFC000000300000300000300180803"
          + "E0385450300803E03AEE00C028218008008008008004000100A0000003000F0078024180FA000040"
          + "FA0064003BADF1ED80";

  // dovi_tool 2.3.4, mode 2, on consecutive pictures. profile7().vdrRpuId(5) goes from
  // 318 to 158 bytes, then profile7().previousRpu(5) goes from 122 to 125 bytes.
  private static final String CONVERTED_MAPPING_FIVE =
      "1908090840613650637003FF801FFC00FFFD000003008000006800000400000303400000200000"
          + "1A2566000035EA2566F9FCEB1C256644CA0000030100000300080000030008000003001C362243"
          + "01860A5E308E051400000301A63E5AFFFF000003000003000003000060200F80E15140300803E0"
          + "3AEE00C028218008008008008004000100A0000003000F0078024180FA000040FA0064009446A8"
          + "2380";
  private static final String CONVERTED_REUSE_FIVE =
      "1908090840613650736895980000D7A8959BE7F3AC709599132800000400000300200000030020"
          + "0000030070D8890C06182978C238145000000698F96BFFFC000003000003000003000180803E03"
          + "8545300803E03AEE00C028218008008008008004000100A0000003000F0078024180FA000040FA"
          + "006400796F50EC80";

  private SyntheticRpus() {}

  static byte[] convertedMappingFive() {
    return HexFormat.of().parseHex(CONVERTED_MAPPING_FIVE);
  }

  static byte[] convertedReuseFive() {
    return HexFormat.of().parseHex(CONVERTED_REUSE_FIVE);
  }

  /**
   * Profile 8 has no residual. A conversion keeps its curves and writes the profile 8.1 matrices.
   */
  public static byte[] convertedProfile8() {
    // Mode 2 on profile7().withoutResidual() produces the same bytes as the MEL above.
    return convertedMel();
  }

  public static Builder profile7() {
    return new Builder();
  }

  /**
   * The profile 8.1 RPU that dovi_tool's mode 2 writes of {@link #profile7()}, escaped, and of
   * {@code profile7().lumaPieces(4)}.
   */
  public static byte[] convertedProfile7() {
    return HexFormat.of().parseHex(CONVERTED_PROFILE_7);
  }

  /** The profile 8.1 RPU that dovi_tool's mode 2 writes of {@code profile7().previousRpu(0)}. */
  static byte[] convertedPreviousRpu() {
    return HexFormat.of().parseHex(CONVERTED_PREVIOUS_RPU);
  }

  /** The profile 8.1 RPU that dovi_tool's mode 2 writes of {@code profile7().nlq(minimal())}. */
  public static byte[] convertedMel() {
    return HexFormat.of().parseHex(CONVERTED_MEL);
  }

  /** The NLQ parameters of one component. */
  @lombok.Builder(toBuilder = true)
  public record Nlq(
      int offset,
      long vdrInMaxInteger,
      long vdrInMax,
      long slopeInteger,
      long slope,
      long thresholdInteger,
      long threshold) {

    /** libdovi's minimal enhancement layer: no offset, a clamp of exactly 1.0 and no dead zone. */
    public static Nlq minimal() {
      return Nlq.builder().vdrInMaxInteger(1).build();
    }

    /** The parameters of the public FEL sample. */
    static Nlq full() {
      return Nlq.builder()
          .offset(FEL_NLQ_OFFSET)
          .vdrInMax(FEL_VDR_IN_MAX)
          .slope(FEL_DEADZONE_SLOPE)
          .build();
    }
  }

  /** An RPU as the sample rewrite sees it: a NAL unit of type 62 after a 4-byte length. */
  static byte[] nalUnit(byte[] escapedPayload) {
    var unit = ByteBuffer.allocate(4 + 2 + escapedPayload.length);
    unit.putInt(2 + escapedPayload.length).put((byte) 0x7C).put((byte) 0x01).put(escapedPayload);
    return unit.array();
  }

  /** The blocks of no bytes in one list: static ones under level 32, then dynamic ones. */
  private record EmptyBlocks(int staticBlocks, int dynamicBlocks) {}

  public static final class Builder {
    private List<Nlq> nlq = List.of(Nlq.full(), Nlq.full(), Nlq.full());
    private boolean residual = true;
    private boolean enhancementLayerFilter = true;
    private int rpuType = RPU_TYPE;
    private int nlqMethodIdc;
    private int polynomialOrder = 1;
    private boolean linearInterpolation;
    private int mmrOrder = 3;
    private boolean setAlignmentBit;
    private boolean omitLastSyntaxByte;
    private int lumaPieces = 1;
    private boolean mmrChroma = true;
    private boolean dmMetadata = true;
    private int dmMetadataCompression;
    private boolean cmv40;
    private OptionalLong previousRpuId = OptionalLong.empty();
    private int colorCoefficient = SOURCE_COLOR_COEFFICIENT;
    private long colorOffset = SOURCE_COLOR_OFFSET;
    private int vdrRpuProfile = 1;
    private boolean fullRange;
    private int trailingZeroBytes;
    private OptionalLong firstBlockClaimedBytes = OptionalLong.empty();
    private byte[] bytesBeforeCrc32 = new byte[0];
    private long coefficientLog2Denom = COEFFICIENT_LOG2_DENOM;
    private int fractionBits = COEFFICIENT_LOG2_DENOM;
    private Optional<EmptyBlocks> cmv29EmptyBlocks = Optional.empty();
    private Optional<EmptyBlocks> cmv40EmptyBlocks = Optional.empty();
    private long lumaMappingIdc = 0;
    private long vdrRpuId = 0;
    private long mappingColorSpace = 0;
    private long mappingChromaFormatIdc = 0;
    private long sceneRefreshFlag = 1;
    private OptionalInt singleBlockBytes = OptionalInt.empty();
    private long xPartitionsMinus1 = 2;
    private long yPartitionsMinus1 = 1;
    private long baseLayerBitDepthMinus8 = BL_BIT_DEPTH - 8;
    private long enhancementLayerBitDepthField = 2;
    private long vdrBitDepthMinus8 = 4;
    private long affectedDmMetadataId = 0;
    private long currentDmMetadataId = 0;
    private int signalBitDepth = 12;
    private boolean floatingPoint;
    private int l1AveragePq = L1_AVERAGE_PQ;
    private boolean profile81Matrices;

    private Builder() {}

    /** The 12-bit avg_pq of the L1 extension block. */
    public Builder l1AveragePq(int value) {
      l1AveragePq = value;
      return this;
    }

    /**
     * This profile 7 RPU as libdovi's mode 2 converts it to profile 8.1: no residual,
     * enhancement-layer filter or NLQ, one partition, profile 8.1's DM colour matrices and colour
     * space 0, and the extension blocks as they were. A MEL keeps its curves; a FEL's give way to
     * one identity piece per component.
     */
    public Builder convertedToProfile81() {
      if (!nlq.stream().allMatch(Nlq.minimal()::equals)) {
        lumaPieces = 1;
        lumaMappingIdc = 0;
        mmrChroma = false;
      }

      withoutResidual();
      partitionsMinus1(0, 0);
      profile81Matrices = true;
      return this;
    }

    /**
     * A CM v2.9 block list of this many dynamic blocks of no bytes under a level the decoder does
     * not read, in place of the usual four blocks.
     */
    Builder emptyBlocks(int count) {
      return emptyBlocks(0, count);
    }

    /**
     * A CM v2.9 block list of blocks of no bytes in place of the usual four: that many under level
     * 32, which the decoder keeps as static, then that many under level 200, which it keeps as
     * dynamic, reading neither.
     */
    public Builder emptyBlocks(int staticCount, int dynamicCount) {
      cmv29EmptyBlocks = Optional.of(new EmptyBlocks(staticCount, dynamicCount));
      return this;
    }

    /**
     * A CM v2.9 block list of one dynamic block of that many zero bytes, in place of the usual
     * four.
     */
    public Builder singleBlockOf(int bytes) {
      singleBlockBytes = OptionalInt.of(bytes);
      return this;
    }

    public Builder mappingColorSpace(long value) {
      mappingColorSpace = value;
      return this;
    }

    public Builder mappingChromaFormatIdc(long value) {
      mappingChromaFormatIdc = value;
      return this;
    }

    public Builder sceneRefreshFlag(long value) {
      sceneRefreshFlag = value;
      return this;
    }

    /** A CM v4.0 block list of blocks of no bytes, laid out as {@link #emptyBlocks(int, int)}. */
    public Builder emptyCmv40Blocks(int staticCount, int dynamicCount) {
      cmv40EmptyBlocks = Optional.of(new EmptyBlocks(staticCount, dynamicCount));
      return this;
    }

    /**
     * The mapping_idc ahead of every luma piece's polynomial fields; the syntax defines 0 and 1.
     */
    Builder lumaMappingIdc(long value) {
      lumaMappingIdc = value;
      return this;
    }

    public Builder vdrRpuId(long value) {
      vdrRpuId = value;
      return this;
    }

    /** num_x_partitions_minus1 and num_y_partitions_minus1, which follow the NLQ pivots. */
    public Builder partitionsMinus1(long x, long y) {
      xPartitionsMinus1 = x;
      yPartitionsMinus1 = y;
      return this;
    }

    /**
     * The header's bl_bit_depth_minus8 alone; the pivots and NLQ fields keep the width of a 10-bit
     * base layer.
     */
    Builder baseLayerBitDepthMinus8(long value) {
      baseLayerBitDepthMinus8 = value;
      return this;
    }

    /** The ue(v) that holds el_bit_depth_minus8 in its low 8 bits and ext_mapping_idc above. */
    public Builder enhancementLayerBitDepthField(long value) {
      enhancementLayerBitDepthField = value;
      return this;
    }

    /** vdr_bit_depth_minus8; 4 tells profile 7 from profile 4. */
    public Builder vdrBitDepthMinus8(long value) {
      vdrBitDepthMinus8 = value;
      return this;
    }

    public Builder affectedDmMetadataId(long value) {
      affectedDmMetadataId = value;
      return this;
    }

    public Builder currentDmMetadataId(long value) {
      currentDmMetadataId = value;
      return this;
    }

    /**
     * coefficient_data_type 1: no denominator, no integer parts, and every fraction a 32-bit float.
     */
    Builder floatingPointCoefficients() {
      floatingPoint = true;
      fractionBits = 32;
      return this;
    }

    /** The signal description's 5-bit bit depth. */
    public Builder signalBitDepth(int value) {
      signalBitDepth = value;
      return this;
    }

    /** A header that declares the denominator; the fraction fields keep their own width. */
    Builder coefficientLog2Denom(long value) {
      coefficientLog2Denom = value;
      return this;
    }

    /** The width of every coefficient fraction field, which a malformed RPU can shrink to none. */
    Builder fractionBits(int count) {
      fractionBits = count;
      return this;
    }

    /** An RPU whose first extension block claims the length while it holds its five bytes. */
    Builder firstBlockClaiming(long bytes) {
      firstBlockClaimedBytes = OptionalLong.of(bytes);
      return this;
    }

    /**
     * Bytes between the alignment after the metadata and the CRC32, where the decoder reads the
     * CRC32 and the final byte.
     */
    Builder bytesBeforeCrc32(int... values) {
      bytesBeforeCrc32 = new byte[values.length];
      for (var index = 0; index < values.length; index++) {
        bytesBeforeCrc32[index] = (byte) values[index];
      }

      return this;
    }

    public Builder nlq(Nlq nlq) {
      this.nlq = List.of(nlq, nlq, nlq);
      return this;
    }

    public Builder lumaNlq(Nlq luma) {
      nlq = List.of(luma, nlq.get(1), nlq.getLast());
      return this;
    }

    public Builder cbNlq(Nlq cb) {
      nlq = List.of(nlq.getFirst(), cb, nlq.getLast());
      return this;
    }

    public Builder crNlq(Nlq cr) {
      nlq = List.of(nlq.getFirst(), nlq.get(1), cr);
      return this;
    }

    /** A profile 8 RPU: no residual, no enhancement-layer filter and no NLQ. */
    public Builder withoutResidual() {
      residual = false;
      enhancementLayerFilter = false;
      return this;
    }

    Builder rpuType(int type) {
      rpuType = type;
      return this;
    }

    Builder nlqMethodIdc(int method) {
      nlqMethodIdc = method;
      return this;
    }

    public Builder polynomialOrder(int order) {
      polynomialOrder = order;
      return this;
    }

    Builder withLinearInterpolation() {
      linearInterpolation = true;
      return this;
    }

    public Builder mmrOrder(int order) {
      mmrOrder = order;
      return this;
    }

    Builder withSetAlignmentBit() {
      setAlignmentBit = true;
      return this;
    }

    Builder withoutLastSyntaxByte() {
      omitLastSyntaxByte = true;
      return this;
    }

    public Builder lumaPieces(int pieces) {
      lumaPieces = pieces;
      return this;
    }

    public Builder polynomialChroma() {
      mmrChroma = false;
      return this;
    }

    public Builder withoutDmMetadata() {
      dmMetadata = false;
      return this;
    }

    /** reserved_zero_3bits 1: the DM metadata holds only its ids. */
    public Builder compressedDm() {
      return dmMetadataCompression(1);
    }

    /** The 3-bit metadata compression field; the decoder implements 0 and 1. */
    Builder dmMetadataCompression(int value) {
      dmMetadataCompression = value;
      return this;
    }

    public Builder cmv40() {
      cmv40 = true;
      return this;
    }

    /** An RPU without a mapping of its own, which reuses the mapping of the RPU with the id. */
    public Builder previousRpu(long id) {
      previousRpuId = OptionalLong.of(id);
      return this;
    }

    /** The DM colour coefficients and offsets, which a profile 8.1 conversion replaces. */
    Builder colorCoefficients(int coefficient, long offset) {
      colorCoefficient = coefficient;
      colorOffset = offset;
      return this;
    }

    /** A profile 5 RPU: vdr_rpu_profile 0 with a full-range base layer. */
    Builder profile5() {
      vdrRpuProfile = 0;
      fullRange = true;
      return this;
    }

    public Builder trailingZeroBytes(int count) {
      trailingZeroBytes = count;
      return this;
    }

    /** The RPU's payload after its NAL unit header, with emulation prevention. */
    public byte[] escaped() {
      return HevcEmulationPrevention.escaped(payload());
    }

    /** The unescaped payload, starting with the RPU prefix. */
    public byte[] payload() {
      var sink = new BitSink();
      sink.u(RPU_NAL_PREFIX, 8);
      writeHeader(sink);
      if (previousRpuId.isEmpty()) {
        writeMapping(sink);
      }

      if (dmMetadata) {
        writeDmData(sink);
      }

      if (setAlignmentBit) {
        sink.bit(1);
      }
      sink.align();
      for (var value : bytesBeforeCrc32) {
        sink.u(value & 0xFF, 8);
      }

      var data = sink.toBytes();
      var out = new ByteArrayOutputStream();
      var end = omitLastSyntaxByte ? data.length - 1 : data.length;
      out.write(data, 0, end);
      var crc = crc32Mpeg2(data, 1, end);
      out.writeBytes(ByteBuffer.allocate(4).putInt(crc).array());
      out.write(FINAL_BYTE);
      out.writeBytes(new byte[trailingZeroBytes]);
      return out.toByteArray();
    }

    public byte[] nalUnit() {
      return SyntheticRpus.nalUnit(escaped());
    }

    private void writeHeader(BitSink sink) {
      sink.u(rpuType, 6).u(RPU_FORMAT, 11).u(vdrRpuProfile, 4).u(0, 4).bit(1);
      sink.bit(0);
      writeCoefficientDataType(sink);
      sink.u(1, 2).bit(fullRange ? 1 : 0);
      sink.ue(baseLayerBitDepthMinus8).ue(enhancementLayerBitDepthField).ue(vdrBitDepthMinus8);
      sink.bit(0).u(dmMetadataCompression, 3);
      sink.bit(enhancementLayerFilter ? 1 : 0).bit(residual ? 0 : 1);
      sink.bit(dmMetadata ? 1 : 0);
      if (previousRpuId.isPresent()) {
        sink.bit(1).ue(previousRpuId.getAsLong());
        return;
      }

      sink.bit(0);
    }

    private void writeCoefficientDataType(BitSink sink) {
      if (floatingPoint) {
        sink.u(1, 2);
        return;
      }

      sink.u(0, 2).ue(coefficientLog2Denom);
    }

    // A coefficient's integer part, which only fixed-point coefficients carry.
    private void integerPart(BitSink sink, long value) {
      if (!floatingPoint) {
        sink.se(value);
      }
    }

    private void nlqIntegerPart(BitSink sink, long value) {
      if (!floatingPoint) {
        sink.ue(value);
      }
    }

    private void writeMapping(BitSink sink) {
      sink.ue(vdrRpuId).ue(mappingColorSpace).ue(mappingChromaFormatIdc);
      for (var component = 0; component < 3; component++) {
        writePivots(sink, component == 0 ? lumaPieces : 1);
      }

      if (residual) {
        sink.u(nlqMethodIdc, 3).u(0, BL_BIT_DEPTH).u(1023, BL_BIT_DEPTH);
      }

      sink.ue(xPartitionsMinus1).ue(yPartitionsMinus1);
      for (var piece = 0; piece < lumaPieces; piece++) {
        writeIdentityPolynomial(sink, lumaMappingIdc);
      }

      for (var component = 1; component < 3; component++) {
        if (mmrChroma) {
          writeMmr(sink, component);
        } else {
          writeIdentityPolynomial(sink);
        }
      }

      if (residual) {
        nlq.forEach(parameters -> writeNlq(sink, parameters));
      }
    }

    // Pivots that split the 10-bit range evenly into the pieces.
    private static void writePivots(BitSink sink, int pieces) {
      sink.ue(pieces - 1);
      for (var pivot = 0; pivot <= pieces; pivot++) {
        sink.u(pivot == pieces ? 1023 : pivot * 1024L / pieces, BL_BIT_DEPTH);
      }
    }

    // The default polynomial is the identity, 0 + 1 * x.
    private void writeIdentityPolynomial(BitSink sink) {
      writeIdentityPolynomial(sink, 0);
    }

    private void writeIdentityPolynomial(BitSink sink, long mappingIdc) {
      sink.ue(mappingIdc).ue(polynomialOrder - 1);
      if (polynomialOrder == 1) {
        sink.bit(linearInterpolation ? 1 : 0);
      }
      integerPart(sink, 0);
      sink.u(0, fractionBits);
      integerPart(sink, 1);
      sink.u(0, fractionBits);
      for (var power = 2; power <= polynomialOrder; power++) {
        integerPart(sink, 0);
        sink.u(1, fractionBits);
      }
    }

    // mapping_idc 1, a constant and seven coefficients per order, signed integer parts first.
    private void writeMmr(BitSink sink, int component) {
      sink.ue(1).u(mmrOrder - 1, 2);
      integerPart(sink, -component);
      sink.u(MMR_COEFFICIENT_FRACTION, fractionBits);
      for (var order = 0; order < mmrOrder; order++) {
        for (var coefficient = 0; coefficient < 7; coefficient++) {
          integerPart(sink, (coefficient % 3) - 1 + order);
          sink.u(MMR_COEFFICIENT_FRACTION, fractionBits);
        }
      }
    }

    private void writeNlq(BitSink sink, Nlq parameters) {
      sink.u(parameters.offset(), BL_BIT_DEPTH);
      nlqIntegerPart(sink, parameters.vdrInMaxInteger());
      sink.u(parameters.vdrInMax(), fractionBits);
      nlqIntegerPart(sink, parameters.slopeInteger());
      sink.u(parameters.slope(), fractionBits);
      nlqIntegerPart(sink, parameters.thresholdInteger());
      sink.u(parameters.threshold(), fractionBits);
    }

    private void writeDmData(BitSink sink) {
      sink.ue(affectedDmMetadataId).ue(currentDmMetadataId).ue(sceneRefreshFlag);
      if (dmMetadataCompression != 1) {
        writeSignalDescription(sink);
      }

      writeCmv29Blocks(sink);
      if (cmv40EmptyBlocks.isPresent()) {
        writeEmptyBlocks(sink, cmv40EmptyBlocks.get());
        return;
      }

      if (cmv40) {
        sink.ue(2).align();
        sink.ue(2).u(254, 8).u(0, 8).u(2, 8);
        sink.ue(4).u(11, 8).u(1, 8).u(0x08, 8).u(0, 8).u(0, 8);
      }
    }

    // A block list: its count, alignment, then each block's length of 0, its level and no bytes.
    private static void writeEmptyBlocks(BitSink sink, EmptyBlocks blocks) {
      sink.ue(blocks.staticBlocks() + blocks.dynamicBlocks()).align();
      for (var block = 0; block < blocks.staticBlocks(); block++) {
        sink.ue(0).u(STATIC_UNREAD_BLOCK_LEVEL, 8);
      }

      for (var block = 0; block < blocks.dynamicBlocks(); block++) {
        sink.ue(0).u(UNREAD_BLOCK_LEVEL, 8);
      }
    }

    private void writeCmv29Blocks(BitSink sink) {
      if (cmv29EmptyBlocks.isPresent()) {
        writeEmptyBlocks(sink, cmv29EmptyBlocks.get());
        return;
      }

      if (singleBlockBytes.isPresent()) {
        sink.ue(1).align().ue(singleBlockBytes.getAsInt()).u(UNREAD_BLOCK_LEVEL, 8);
        for (var index = 0; index < singleBlockBytes.getAsInt(); index++) {
          sink.u(0, 8);
        }

        return;
      }

      // CM v2.9: L1, L2, L5 and L6 blocks.
      sink.ue(4).align();
      sink.ue(firstBlockClaimedBytes.orElse(5))
          .u(1, 8)
          .u(7, 12)
          .u(3079, 12)
          .u(l1AveragePq, 12)
          .u(0, 4);
      sink.ue(11).u(2, 8).u(2081, 12).u(2048, 12).u(2048, 12).u(2048, 12).u(2048, 12).u(2048, 12);
      sink.u(2048, 13).u(0, 3);
      sink.ue(7).u(5, 8).u(0, 13).u(0, 13).u(60, 13).u(60, 13).u(0, 4);
      sink.ue(8).u(6, 8).u(1000, 16).u(1, 16).u(1000, 16).u(400, 16);
    }

    // The 3 x 3 colour matrices and offsets, then the signal's EOTF and ranges.
    private void writeSignalDescription(BitSink sink) {
      writeColorMatrices(sink);
      sink.u(65535, 16).u(0, 16).u(0, 16).u(0, 32);
      sink.u(signalBitDepth, 5).u(profile81Matrices ? 0 : 1, 2).u(0, 2).u(1, 2);
      sink.u(7, 12).u(3079, 12).u(42, 10);
    }

    private void writeColorMatrices(BitSink sink) {
      if (profile81Matrices) {
        PROFILE_81_YCC_TO_RGB.forEach(coefficient -> sink.u(coefficient, 16));
        PROFILE_81_YCC_TO_RGB_OFFSETS.forEach(offset -> sink.u(offset, 32));
        PROFILE_81_RGB_TO_LMS.forEach(coefficient -> sink.u(coefficient, 16));
        return;
      }

      for (var coefficient = 0; coefficient < 9; coefficient++) {
        sink.u(colorCoefficient, 16);
      }

      for (var offset = 0; offset < 3; offset++) {
        sink.u(colorOffset, 32);
      }

      for (var coefficient = 0; coefficient < 9; coefficient++) {
        sink.u(colorCoefficient, 16);
      }
    }

    // CRC-32/MPEG-2: polynomial 0x04C11DB7, initial value all ones, no reflection, no final xor.
    private static int crc32Mpeg2(byte[] bytes, int from, int to) {
      var crc = 0xFFFFFFFF;
      for (var index = from; index < to; index++) {
        crc ^= (bytes[index] & 0xFF) << 24;
        for (var bit = 0; bit < 8; bit++) {
          var carries = (crc & 0x80000000) != 0;
          crc <<= 1;
          if (carries) {
            crc ^= 0x04C11DB7;
          }
        }
      }

      return crc;
    }
  }

  /** Writes bits most significant first. */
  static final class BitSink {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private int current;
    private int filled;

    BitSink u(long value, int count) {
      for (var index = count - 1; index >= 0; index--) {
        bit((value >>> index) & 1);
      }

      return this;
    }

    BitSink bit(long value) {
      current = (current << 1) | (int) (value & 1);
      filled++;
      if (filled == 8) {
        bytes.write(current);
        current = 0;
        filled = 0;
      }

      return this;
    }

    /** ue(v): leading zeros, then the value plus one. */
    BitSink ue(long value) {
      var length = 63 - Long.numberOfLeadingZeros(value + 1);
      u(0, length);
      return u(value + 1, length + 1);
    }

    /** se(v): positive values take the odd codes, negative ones the even codes. */
    BitSink se(long value) {
      return ue(value > 0 ? 2 * value - 1 : -2 * value);
    }

    BitSink align() {
      while (filled != 0) {
        bit(0);
      }

      return this;
    }

    byte[] toBytes() {
      return bytes.toByteArray();
    }
  }
}
