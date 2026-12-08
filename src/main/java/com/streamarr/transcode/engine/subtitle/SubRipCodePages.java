package com.streamarr.transcode.engine.subtitle;

import java.nio.charset.Charset;
import java.util.Locale;
import java.util.Optional;
import lombok.NonNull;

/**
 * The code page of a SubRip track's cues that are not UTF-8: the Windows ANSI code page of the
 * track's language (streamarr/streamarr-server#60).
 */
final class SubRipCodePages {

  private static final Charset WINDOWS_1250 = Charset.forName("windows-1250");
  private static final Charset WINDOWS_1251 = Charset.forName("windows-1251");
  private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");
  private static final Charset WINDOWS_1253 = Charset.forName("windows-1253");
  private static final Charset WINDOWS_1254 = Charset.forName("windows-1254");
  private static final Charset WINDOWS_1255 = Charset.forName("windows-1255");
  private static final Charset WINDOWS_1256 = Charset.forName("windows-1256");
  private static final Charset WINDOWS_1257 = Charset.forName("windows-1257");
  private static final Charset WINDOWS_1258 = Charset.forName("windows-1258");
  private static final Charset WINDOWS_874 = Charset.forName("x-windows-874");
  private static final Charset WINDOWS_31J = Charset.forName("windows-31j");
  private static final Charset WINDOWS_949 = Charset.forName("x-windows-949");
  private static final Charset WINDOWS_950 = Charset.forName("x-windows-950");
  private static final Charset GBK = Charset.forName("GBK");

  private SubRipCodePages() {}

  /**
   * The code page of the language that this BCP 47 tag names; windows-1252 when the tag is absent,
   * is malformed or names a language without a code page of its own.
   */
  static Charset forLanguage(@NonNull Optional<String> languageTag) {
    return languageTag
        .map(Locale::forLanguageTag)
        .map(SubRipCodePages::codePage)
        .orElse(WINDOWS_1252);
  }

  private static Charset codePage(Locale locale) {
    return switch (locale.getLanguage()) {
      case "cs", "hr", "hu", "pl", "ro", "sk", "sl", "sq" -> WINDOWS_1250;
      case "be", "bg", "kk", "ky", "mk", "mn", "ru", "tg", "tt", "uk" -> WINDOWS_1251;
      case "sr", "bs" -> scriptPage(locale, WINDOWS_1250);
      case "az", "uz" -> scriptPage(locale, WINDOWS_1254);
      case "el" -> WINDOWS_1253;
      case "tr" -> WINDOWS_1254;
      case "he", "iw", "yi" -> WINDOWS_1255;
      case "ar", "ckb", "fa", "ps", "ug", "ur" -> WINDOWS_1256;
      case "et", "lt", "lv" -> WINDOWS_1257;
      case "vi" -> WINDOWS_1258;
      case "th" -> WINDOWS_874;
      case "ja" -> WINDOWS_31J;
      case "ko" -> WINDOWS_949;
      case "zh" -> chinesePage(locale);
      default -> WINDOWS_1252;
    };
  }

  private static Charset scriptPage(Locale locale, Charset latinPage) {
    if ("Cyrl".equals(locale.getScript())) {
      return WINDOWS_1251;
    }

    return latinPage;
  }

  private static Charset chinesePage(Locale locale) {
    return switch (locale.getScript()) {
      case "Hant" -> WINDOWS_950;
      case "Hans" -> GBK;
      default -> chineseRegionPage(locale.getCountry());
    };
  }

  private static Charset chineseRegionPage(String region) {
    return switch (region) {
      case "TW", "HK", "MO" -> WINDOWS_950;
      default -> GBK;
    };
  }
}
