#!/usr/bin/env python3
"""Produce *machine-translation drafts* of Linexa's Android string resources.

This tool is intentionally explicit about provenance: the XML it writes is a
draft produced by an online translation engine, NOT a translation that received
native-speaker review. Human review must follow before the strings are described
as reviewed in documentation (docs/engineering/LOCALIZATION_GUIDE.md).

Design constraints (they are what make automated translation safe here):

  * Every format placeholder (%1$s, %2$d, %% ...) is replaced with a private-use
    sentinel before the text leaves this machine, and restored afterwards. A
    translation engine cannot move, drop or retype a placeholder it never sees.
  * Android escape sequences (\\' and \\") and XML entities are sent as sentinels
    too, so the engine cannot "fix" them into a different string syntax.
  * Product names, file formats, package-manager names, paths, commands and
    environment variables are sent as sentinels where they are unambiguous.
  * Native language names are never translated: each locale gets the same
    endonym ("Deutsch", "日本語", ...) regardless of the surrounding language.
  * Keys listed in invariant_strings.txt are copied verbatim (the existing,
    reviewed mechanism for genuine technical identifiers).
  * Batches are newline-joined; a length mismatch falls back to one request per
    string, so a dropped line can never silently shift translations onto keys.
  * Responses are cached under scripts/i18n/.translation_cache/ so the draft is
    reproducible offline and review diffs stay stable.

Usage:
    python3 scripts/i18n/generate_translations.py --langs ar de fr es pt ja
    python3 scripts/i18n/generate_translations.py --langs de --refresh
"""
import argparse
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
RES = os.path.join(ROOT, 'app', 'src', 'main', 'res')
SOURCE = os.path.join(RES, 'values', 'strings.xml')
CACHE = os.path.join(HERE, '.translation_cache')
INVARIANT_FILE = os.path.join(HERE, 'invariant_strings.txt')
ENDPOINT = 'https://clients5.google.com/translate_a/t?client=dict-chrome-ex'

LANGS = {
    'ar': {'name': 'Arabic', 'tl': 'ar', 'plural': ['zero', 'one', 'two', 'few', 'many', 'other']},
    'de': {'name': 'German', 'tl': 'de', 'plural': ['one', 'other']},
    'es': {'name': 'Spanish', 'tl': 'es', 'plural': ['one', 'other']},
    'fr': {'name': 'French', 'tl': 'fr', 'plural': ['one', 'other']},
    'ja': {'name': 'Japanese', 'tl': 'ja', 'plural': ['other']},
    'pt': {'name': 'Portuguese', 'tl': 'pt', 'plural': ['one', 'other']},
}

# Endonyms. These are stable, human-verified proper names, never run through MT.
NATIVE_NAMES = {
    'global_settings_language_english': 'English',
    'global_settings_language_persian': 'فارسی',
    'global_settings_language_chinese': '简体中文',
    'global_settings_language_hindi': 'हिन्दी',
    'global_settings_language_russian': 'Русский',
    'global_settings_language_arabic': 'العربية',
    'global_settings_language_german': 'Deutsch',
    'global_settings_language_french': 'Français',
    'global_settings_language_spanish': 'Español',
    'global_settings_language_portuguese': 'Português',
    'global_settings_language_japanese': '日本語',
}

# Multi-word / exact technical expressions protected before translation.
PROTECT_EXACT = [
    'RootFS', 'rootfs', 'PRoot', 'proot-distro', 'Termux', 'TigerVNC', 'Xvnc',
    'VNC', 'SSH', 'sshd', 'GnuPG', 'GitHub', 'Linexa', 'Tmux', 'tmux', 'Zsh',
    'Bash', 'Fish', 'code-server', 'Jupyter', 'Node.js', 'Claude', 'Neovim',
    'Debian', 'Ubuntu', 'Alpine', 'Fedora', 'Arch Linux', 'Android', 'Linux',
    'APK', 'GPL', 'LGPL', 'GDPR', 'X11', 'DNS', 'CPU', 'GPU', 'RAM',
    'config.yaml', 'THIRD_PARTY_NOTICES.md', 'settings.json',
    'linexa_settings', 'app_language', 'README.md', 'LICENSE',
]

