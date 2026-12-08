package com.streamarr.transcode.engine.subtitle;

import lombok.NonNull;

/**
 * A SubRip document after the character set repair, with the number of its cues and of the cues
 * that the repair converted.
 */
record RepairedSubRip(@NonNull String document, int cueCount, int convertedCueCount) {}
