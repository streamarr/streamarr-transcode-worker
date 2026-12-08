package com.streamarr.transcode.engine.subtitle;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import lombok.NonNull;

/** Which attachments of a media file are fonts, and what the worker reports of their names. */
final class FontAttachments {

  private FontAttachments() {}

  /**
   * Whether the attachment is a font: its media type starts with {@code font/} or {@code
   * application/x-font}, or is {@code application/x-truetype-font}, {@code
   * application/vnd.ms-opentype} or {@code application/font-sfnt}, or its file name ends in {@code
   * .ttf}, {@code .otf}, {@code .ttc} or {@code .otc}, without regard to case.
   */
  static boolean isFont(@NonNull Optional<String> mediaType, @NonNull Optional<String> fileName) {
    return mediaType.map(FontAttachments::isFontType).orElse(false)
        || fileName.map(FontAttachments::isFontFileName).orElse(false);
  }

  /**
   * The file name or media type as reported: empty when it is missing or holds more bytes of UTF-8
   * than the stated length limit.
   */
  static Optional<String> reported(@NonNull Optional<String> nameOrType, long lengthLimit) {
    return nameOrType
        .filter(name -> !name.isEmpty())
        .filter(name -> name.getBytes(StandardCharsets.UTF_8).length <= lengthLimit);
  }

  private static boolean isFontType(String mediaType) {
    var type = mediaType.toLowerCase(Locale.ROOT);
    if (type.startsWith("font/") || type.startsWith("application/x-font")) {
      return true;
    }

    return switch (type) {
      case "application/x-truetype-font", "application/vnd.ms-opentype", "application/font-sfnt" ->
          true;
      default -> false;
    };
  }

  private static boolean isFontFileName(String fileName) {
    var name = fileName.toLowerCase(Locale.ROOT);
    return name.endsWith(".ttf")
        || name.endsWith(".otf")
        || name.endsWith(".ttc")
        || name.endsWith(".otc");
  }
}