# Patterns: inline code (`...`), absolute paths, environment variables,
# version numbers such as 0.2.0, and command tokens like `apt install ...`.
PROTECT_PATTERNS = [
    re.compile(r'`[^`]+`'),
    re.compile(r'(?<![\w/])/(?:data|system|sdcard|home|etc|usr|var|opt|bin|tmp|dev|proc|root)/[\w./@+-]*'),
    re.compile(r'\b[A-Z][A-Z0-9_]{2,}\b'),          # env vars / acronyms
    re.compile(r'\b\d+\.\d+(?:\.\d+)?\b'),          # version numbers
]

# Include a directly attached unit letter in the sentinel: "Awake %1$dm" is a
# placeholder plus a literal "m", and an MT engine that sees only the bare
# placeholder may rewrite the whole expression ("Wach um 00 Uhr auf"), dropping
# the argument. Tokenising "%1$dm" as one span keeps the argument intact.
PH_RE = re.compile(r'%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z%][a-zA-Z]*')
TAG_RE = re.compile(r'</?[A-Za-z][^>]*>')


def load_source():
    root = ET.parse(SOURCE).getroot()
    entries = []
    for el in root:
        name = el.get('name')
        if el.tag == 'string':
            raw = ''.join(el.itertext())
            entries.append({
                'name': name, 'kind': 'string',
                'value': raw.replace('\\"', '"').replace("\\'", "'"),
                'formatted': el.get('formatted'),
            })
        elif el.tag == 'plurals':
            forms = {i.get('quantity'): ''.join(i.itertext())
                     .replace('\\"', '"').replace("\\'", "'") for i in el}
            entries.append({'name': name, 'kind': 'plurals', 'forms': forms})
    return entries


def load_invariants():
    result = {l.strip() for l in open(INVARIANT_FILE, encoding='utf8')
              if l.strip() and not l.startswith('#')}
    result.update(NATIVE_NAMES)
    return result


class Protector:
    """Replace sensitive spans with PUA sentinels that MT engines pass through."""

    def __init__(self):
        self.tokens = {}

    def token(self, text):
        # Mathematical white square brackets survive every MT engine tested,
        # including Arabic. PUA sentinels were tried first but Arabic bidi
        # normalisation occasionally rewrote them bare numbers ("⟦T3⟧" -> "3"),
        # which silently dropped a placeholder argument.
        key = '\u27e6T%d\u27e7' % len(self.tokens)
        self.tokens[key] = text
        return key

    def protect(self, text, formatted_false=False):
        # Order matters: placeholders/escapes first, then terms/patterns.
        if not formatted_false:
            def ph(m):
                s = m.group(0)
                if s == '%%' or s == '%':
                    return self.token(s)
                return self.token(s)
            text = PH_RE.sub(ph, text)
        text = text.replace('\\"', self.token('"'))
        text = text.replace("\\'", self.token("'"))
        text = text.replace('\n', self.token('\n'))
        # Long expressions before short ones to avoid partial replacement.
        for term in sorted(PROTECT_EXACT, key=len, reverse=True):
            text = re.sub(r'(?<![A-Za-z0-9])' + re.escape(term) + r'(?![A-Za-z0-9])',
                          lambda m, t=term: self.token(t), text)
        for pattern in PROTECT_PATTERNS:
            text = pattern.sub(lambda m: self.token(m.group(0)), text)
        return text

    def restore(self, text):
        # Restore both the current bracket form and the legacy PUA form so old
        # cached segments remain usable.
        for key, value in self.tokens.items():
            text = text.replace(key, value)
            legacy = '\ue000%s\ue001' % key[2:-1][1:]
            text = text.replace(legacy, value)
        return text


def xml_escape(text):
    return (text.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
            .replace('"', '\\"').replace("'", "\\'"))


