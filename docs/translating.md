# Translating the Android client

A short brief for translating the NetBird Android app, for any translator, human or AI agent.

**Translations are managed on Crowdin: <https://crowdin.com/project/netbird>.** Join the project, pick your language and translate in the editor.

Terminology, glossary, tone and style are shared with the desktop client. Read the desktop brief first: [client/ui/i18n/TRANSLATING.md](https://github.com/netbirdio/netbird/blob/main/client/ui/i18n/TRANSLATING.md). This page covers only what is different on Android.

---

## How contributions flow

```text
app/src/main/res/values/strings.xml  ──sync──▶ Crowdin ──service PR──▶ app/src/main/res/values-<code>/strings.xml
tool/src/main/res/values/strings.xml ──sync──▶ Crowdin ──service PR──▶ tool/src/main/res/values-<code>/strings.xml
```

- The English `values/strings.xml` files are the source of truth. New and changed strings sync to Crowdin automatically (see `crowdin.yml` in the repository root).
- There are two source files. `app` holds the app UI. `tool` holds the VPN service notifications.
- Crowdin opens a service pull request with the translated files. Maintainers review and merge it.
- Don't hand-edit `values-<code>/strings.xml` in your own PRs: the next sync would conflict with or overwrite your changes. Translate on Crowdin instead.
- **Translating with an AI agent?** Download your language's file from the Crowdin editor, let the agent translate it with this page and the desktop brief, and upload it back. The next service PR carries it into the repo.

---

## Android format rules

These are the ways a translation *breaks the app* or the build.

| ✅ Do | ❌ Don't |
|---|---|
| Copy placeholders verbatim: `%s`, `%d`, `%1$s`, `%2$d` | Translate, drop or duplicate a placeholder |
| Reorder numbered placeholders (`%1$s`, `%2$s`) freely to fit the sentence | Change the number inside a placeholder |
| Keep `\n` line breaks and the `…` character | Replace `…` with three dots or remove it |
| Type apostrophes and double quotes as plain `'` and `"`, Crowdin adds the escaping on export | Type `\'` or `\"` yourself, the backslash ends up doubled |
| Keep `<b>…</b>` tags in strings that have them, around the matching words | Remove the tags or put them around a placeholder's neighbours only |

Strings marked `translatable="false"` in the source (brand names, technical labels) do not appear on Crowdin and are never translated.

### Plurals

Unlike the desktop client, Android supports every plural form of your language, and Crowdin asks for exactly the forms your language uses: only `other` for Japanese or Chinese, `one` and `other` for German or Hungarian, `one`, `few`, `many` and `other` for Russian or Ukrainian.

Fill in **every** form Crowdin shows, even when two forms read the same in your language (Hungarian `one` and `other` are both "%1$d nap"). A file with an empty form is not complete and is not exported.

### Same as English

Some strings are correctly identical to English in your language (for example "Port" or "Cloud"). Enter them as the translation anyway, so the file counts as complete.

---

## Folder names

Crowdin writes each language to `values-<code>`. A few codes differ from the language tag:

| Language | Folder |
|---|---|
| Hebrew (`he`) | `values-iw` |
| Chinese Simplified (`zh-CN`) | `values-zh-rCN` |
| Chinese Traditional, Hong Kong (`zh-HK`) | `values-zh-rHK` |

---

## Adding a new language

Request it on the Crowdin project page or in a [GitHub discussion](https://github.com/netbirdio/netbird/discussions). When the translation first ships, a maintainer adds the language in two places so it can be selected:

1. `LanguagePickerSheet.LANGUAGES` in `app/src/main/java/io/netbird/client/ui/settings/LanguagePickerSheet.java`, with the language tag and its native name, in the same order as the desktop `client/ui/i18n/locales/_index.json`.
2. `app/src/main/res/xml/locales_config.xml`, which lists the language in the Android system per-app language settings.

---

## Test it in the app

Open **Settings → Display Language** and pick your language, or set it in the Android system settings under the app's language. Click through the main screen, the peer and resource lists, every settings screen, the SSH terminal and the troubleshoot screen. Watch for text that is cut off or wraps badly, especially on small phones and on Android TV, and for leaked placeholders.

Can't run the app (for example a headless agent)? Say so in your summary. Don't silently skip this step.
