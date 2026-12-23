#!/usr/bin/env python3
"""Linexa localization resource validator.

Runs without Android, Gradle or any third-party package, so a translator or a CI
job can use it before a full build:

    python3 scripts/i18n/check_resources.py            # errors fail, warnings print
    python3 scripts/i18n/check_resources.py --strict   # warnings fail too
    python3 scripts/i18n/check_resources.py --summary  # counts per language only

It enforces the rules the Android build and Android lint enforce late (or not at
all), plus project rules:

  E1  every strings.xml is well-formed XML and every name is a valid identifier
  E2  no duplicate <string>/<plurals> names inside a file
  E3  every non-English file has exactly the English key set
        (keys marked translatable="false" in values/ are exempt)
  E4  format placeholders (%s, %1$d, %%) match the English source one-to-one
  E5  a string with 2+ placeholders uses positional form (%1$s, %2$s)
  E6  plurals: every item set contains `other`; each language declares
        exactly the CLDR categories it needs
  E7  an apostrophe is escaped (\\') or the whole string is double-quoted
  E8  inline markup (<b>, <i>, <u>, <a>, <xliff:g>) matches the source
  E9  res/xml/locales_config.xml, the values-* folders and AppLanguage agree
  E10 a `formatted="false"` source keeps that attribute in every locale
  W1  non-English text identical to English (possible untranslated string)
  W2  leading/trailing whitespace differs from the English source
  W3  a string meant for a script that is not Latin contains no letters of it

Formatting checks are deliberately skipped for resources declared
`formatted="false"`: a literal `%` (for example "76% smaller app") is text, not
a format specifier, and earlier versions of this script mis-read the `% s` in
"76% smaller" as a `%s` placeholder and reported false mismatches in every
locale. The attribute is authoritative — Android itself does not format those
strings.
"""
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
RES = os.path.join(ROOT, 'app', 'src', 'main', 'res')
LANG_KT = os.path.join(ROOT, 'app', 'src', 'main', 'java', 'com', 'fem', 'linexa',
                       'domain', 'settings', 'AppLanguage.kt')

# CLDR plural categories per language (cardinal), matching the categories
# Android lint (AGP 8.5 / lint-checks 31.5, CLDR 36) requires. `other` is always
# required and is included explicitly here so E6 also checks for it.
#   ar: zero, one, two, few, many, other
#   de/es/fr/pt: one, other     ja/zh: other     fa/hi: one, other
#   ru: one, few, many, other
PLURALS = {
    'en': {'one', 'other'},
    'ar': {'zero', 'one', 'two', 'few', 'many', 'other'},
    'de': {'one', 'other'},
    'es': {'one', 'other'},
    'fa': {'one', 'other'},
    'fr': {'one', 'other'},
    'hi': {'one', 'other'},
    'ja': {'other'},
    'pt': {'one', 'other'},
    'ru': {'one', 'few', 'many', 'other'},
    'zh': {'other'},
}
# Script detection for languages whose primary script is not Latin. Arabic and
# Persian share the Arabic block; Japanese is tested for kana *or* kanji so a
# short hiragana-only label still counts as translated.
SCRIPT = {
    'ar': re.compile('[\u0600-\u06FF]'),
    'fa': re.compile('[\u0600-\u06FF]'),
    'zh': re.compile('[\u4E00-\u9FFF]'),
    'hi': re.compile('[\u0900-\u097F]'),
    'ru': re.compile('[\u0400-\u04FF]'),
    'ja': re.compile('[\u3040-\u30FF\u4E00-\u9FFF]'),
}
# Strings that are legitimately the same in every language (product names, units,
# protocol names, native language names). Keep this list short and reviewed.
SAME_OK_PREFIX = ('global_settings_language_',)
INVARIANT_FILE = os.path.join(os.path.dirname(__file__), 'invariant_strings.txt')


def load_invariants(language=None):
    """Global invariants plus a per-language list of reviewed identical terms.

    The per-language files are deliberately keyed by language: a word that is
    genuinely identical in German ("Terminal", "Name") is not identical in
    French or Japanese. A whole sentence never belongs in either list.
    """
    files = [INVARIANT_FILE]
    if language:
        files.append(os.path.join(os.path.dirname(__file__),
                                  'invariant_strings.%s.txt' % language))
    result = set()
    for path in files:
        if os.path.exists(path):
            result.update(l.strip() for l in open(path, encoding='utf8')
                          if l.strip() and not l.startswith('#'))
    return result