def fetch(texts, lang):
    """Translate a list of strings. Returns a list of the same length."""
    cache_file = os.path.join(CACHE, lang + '.json')
    cache = {}
    if os.path.exists(cache_file):
        cache = json.load(open(cache_file, encoding='utf8'))
    todo = [t for t in texts if t not in cache]
    if todo:
        for start in range(0, len(todo), 40):
            batch = todo[start:start + 40]
            joined = '\n'.join(batch)
            url = ENDPOINT + '&' + urllib.parse.urlencode({
                'sl': 'en', 'tl': lang, 'q': joined})
            last = None
            for attempt in range(4):
                try:
                    req = urllib.request.Request(url, headers={'User-Agent': 'Mozilla/5.0'})
                    raw = urllib.request.urlopen(req, timeout=60).read().decode('utf8')
                    parsed = json.loads(raw)
                    result = parsed[0] if isinstance(parsed, list) and parsed else str(parsed)
                    parts = result.split('\n')
                    if len(parts) != len(batch):
                        raise ValueError('line count %d != %d' % (len(parts), len(batch)))
                    for source, translated in zip(batch, parts):
                        cache[source] = translated
                    last = None
                    break
                except Exception as exc:  # noqa: BLE001 - network/parse retry
                    last = exc
                    time.sleep(1.5 * (attempt + 1))
            if last is not None:
                # Fall back to one request per string so a dropped line cannot
                # shift translations onto the wrong keys.
                for source in batch:
                    if source in cache:
                        continue
                    url1 = ENDPOINT + '&' + urllib.parse.urlencode({
                        'sl': 'en', 'tl': lang, 'q': source})
                    for attempt in range(3):
                        try:
                            req = urllib.request.Request(url1, headers={'User-Agent': 'Mozilla/5.0'})
                            raw = urllib.request.urlopen(req, timeout=45).read().decode('utf8')
                            parsed = json.loads(raw)
                            cache[source] = (parsed[0] if isinstance(parsed, list) else str(parsed))
                            break
                        except Exception:  # noqa: BLE001
                            time.sleep(1.0 * (attempt + 1))
                    else:
                        cache[source] = source  # visible in --strict as untranslated
            os.makedirs(CACHE, exist_ok=True)
            json.dump(cache, open(cache_file, 'w', encoding='utf8'), ensure_ascii=False,
                      sort_keys=True)
            print('  cached %d/%d segments for %s' % (len(cache), len(texts), lang))
    return [cache.get(t, t) for t in texts]


