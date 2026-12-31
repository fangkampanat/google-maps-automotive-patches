# Translations

The extension's own texts live in `extensions/automotive/src/main/translations/`, one JSON file per language and
`languages.json` for the list of languages:

```text
translations/
  languages.json   list, names, locales and case-folding of the languages
  en.json          source language (required)
  th.json
  es.json
```

Each language JSON is a flat map of message key to text, or to an array of texts for lists such as chip names:

```json
{
  "app_language.language": "Language",
  "home_work_shortcuts.home": "Home",
  "floating_maps.small_medium": ["Small", "Medium", "Large"]
}
```

Keys are namespaced by the feature, for example `byd_battery.restart_message`. Use lowercase letters, digits,
underscores, and dots only.

## Placeholders

Dynamic values use numbered placeholders `{0}`, `{1}`, ... and are substituted in source order by
`language.format(Text.KEY, value0, value1)`:

```json
"apk_installer.the_update_failed": "The update failed ({0})."
```

Keep the same placeholder numbers in every language, even when a translation moves them around. Text that is later
passed to `String.format` keeps its Java `%` specifiers and `%%` escapes; `format()` only replaces `{n}` placeholders
and leaves `%` untouched.

The build checks that every non-source language has the same type (string or array), the same array length, and the
same `{n}` placeholders as English. Missing keys fall back to English with a build log line; unknown keys and
mismatched placeholders fail the build.

## Using texts in Java

The `generateTranslations` Gradle task generates `Text.java` and `LanguageCatalog.java` into the module's build
directory. The generated `Text` enum has one constant per key:

```java
String label = language.text(Text.BYD_CAPACITY_TEXT_CAPACITY);
String line = language.format(Text.BYD_CAPACITY_TEXT_ENERGY_LINE, NBSP);
String[] names = language.texts(Text.FLOATING_MAPS_SMALL_MEDIUM);
```

`AppLanguage.Language` is built from `languages.json`, and `UiDensityPatch.language(context)` returns the language in
use (the chosen one, else matching the system language, else English). Do not add per-language `if` branches in Java;
put the text in JSON and choose between keys when the wording depends on a condition.

## Adding a language

1. Copy `en.json` to `<code>.json` (for example `pt.json`), translate the values, and keep the keys and placeholders.
2. Add `{ "code": "pt", "name": "Português", "locale": "pt-BR", "lowercase": true }` to `languages.json`.
3. Build; the language appears in Settings > Language automatically. Missing keys can be filled in over time and
   show English until translated.

`locale` controls date and month formatting (`th-TH` gives Thai month names; `en-GB` keeps UK dates). `lowercase`
says whether the language has letter case, used when a corner name is folded into a sentence.
