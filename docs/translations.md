# Translations

The app's own texts are in English, Thai and Spanish. You can add your language or fix a text without writing code.

## Translate

1. Open the [English file](../extensions/automotive/src/main/translations/en.json) and click **Download raw file** at the top right. To fix a language that is already there, download its own file: [Thai](../extensions/automotive/src/main/translations/th.json) or [Spanish](../extensions/automotive/src/main/translations/es.json).
2. Open the file in a text editor such as Notepad. On each line, change only the text on the right. In Spanish, for example:

   ```text
   before    "common.cancel": "Cancel",
   after     "common.cancel": "Cancelar",
   ```

3. Attach the file to a [Translation issue](https://github.com/fangkampanat/google-maps-automotive-patches/issues/new?template=translation.yml). A pull request to the `dev` branch works too.

You don't have to finish. There are about 900 texts, and the ones you leave in English show in English.

While you translate:

- `{0}` and `{1}` are numbers or names that the app fills in. Keep them all, in any order: `"{0} older left out"` is `"se omitieron {0} más antiguas"` in Spanish.
- Keep `\n`, which starts a new line. A quotation mark inside a text is written `\"`.
- When a text names a button or a setting, use the same words as on that button. Search the file for it.
- Some English texts are in the file twice, because another language may need a different word in each place. The name on the left says where the text shows: `music_card` is the music card, and `common` is for words used in many places.
- A name that ends in `_one` is for the number 1, and `_many` is for all other numbers. If your language has more forms, use words that fit every number, such as `Log lines: {0}`.
- A few names have several texts, each on its own line between `[` and `]`. Translate them all and keep their order.
- Buttons are small, so keep their texts short. In other texts, keep every part, such as what comes after `Off · `.
- Leave names such as BYD, DiLink, Maps, Morphe MicroG and ADB as they are.

## For developers

The files are in `extensions/automotive/src/main/translations/`. `en.json` is the source, every other language has the same keys, and `languages.json` lists the languages. The `generateTranslations` Gradle task turns them into the classes `Text`, `TextList` and one `Texts…` class per language, so Android loads only the language in use.

### Add a language

1. Save the translated file as `<code>.json`, with the language's two-letter code, such as `pt` (three letters, such as `fil`, when it has no shorter one). A language has one file, so choose one variant, such as Brazilian Portuguese.
2. Delete the lines that are still in English. A text that the file doesn't have follows `en.json`, also when the English changes later.
3. Add it to `languages.json`:

   ```json
   { "code": "pt", "name": "Português", "locale": "pt-BR", "lowercase": true }
   ```

   `name` is what the language calls itself, and `locale` gives the names of the months. `lowercase` is `false` when a name such as "Small map" stays as it is inside a line: in Thai, which has no capital letters, or in German, which writes nouns with one.
4. Name the language at the top of this page and under Language in the [README](../README.md), then [build the bundle](build-setup.md). The language is in **Settings › Language**.

### Add or change a text

Give the text a key that starts with its feature, add it to `en.json`, and use it in Java:

```java
language.text(Text.COMMON_CANCEL)
language.format(Text.BYD_BATTERY_BATTERY_TO_KEEP_PERCENT, 20)
language.format(Text.BYD_CAPACITY_TEXT_KWH_SET_BY_HAND, language.number(60.48, 1))   // 60.5 kWh, set by hand
language.texts(TextList.FLOATING_MAPS_SMALL_MEDIUM)
```

- Write whole sentences with `{0}` for the part that changes. Another language may need the parts in another order, so Java joins only texts that stand on their own: sentences, or parts with ` · `, a comma, brackets or a line break between them.
- Don't check the language in Java. Choose between two keys when the wording depends on something.
- Use a `common` key for a word that is the same everywhere. Make a second key when a language needs another word for the same English: Thai has one word for the choice "Off" and another for "is off now".
- Put a no-break space (U+00A0) between a number and its unit, so they stay on one line. It looks like a normal space in the file.
- Some rows in Settings are found by the text under their name, so that text must not be a bare "Off", which other rows show too.
- The text that people agree to before they send a report has its version in its key (`report.consent_text_v13`). When the app sends something new, write the English under a new key and raise `ReportBuilder.CONSENT_TEXT_VERSION`, so nobody agrees to an old translation.
- When you reword an English text, check the same key in the other languages.

The build stops when a file is not valid JSON, when a key is not in `en.json`, and when a text has other `{…}` than the English one, a space at its start or end, or, for a list, another number of entries. A text that a language doesn't have shows in English, and the build log says how many there are.