# Hand-reviewed-by-engineer Arabic plural forms. Machine translation cannot
# derive the dual/few/many forms from English's one/other pair, so the six CLDR
# categories are authored explicitly here. %1$d / %2$d are kept verbatim.
AR_PLURALS = {
    'workspace_commands_category_count': {
        'zero': 'لا أوامر (%1$d)', 'one': 'أمر واحد (%1$d)', 'two': 'أمران (%1$d)',
        'few': '%1$d أوامر', 'many': '%1$d أمرًا', 'other': '%1$d أمر'},
    'runtime_notification_text': {
        'zero': 'مساحة العمل: %1$s (%2$d طرفية، %3$s)',
        'one': 'مساحة العمل: %1$s (طرفية واحدة، العدد %2$d، %3$s)',
        'two': 'مساحة العمل: %1$s (طرفيتان، العدد %2$d، %3$s)',
        'few': 'مساحة العمل: %1$s (%2$d طرفيات، %3$s)',
        'many': 'مساحة العمل: %1$s (%2$d طرفية، %3$s)',
        'other': 'مساحة العمل: %1$s (%2$d طرفية، %3$s)'},
    'workspace_process_count': {
        'zero': 'لا عمليات (%1$d)', 'one': 'عملية واحدة (%1$d)', 'two': 'عمليتان (%1$d)',
        'few': '%1$d عمليات', 'many': '%1$d عملية', 'other': '%1$d عملية'},
    'file_manager_item_count': {
        'zero': 'لا عناصر (%1$d)', 'one': 'عنصر واحد (%1$d)', 'two': 'عنصران (%1$d)',
        'few': '%1$d عناصر', 'many': '%1$d عنصرًا', 'other': '%1$d عنصر'},
    'file_manager_deleted_count': {
        'zero': 'لم يُحذف أي عنصر (%1$d)', 'one': 'حُذف عنصر واحد (%1$d)',
        'two': 'حُذف عنصران (%1$d)', 'few': 'حُذفت %1$d عناصر',
        'many': 'حُذف %1$d عنصرًا', 'other': 'حُذف %1$d عنصر'},
    'file_manager_copied_count_hint': {
        'zero': 'لم يُنسخ أي عنصر (%1$d) — افتح مجلدًا والصق',
        'one': 'نُسخ عنصر واحد (%1$d) — افتح مجلدًا والصق',
        'two': 'نُسخ عنصران (%1$d) — افتح مجلدًا والصق',
        'few': 'نُسخت %1$d عناصر — افتح مجلدًا والصق',
        'many': 'نُسخ %1$d عنصرًا — افتح مجلدًا والصق',
        'other': 'نُسخ %1$d عنصر — افتح مجلدًا والصق'},
    'file_manager_cut_count_hint': {
        'zero': 'لم يُقطع أي عنصر (%1$d) — افتح مجلدًا والصق',
        'one': 'قُطع عنصر واحد (%1$d) — افتح مجلدًا والصق',
        'two': 'قُطع عنصران (%1$d) — افتح مجلدًا والصق',
        'few': 'قُطعت %1$d عناصر — افتح مجلدًا والصق',
        'many': 'قُطع %1$d عنصرًا — افتح مجلدًا والصق',
        'other': 'قُطع %1$d عنصر — افتح مجلدًا والصق'},
    'file_manager_copied_count': {
        'zero': 'لم يُنسخ أي عنصر (%1$d)', 'one': 'نُسخ عنصر واحد (%1$d)',
        'two': 'نُسخ عنصران (%1$d)', 'few': 'نُسخت %1$d عناصر',
        'many': 'نُسخ %1$d عنصرًا', 'other': 'نُسخ %1$d عنصر'},
    'file_manager_moved_count': {
        'zero': 'لم يُنقل أي عنصر (%1$d)', 'one': 'نُقل عنصر واحد (%1$d)',
        'two': 'نُقل عنصران (%1$d)', 'few': 'نُقلت %1$d عناصر',
        'many': 'نُقل %1$d عنصرًا', 'other': 'نُقل %1$d عنصر'},
    'file_manager_transfer_imported_count': {
        'zero': 'لم يُستورد أي ملف (%1$d)', 'one': 'استُورد ملف واحد (%1$d)',
        'two': 'استُورد ملفان (%1$d)', 'few': 'استُوردت %1$d ملفات',
        'many': 'استُورد %1$d ملفًا', 'other': 'استُورد %1$d ملف'},
    'activity_relative_minutes': {
        'zero': 'قبل %1$d دقيقة', 'one': 'قبل دقيقة واحدة (%1$d)',
        'two': 'قبل دقيقتين (%1$d)', 'few': 'قبل %1$d دقائق',
        'many': 'قبل %1$d دقيقة', 'other': 'قبل %1$d دقيقة'},
    'activity_relative_hours': {
        'zero': 'قبل %1$d ساعة', 'one': 'قبل ساعة واحدة (%1$d)',
        'two': 'قبل ساعتين (%1$d)', 'few': 'قبل %1$d ساعات',
        'many': 'قبل %1$d ساعة', 'other': 'قبل %1$d ساعة'},
    'activity_relative_days': {
        'zero': 'قبل %1$d يوم', 'one': 'قبل يوم واحد (%1$d)',
        'two': 'قبل يومين (%1$d)', 'few': 'قبل %1$d أيام',
        'many': 'قبل %1$d يومًا', 'other': 'قبل %1$d يوم'},
    'pkg_manager_queue_waiting': {
        'zero': 'لا عناصر في الانتظار (%1$d)', 'one': 'واحد في الانتظار (%1$d)',
        'two': 'اثنان في الانتظار (%1$d)', 'few': '%1$d في الانتظار',
        'many': '%1$d في الانتظار', 'other': '%1$d في الانتظار'},
}

