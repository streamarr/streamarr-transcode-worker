package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.Charset;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

// The expected code pages are the Windows ANSI code pages of each language, which SubRip files
// written on Windows use when they are not UTF-8.
@Tag("UnitTest")
@DisplayName("SubRip Code Page Tests")
class SubRipCodePagesTest {

  private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

  @ParameterizedTest(name = "{0} reads {1}")
  @CsvSource({
    "bs, windows-1250",
    "cs, windows-1250",
    "hr, windows-1250",
    "hu, windows-1250",
    "pl, windows-1250",
    "ro, windows-1250",
    "sk, windows-1250",
    "sl, windows-1250",
    "sq, windows-1250",
    "be, windows-1251",
    "bg, windows-1251",
    "kk, windows-1251",
    "ky, windows-1251",
    "mk, windows-1251",
    "mn, windows-1251",
    "ru, windows-1251",
    "tg, windows-1251",
    "tt, windows-1251",
    "uk, windows-1251",
    "el, windows-1253",
    "tr, windows-1254",
    "he, windows-1255",
    "iw, windows-1255",
    "yi, windows-1255",
    "ar, windows-1256",
    "ckb, windows-1256",
    "fa, windows-1256",
    "ps, windows-1256",
    "ug, windows-1256",
    "ur, windows-1256",
    "et, windows-1257",
    "lt, windows-1257",
    "lv, windows-1257",
    "vi, windows-1258",
    "th, x-windows-874",
    "ja, windows-31j",
    "ko, x-windows-949",
    "en, windows-1252",
    "de, windows-1252",
    "fr, windows-1252",
    "pt-BR, windows-1252",
  })
  @DisplayName("Should read the language's Windows code page when the track names its language")
  void shouldReadTheLanguagesWindowsCodePageWhenTheTrackNamesItsLanguage(
      String languageTag, String codePage) {
    assertThat(SubRipCodePages.forLanguage(Optional.of(languageTag)))
        .isEqualTo(Charset.forName(codePage));
  }

  @ParameterizedTest(name = "{0} reads {1}")
  @CsvSource({
    "sr, windows-1250",
    "sr-Latn, windows-1250",
    "sr-Cyrl, windows-1251",
    "sr-Cyrl-RS, windows-1251",
    "bs-Latn, windows-1250",
    "bs-Cyrl, windows-1251",
    "az, windows-1254",
    "az-Latn, windows-1254",
    "az-Cyrl, windows-1251",
    "uz, windows-1254",
    "uz-Latn, windows-1254",
    "uz-Cyrl, windows-1251",
  })
  @DisplayName("Should read the script's code page when the language is written in two scripts")
  void shouldReadTheScriptsCodePageWhenTheLanguageIsWrittenInTwoScripts(
      String languageTag, String codePage) {
    assertThat(SubRipCodePages.forLanguage(Optional.of(languageTag)))
        .isEqualTo(Charset.forName(codePage));
  }

  @ParameterizedTest(name = "{0} reads {1}")
  @CsvSource({
    "zh, GBK",
    "zh-Hans, GBK",
    "zh-CN, GBK",
    "zh-SG, GBK",
    "zh-Hans-HK, GBK",
    "zh-Hant, x-windows-950",
    "zh-TW, x-windows-950",
    "zh-HK, x-windows-950",
    "zh-MO, x-windows-950",
    "zh-Hant-CN, x-windows-950",
  })
  @DisplayName("Should read the Chinese script's code page when the track's language is Chinese")
  void shouldReadTheChineseScriptsCodePageWhenTheTracksLanguageIsChinese(
      String languageTag, String codePage) {
    assertThat(SubRipCodePages.forLanguage(Optional.of(languageTag)))
        .isEqualTo(Charset.forName(codePage));
  }

  @ParameterizedTest(name = "{0} reads {1}")
  @CsvSource({"PL, windows-1250", "SR-cyrl, windows-1251", "ZH-hant, x-windows-950"})
  @DisplayName("Should read the same code page when the tag's case differs")
  void shouldReadTheSameCodePageWhenTheTagsCaseDiffers(String languageTag, String codePage) {
    assertThat(SubRipCodePages.forLanguage(Optional.of(languageTag)))
        .isEqualTo(Charset.forName(codePage));
  }

  @Test
  @DisplayName("Should read windows-1252 when the track names no language")
  void shouldReadWindows1252WhenTheTrackNamesNoLanguage() {
    assertThat(SubRipCodePages.forLanguage(Optional.empty())).isEqualTo(WINDOWS_1252);
  }

  @ParameterizedTest(name = "\"{0}\"")
  @ValueSource(strings = {"", "not a tag!", "x-private", "qaa", "und"})
  @DisplayName("Should read windows-1252 when the tag names no language with a code page")
  void shouldReadWindows1252WhenTheTagNamesNoLanguageWithACodePage(String languageTag) {
    assertThat(SubRipCodePages.forLanguage(Optional.of(languageTag))).isEqualTo(WINDOWS_1252);
  }
}
