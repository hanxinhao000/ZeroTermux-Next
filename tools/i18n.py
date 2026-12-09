#!/usr/bin/env python3
"""Translation tables for languages beyond the built-in English and Chinese.

English in app/src/main/res/values/strings.xml is the source. Each further language has a
table, translations/<lang>.csv, that a contributor fills in with any spreadsheet program and
submits; `import` turns it into the app's string resources. Chinese is kept beside English as a
reference, since both are maintained by the project.

  python3 tools/i18n.py export <lang>   create or refresh the table from the current English
  python3 tools/i18n.py import <lang>   write the filled table into the app's resources
  python3 tools/i18n.py check [<lang>]  verify placeholders and line breaks (CI runs this) and
                                        report tables that need an export

Only the Python standard library is used.
"""

import csv
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "app" / "src" / "main" / "res"
TABLES = ROOT / "translations"
COLUMNS = ["key", "quantity", "en", "zh", "translation", "status"]
STALE = "check"

# Language code -> (resource directory qualifier, plural categories the language uses).
# Indonesian resources live under the legacy "in" qualifier, which every Android version reads.
LANGUAGES = {
    "fr": ("fr", ["one", "many", "other"]),
    "id": ("in", ["other"]),
    "ja": ("ja", ["other"]),
    "ko": ("ko", ["other"]),
}

PLACEHOLDER = re.compile(r"%(?:\d+\$)?[sdf]|%%")


def fail(message):
    print(f"i18n: {message}", file=sys.stderr)
    sys.exit(1)


def unescape(raw):
    """Android resource text to what people read; a line break stays visible as \\n."""
    text = raw or ""
    if len(text) >= 2 and text[0] == '"' and text[-1] == '"':
        text = text[1:-1]
    out, i = [], 0
    while i < len(text):
        c = text[i]
        if c == "\\" and i + 1 < len(text):
            nxt = text[i + 1]
            out.append("\\n" if nxt == "n" else "\\t" if nxt == "t" else nxt)
            i += 2
        else:
            out.append(c)
            i += 1
    return "".join(out)


def escape(text):
    """What people typed back to Android resource text."""
    out = []
    i = 0
    while i < len(text):
        c = text[i]
        if c == "\\" and i + 1 < len(text) and text[i + 1] in "nt":
            out.append("\\" + text[i + 1])
            i += 2
            continue
        if c == "\\":
            out.append("\\\\")
        elif c in "'\"":
            out.append("\\" + c)
        else:
            out.append(c)
        i += 1
    escaped = "".join(out)
    # A leading @ or ? would be read as a resource reference.
    if escaped[:1] in ("@", "?"):
        escaped = "\\" + escaped
    # Android trims leading and trailing spaces outside quotes, which turns a separator such as
    # ", " into ","; quoting keeps them (inner quotes are already escaped above).
    if escaped != escaped.strip(" "):
        escaped = '"' + escaped + '"'
    return escaped


def read_resources(path):
    """{(key, quantity): text}; quantity is empty for plain strings. Untranslatable ones are left out."""
    if not path.exists():
        return {}
    entries = {}
    for element in ET.parse(path).getroot():
        name = element.get("name")
        if element.get("translatable") == "false":
            continue
        if element.tag == "string":
            entries[(name, "")] = unescape(element.text)
        elif element.tag == "plurals":
            for item in element:
                entries[(name, item.get("quantity"))] = unescape(item.text)
    return entries


def source_rows(categories):
    """One row per English string, and per plural category the target language uses."""
    english = read_resources(RES / "values" / "strings.xml")
    chinese = read_resources(RES / "values-zh" / "strings.xml")
    rows, seen = [], set()
    for (key, quantity) in english:
        if quantity == "":
            rows.append((key, "", english[(key, "")], chinese.get((key, ""), "")))
        elif key not in seen:
            seen.add(key)
            for category in categories:
                # English has only one and other; every other category reads like "other".
                source = english.get((key, category)) or english[(key, "other")]
                zh = chinese.get((key, category)) or chinese.get((key, "other"), "")
                rows.append((key, category, source, zh))
    return rows


def table_path(lang):
    if lang not in LANGUAGES:
        fail(f"unknown language '{lang}'; known: {', '.join(LANGUAGES)}")
    return TABLES / f"{lang}.csv"