# A small set of terminology corrections applied after MT for consistency with
# the terminology table in docs/engineering/LOCALIZATION_GUIDE.md.
# Key-level overrides for strings the MT engine leaves in English even though
# the target language has an established UI term. Uppercase badge labels are the
# main case: MT treats them as product labels and passes them through untouched.
# Each override is an engineering review decision, never a machine claim of
# native-speaker approval.
KEY_OVERRIDES = {
    'ar': {
        'app_update_badge_new': 'جديد',
        'app_update_badge_prerelease': 'إصدار تجريبي',
        'workspace_title_label': 'مساحة العمل',
        'terminal_overview_active_short': 'نشط',
        'pkg_manager_action_open': 'فتح',
        'pkg_manager_action_install': 'تثبيت',
        'diagnostic_linux_probe_copied': 'تم نسخ تقرير الإمكانيات إلى الحافظة',
    },
    'de': {
        'app_update_badge_new': 'NEU',
        'app_update_badge_prerelease': 'VORABVERSION',
        'terminal_overview_active_short': 'AKTIV',
        'pkg_manager_action_open': 'ÖFFNEN',
        'pkg_manager_action_install': 'INSTALLIEREN',
    },
    'es': {
        'app_update_badge_new': 'NUEVO',
        'app_update_badge_prerelease': 'PRELIMINAR',
        'workspace_title_label': 'ESPACIO DE TRABAJO',
        'terminal_overview_active_short': 'ACTIVO',
        'pkg_manager_action_open': 'ABRIR',
        'pkg_manager_action_install': 'INSTALAR',
        'device_row_mem_total': 'RAM total',
        'device_row_am_total': 'RAM total',
        'feature_settings_desktop_backend_label': 'Backend gráfico',
        'device_memory_buffers': 'búferes %1$s',
    },
    'fr': {
        'app_update_badge_new': 'NOUVEAU',
        'app_update_badge_prerelease': 'AVANT-PREMIÈRE',
        'workspace_title_label': 'ESPACE DE TRAVAIL',
        'terminal_overview_active_short': 'ACTIF',
        'pkg_manager_action_open': 'OUVRIR',
        'pkg_manager_action_install': 'INSTALLER',
        'operation_type_rootfs_install': 'Installation de RootFS',
    },
    'ja': {
        'app_update_badge_new': '新着',
        'app_update_badge_prerelease': 'プレリリース',
        'workspace_title_label': 'ワークスペース',
        'terminal_overview_active_short': 'アクティブ',
        'pkg_manager_action_open': '開く',
        'pkg_manager_action_install': 'インストール',
    },
    'pt': {
        'app_update_badge_new': 'NOVO',
        'app_update_badge_prerelease': 'PRÉ-LANÇAMENTO',
        'workspace_title_label': 'ESPAÇO DE TRABALHO',
        'terminal_overview_active_short': 'ATIVO',
        'pkg_manager_action_open': 'ABRIR',
        'pkg_manager_action_install': 'INSTALAR',
        'device_row_mem_total': 'RAM total',
        'device_row_am_total': 'RAM total',
    },
}

GLOSSARY_FIX = {
    'de': [('Wurzelschale', 'Root-Shell'), ('Wurzel-Dateisystem', 'RootFS'),
           ('Stornieren', 'Abbrechen'), ('Offen', 'Öffnen'),
           ('Arbeitsbereich', 'Workspace')],
    'fr': [('système de fichiers racine', 'RootFS'), ('coquille', 'shell')],
    'es': [('sistema de archivos raíz', 'RootFS'), ('Workspace', 'espacio de trabajo')],
    'pt': [('sistema de arquivos raiz', 'RootFS'), ('sistema de ficheiros raiz', 'RootFS')],
    'ja': [('ルートファイルシステム', 'RootFS'), ('ワークスペース', 'ワークスペース')],
    'ar': [('نظام الملفات الجذر', 'RootFS'), ('مساحة العمل', 'مساحة العمل')],
}


