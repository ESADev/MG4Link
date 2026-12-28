# App localization

MG4Link keeps the languages aligned with MG4Dash: English (`en`), French (`fr`),
Spanish (`es`), German (`de`), Italian (`it`), Dutch (`nl`), Turkish (`tr`), and
Czech (`cs`).

On Android 13 and newer the in-app picker and Android's App languages settings
use the same platform preference. An existing saved choice migrates once, without
overwriting a choice already made in Android settings. Older Android versions
continue to use the saved context override. Settings export, import and reset also
include the language preference.

Protocol names, product names and explicitly non-translatable developer controls
remain unchanged.

Run `python3 scripts/check_localization.py` to enforce full coverage for `fr` and
`es`, validate format arguments across all translation directories, and check
the generated system language configuration (`locales_config.xml`).