def read_table(lang):
    path = table_path(lang)
    if not path.exists():
        fail(f"{path.relative_to(ROOT)} does not exist; run export first")
    with path.open(encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        if reader.fieldnames != COLUMNS:
            fail(f"{path.relative_to(ROOT)}: columns must be {','.join(COLUMNS)}")
        return {(r["key"], r["quantity"]): r for r in reader}


def export(lang):
    _, categories = LANGUAGES[lang]
    path = table_path(lang)
    existing = read_table(lang) if path.exists() else {}
    TABLES.mkdir(exist_ok=True)
    with path.open("w", encoding="utf-8-sig", newline="") as f:
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(COLUMNS)
        stale = 0
        for key, quantity, en, zh in source_rows(categories):
            old = existing.get((key, quantity))
            translation = old["translation"] if old else ""
            # The English changed after it was translated: keep the old text but ask for a look.
            status = STALE if old and old["en"] != en and translation else (old["status"] if old else "")
            stale += status == STALE
            writer.writerow([key, quantity, en, zh, translation, status])
    print(f"i18n: wrote {path.relative_to(ROOT)}" + (f"; {stale} rows to check" if stale else ""))


def problems(lang):
    """Rows whose translation would break the app: placeholders or line breaks that differ
    from the English text as it is now, not as the table last exported it."""
    _, categories = LANGUAGES[lang]
    english = {(k, q): en for k, q, en, _ in source_rows(categories)}
    found = []
    for (key, quantity), row in read_table(lang).items():
        text = row["translation"]
        if not text:
            continue
        source = english.get((key, quantity))
        if source is None:
            continue  # The string left the source; check reports the extra row.
        label = f"{key}" + (f"[{quantity}]" if quantity else "")
        if sorted(PLACEHOLDER.findall(text)) != sorted(PLACEHOLDER.findall(source)):
            found.append(f"{label}: placeholders differ from the English {PLACEHOLDER.findall(source)}")
        if text.count("\\n") != source.count("\\n"):
            found.append(f"{label}: \\n line breaks differ from the English")
    return found


def check(langs):
    failed = False
    for lang in langs:
        if not table_path(lang).exists():
            continue
        _, categories = LANGUAGES[lang]
        table = read_table(lang)
        english = {(k, q): en for k, q, en, _ in source_rows(categories)}
        expected = set(english)
        missing = expected - table.keys()
        extra = table.keys() - expected
        empty = sum(1 for r in table.values() if not r["translation"])
        stale = sum(1 for r in table.values() if r["status"] == STALE)
        drifted = sum(
            1 for key, row in table.items()
            if key in english and row["en"] != english[key]
        )
        issues = problems(lang)
        for issue in issues:
            print(f"i18n: {lang}: {issue}", file=sys.stderr)
        if missing or extra:
            print(f"i18n: {lang}: table is out of date ({len(missing)} missing, {len(extra)} removed rows); run export {lang}", file=sys.stderr)
        if drifted:
            print(f"i18n: {lang}: {drifted} rows changed in English since the last export; run export {lang}", file=sys.stderr)
        print(f"i18n: {lang}: {len(table) - empty} of {len(table)} translated, {stale} to check")
        # The resources are generated: a hand edit would be lost at the next import.
        resource = resource_path(lang)
        if not resource.is_file():
            print(f"i18n: {lang}: {resource.relative_to(ROOT)} does not exist; run import {lang}", file=sys.stderr)
            issues = issues + ["resources missing"]
        elif resource.read_text(encoding="utf-8") != render(lang):
            print(f"i18n: {lang}: {resource.relative_to(ROOT)} does not match the table; "
                  f"put the change in translations/{lang}.csv and run import {lang}", file=sys.stderr)
            issues = issues + ["resources differ"]
        # An out-of-date table only means some strings show in English; adding a string must not
        # require touching every table, so only rows that would break the app fail the check.
        failed = failed or bool(issues)
    if failed:
        sys.exit(1)


def import_table(lang):
    issues = problems(lang)
    if issues:
        for issue in issues:
            print(f"i18n: {lang}: {issue}", file=sys.stderr)
        fail("fix the rows above before importing")
    out = resource_path(lang)
    out.parent.mkdir(exist_ok=True)
    # Fixed LF line ends, so a table imported on Windows produces the same file as anywhere else.
    out.write_text(render(lang), encoding="utf-8", newline="\n")
    print(f"i18n: wrote {out.relative_to(ROOT)}")


def resource_path(lang):
    return RES / f"values-{LANGUAGES[lang][0]}" / "strings.xml"


def render(lang):
    """The resource file import writes for the table as it stands."""
    _, categories = LANGUAGES[lang]
    table = read_table(lang)
    lines = ['<?xml version="1.0" encoding="utf-8"?>',
             f"<!-- Generated from translations/{lang}.csv by tools/i18n.py import; edit the table instead. -->",
             "<resources>"]
    plurals = {}
    for (key, quantity), row in table.items():
        text = row["translation"]
        if not text:
            continue  # Untranslated rows fall back to English.
        if quantity:
            plurals.setdefault(key, {})[quantity] = text
        else:
            lines.append(f'    <string name="{key}">{xml_text(escape(text))}</string>')
    for key, items in plurals.items():
        # A plural needs every category the language uses, or Android falls back mid-sentence.
        if set(categories) - items.keys():
            continue
        lines.append(f'    <plurals name="{key}">')
        for category in categories:
            lines.append(f'        <item quantity="{category}">{xml_text(escape(items[category]))}</item>')
        lines.append("    </plurals>")
    lines.append("</resources>")
    return "\n".join(lines) + "\n"


def xml_text(text):
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def main(argv):
    if len(argv) < 2 or argv[1] not in ("export", "import", "check"):
        print(__doc__)
        sys.exit(2)
    command, langs = argv[1], argv[2:]
    if command == "check":
        check(langs or list(LANGUAGES))
        return
    if len(langs) != 1:
        fail(f"{command} takes one language: {', '.join(LANGUAGES)}")
    (export if command == "export" else import_table)(langs[0])


if __name__ == "__main__":
    main(sys.argv)