NAME_RE = re.compile(r'^[a-z][a-z0-9_]*$')
PH_RE = re.compile(r'%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?([a-zA-Z%])')
TAG_RE = re.compile(r'</?\s*(b|i|u|a|xliff:g|font|small|big|sup|sub)\b')


def lang_of(path):
    folder = os.path.basename(os.path.dirname(path))
    return 'en' if folder == 'values' else folder.split('-', 1)[1]


def placeholders(text):
    text = text.replace('%%', '')
    return sorted((m.group(1) or '', m.group(2)) for m in PH_RE.finditer(text))


def load(path, errors):
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as exc:
        errors.append(f'E1 {path}: not well-formed XML: {exc}')
        return None
    seen = Counter()
    strings, plurals, meta = {}, {}, {}
    for el in root:
        if el.tag not in ('string', 'plurals', 'string-array'):
            continue
        name = el.get('name')
        if not name or not NAME_RE.match(name):
            errors.append(f'E1 {path}: invalid resource name {name!r}')
            continue
        seen[(el.tag, name)] += 1
        meta[name] = el.get('translatable')
        if el.tag == 'string':
            raw = ''.join(el.itertext())
            strings[name] = raw
            meta[name + '#formatted'] = el.get('formatted')
            meta[name + '#raw'] = ET.tostring(el, encoding='unicode')
        elif el.tag == 'plurals':
            plurals[name] = {i.get('quantity'): ''.join(i.itertext()) for i in el}
    for (tag, name), n in seen.items():
        if n > 1:
            errors.append(f'E2 {path}: duplicate <{tag} name="{name}"> x{n}')
    return strings, plurals, meta


def apostrophe_ok(text):
    t = text.strip()
    if len(t) >= 2 and t[0] == '"' and t[-1] == '"':
        return True
    return not re.search(r"(?<!\\)'", text)


