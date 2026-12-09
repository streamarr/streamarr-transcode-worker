package com.streamarr.transcode.engine;

/**
 * A time in media time, in ticks of a source stream's time base, whose ticks each last {@code
 * timeBaseNumerator / timeBaseDenominator} seconds.
 */
public record StreamTime(long ticks, long timeBaseNumerator, long timeBaseDenominator) {}