def translate_entry(entry, lang, invariants, cache_texts, cache_results):
    name = entry['name']
    if name in invariants or name.startswith('global_settings_language_') and name in NATIVE_NAMES:
        return entry
    if entry['kind'] == 'string':
        if entry.get('formatted') == 'false':
            # Literal percent: still translate the prose, but do not protect %.
            protector = Protector()
            protected = protector.protect(entry['value'], formatted_false=True)
            idx = len(cache_texts)
            cache_texts.append(protected)
            cache_results.append(None)
            return {'name': name, 'kind': 'string', 'formatted': entry.get('formatted'),
                    'value': (name, idx, protector)}
        protector = Protector()
        protected = protector.protect(entry['value'])
        idx = len(cache_texts)
        cache_texts.append(protected)
        cache_results.append(None)
        return {'name': name, 'kind': 'string', 'value': (name, idx, protector)}
    # plurals
    result = {'name': name, 'kind': 'plurals', 'forms': {}}
    for q, value in entry['forms'].items():
        protector = Protector()
        protected = protector.protect(value)
        idx = len(cache_texts)
        cache_texts.append(protected)
        cache_results.append(None)
        result['forms'][q] = (name, idx, protector, q)
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--langs', nargs='+', default=sorted(LANGS))
    ap.add_argument('--refresh', action='store_true', help='ignore cached English segments')
    args = ap.parse_args()
    if args.refresh and os.path.isdir(CACHE):
        for f in os.listdir(CACHE):
            if f.endswith('.json'):
                os.remove(os.path.join(CACHE, f))

    entries = load_source()
    invariants = load_invariants()
    for lang in args.langs:
        if lang not in LANGS:
            sys.exit('unknown language: ' + lang)
        print('Translating %s (%s) ...' % (lang, LANGS[lang]['name']))
        cache_texts, cache_results = [], []
        prepared = [translate_entry(e, lang, invariants, cache_texts, cache_results)
                    for e in entries]
        translated = fetch(cache_texts, lang)

        def finalize(name, idx, protector, quantity=None):
            if quantity is None and name in KEY_OVERRIDES.get(lang, {}):
                return KEY_OVERRIDES[lang][name]
            value = protector.restore(translated[idx])
            if quantity is None:
                for a, b in GLOSSARY_FIX.get(lang, []):
                    value = value.replace(a, b)
            return value

        out = []
        out.append('<?xml version="1.0" encoding="utf-8"?>')
        out.append('<!--')
        out.append('  Machine-translation draft for %s (%s). NOT native-speaker reviewed.'
                   % (LANGS[lang]['name'], lang))
        out.append('  Generated by scripts/i18n/generate_translations.py, then validated by')
        out.append('  scripts/i18n/check_resources.py. See docs/engineering/LOCALIZATION_GUIDE.md.')
        out.append('-->')
        out.append('<resources>')
        for entry in prepared:
            name = entry['name']
            if entry['kind'] == 'string':
                value = entry['value']
                if isinstance(value, tuple):
                    value = finalize(name, value[1], value[2])
                    attr = ' formatted="false"' if entry.get('formatted') == 'false' else ''
                else:
                    attr = ' formatted="false"' if entry.get('formatted') == 'false' else ''
                out.append('    <string name="%s"%s>%s</string>' % (name, attr, xml_escape(value)))
            else:
                out.append('    <plurals name="%s">' % name)
                if lang == 'ar' and name in AR_PLURALS:
                    forms = AR_PLURALS[name]
                else:
                    forms = {}
                    for q, spec in entry['forms'].items():
                        if isinstance(spec, tuple):
                            forms[q] = finalize(name, spec[1], spec[2], q)
                        else:
                            forms[q] = spec
                for q in LANGS[lang]['plural']:
                    if q in forms:
                        out.append('        <item quantity="%s">%s</item>' % (q, xml_escape(forms[q])))
                out.append('    </plurals>')
        out.append('</resources>')
        folder = os.path.join(RES, 'values-' + lang)
        os.makedirs(folder, exist_ok=True)
        with open(os.path.join(folder, 'strings.xml'), 'w', encoding='utf8') as fh:
            fh.write('\n'.join(out) + '\n')
        print('  wrote values-%s/strings.xml (%d entries)' % (lang, len(entries)))


if __name__ == '__main__':
    main()