def main():
    strict = '--strict' in sys.argv
    summary_only = '--summary' in sys.argv
    errors, warns = [], []
    files = sorted(glob.glob(os.path.join(RES, 'values*', 'strings.xml')))
    data = {}
    for f in files:
        got = load(f, errors)
        if got:
            data[lang_of(f)] = got
    if 'en' not in data:
        print('FATAL: values/strings.xml missing or unreadable')
        return 2
    es, ep, em = data['en']
    exempt = {k for k, v in em.items() if v == 'false'}
    # Resources whose English source is `formatted="false"` must not be checked
    # for placeholders: a literal percent sign is text here, not a format token
    # ("76% smaller app" is not 76% + an `s` placeholder). See module docstring.
    literal = {k for k in es if em.get(k + '#formatted') == 'false'}
    invariant = load_invariants()
    for k in sorted(invariant - set(es)):
        warns.append(f'W4 invariant_strings.txt lists unknown key {k}')
    per_lang = {lang: load_invariants(lang) for lang in data}
    for lang, keys in sorted(per_lang.items()):
        for k in sorted(keys - set(es)):
            warns.append(f'W4 invariant_strings.{lang}.txt lists unknown key {k}')
    translatable = [k for k in es if k not in exempt]

    for lang, (s, p, m) in sorted(data.items()):
        lang_invariant = per_lang.get(lang, set())
        for k, v in s.items():
            if not apostrophe_ok(v):
                errors.append(f'E7 {lang}:{k}: unescaped apostrophe')
        for k, forms in p.items():
            for q, v in forms.items():
                if not apostrophe_ok(v):
                    errors.append(f'E7 {lang}:{k}[{q}]: unescaped apostrophe')
        if lang == 'en':
            continue
        for k in translatable:
            if k not in s:
                errors.append(f'E3 {lang}: missing string {k}')
        for k in s:
            if k not in es:
                errors.append(f'E3 {lang}: extra string {k} (not in values/)')
        for k in ep:
            if k not in p:
                errors.append(f'E3 {lang}: missing plurals {k}')
        for k in p:
            if k not in ep:
                errors.append(f'E3 {lang}: extra plurals {k}')
        for k, v in s.items():
            if k not in es:
                continue
            if k in literal:
                if m.get(k + '#formatted') != 'false':
                    errors.append(
                        f'E10 {lang}:{k}: literal-percent resource must keep formatted="false"'
                    )
                continue
            if placeholders(v) != placeholders(es[k]):
                errors.append(f'E4 {lang}:{k}: placeholders {placeholders(v)} != en {placeholders(es[k])}')
            if len(placeholders(v)) >= 2 and any(not n for n, _ in placeholders(v)):
                errors.append(f'E5 {lang}:{k}: multiple placeholders must be positional (%1$s)')
            if sorted(TAG_RE.findall(v)) != sorted(TAG_RE.findall(es[k])):
                errors.append(f'E8 {lang}:{k}: inline markup differs from en')
            if v == es[k] and re.search('[A-Za-z]{4}', es[k]) and not k.startswith(SAME_OK_PREFIX) \
                    and k not in invariant and k not in lang_invariant:
                warns.append(f'W1 {lang}:{k}: identical to English: {es[k][:60]!r}')
            if v.strip() and (v != v.strip()) != (es[k] != es[k].strip()):
                warns.append(f'W2 {lang}:{k}: leading/trailing whitespace differs from en')
            sc = SCRIPT.get(lang)
            if sc and re.search('[A-Za-z]*[a-z][A-Za-z]{3,}', v) and not sc.search(v) \
                    and not k.startswith(SAME_OK_PREFIX) \
                    and k not in invariant and k not in lang_invariant:
                warns.append(f'W3 {lang}:{k}: has Latin words but no {lang} script')
        need = PLURALS.get(lang)
        for k, forms in p.items():
            if 'other' not in forms:
                errors.append(f'E6 {lang}:{k}: plurals missing `other`')
            if need is not None and set(forms) != need:
                errors.append(f'E6 {lang}:{k}: categories {sorted(forms)} != required {sorted(need)}')
            if k in ep and k not in literal:
                for q, v in forms.items():
                    if placeholders(v) and placeholders(v) != placeholders(ep[k].get('other', '')) \
                            and 'one' != q:
                        errors.append(f'E4 {lang}:{k}[{q}]: placeholders differ from en other')
    for k, forms in ep.items():
        if 'other' not in forms:
            errors.append(f'E6 en:{k}: plurals missing `other`')
        if set(forms) != PLURALS['en']:
            errors.append(f'E6 en:{k}: categories {sorted(forms)}')
    for lang in data:
        if lang not in PLURALS:
            errors.append(f'E6 {lang}: no CLDR plural rule registered in PLURALS — add one')

    # E9: locales_config.xml / folders / AppLanguage
    cfg = os.path.join(RES, 'xml', 'locales_config.xml')
    declared = set()
    if os.path.exists(cfg):
        for el in ET.parse(cfg).getroot():
            declared.add(el.get('{http://schemas.android.com/apk/res/android}name', ''))
    folders = set(data)
    if declared != folders:
        errors.append(f'E9 locales_config {sorted(declared)} != values-* folders {sorted(folders)}')
    if os.path.exists(LANG_KT):
        kt = open(LANG_KT, encoding='utf8').read()
        keys = set(re.findall(r'^\s+[A-Z]+\("([a-z\-]+)"\)', kt, re.M)) - {'system'}
        if keys != folders:
            errors.append(f'E9 AppLanguage keys {sorted(keys)} != values-* folders {sorted(folders)}')

    print('Linexa localization resources')
    print(f'  source strings (values/): {len(es)} strings, {len(ep)} plurals')
    for lang, (s, p, _) in sorted(data.items()):
        print(f'  {lang:3} {len(s):5} strings {len(p):3} plurals')
    if not summary_only:
        for w in warns:
            print(' ', w)
        for e in errors:
            print(' ', e)
    print(f'RESULT: {len(errors)} error(s), {len(warns)} warning(s)')
    return 1 if errors or (strict and warns) else 0


if __name__ == '__main__':
    sys.exit(main())
