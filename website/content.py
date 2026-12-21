"""Canonical documentation inputs shared by rendering and validation."""
from collections import Counter
from datetime import date
from html import escape
from pathlib import Path
import json
from website.evidence_registry import HINT, RegistrySources, references, registries
import re
from urllib.parse import urlsplit, unquote

from markdown_it import MarkdownIt
from website.markdown import EVIDENCE_GUIDES, slug
from website.languages import HOMES, HUBS, LANGUAGES, ORIGIN, language_of

LABELS = {'works': 'Reloads', 'opt-in': 'Reloads after you turn on a setting', 'conditional': 'Reloads, with a condition',
          'restart': 'Needs a restart', 'unverified': 'Not verified yet', 'note': 'Note',
          'not-reloaded': 'No change applied'}
TABLE_LABELS = dict(LABELS, **{'opt-in': 'Needs a setting'}, conditional='With conditions', restart='Restart',
                    unverified='Unverified', **{'not-reloaded': 'No reload'})
OVERVIEW_IDS = ['method-body','added-method','repository','bean','mvc','boot-properties','items']
COMMON_IDS = ['method-body','added-method','repository','instance-field','bean','component','bean-factory','mvc','boot-properties','value','items','sap-config','backoffice-config']

GUIDE_IDS = {'sap-commerce': ['items', 'sap-schema', 'sap-config', 'sap-value-rebind', 'sap-localization', 'impex', 'interceptor', 'occ', 'backoffice-config', 'backoffice-socket', 'backoffice-module', 'sap-process', 'sap-solr-reindex', 'webapp-reload', 'sap-webroot', 'extension'], 'spring': ['bean', 'component', 'bean-factory', 'injection', 'new-lifecycle', 'service-advice', 'security', 'aspect', 'scheduled', 'event', 'transaction-event', 'async', 'constructor-helper', 'constructor-dependency', 'custom-scope', 'mvc', 'mvc-interceptor-registration', 'exception-handler', 'binder-model', 'jackson', 'gson', 'constraint', 'web-security', 'kafka', 'jms', 'jms-reply', 'rabbit', 'listener-expression', 'property-route', 'consumer-helper', 'rabbit-helper', 'mixed-listener', 'messaging-advanced', 'condition-recheck', 'serializer'], 'configuration': ['boot-properties', 'boot-yaml', 'key-removal', 'config-topology', 'config-import', 'datasource-switch', 'value', 'xml-property', 'xml-recreate', 'xml-policy', 'xml-unsupported-noop', 'xml-resource', 'message', 'template', 'packaged-resource', 'logging', 'unknown-files'], 'persistence': ['jpa-existing', 'jpa-new', 'jpa-retry', 'jpa-active', 'repository', 'cache', 'custom-cache'], 'java': ['method-body', 'added-method', 'instance-field', 'field-caller', 'static-field', 'static-reset', 'inlined-constant', 'enum-tail', 'enum-reorder', 'interface', 'superclass', 'record-components', 'reflection', 'reflection-other', 'jdk-new'], 'troubleshooting': ['request-boundary', 'build-failure', 'dependency']}
OPTION_GROUPS = {'Common': ['watchDirs', 'excludeClasses', 'excludePatterns', 'debounceMs', 'startupDelaySec', 'structuralReload', 'platform', 'mavenCompiler'], 'SAP Commerce': ['hybrisHome', 'watchExtensions', 'autoCompile', 'autoImpex', 'impexAllowRemove', 'autoUpdateRunningSystem', 'backofficeConfigReset', 'autoSolrReindex'], 'Opt-in behaviour': ['jpaRefresh', 'resetStatics', 'reloadBoundary', 'refreshOwnersOnHelper'], 'Diagnostics': ['verbose', 'startupDumpSec', 'statusPort', 'portFile', 'wrapOutput', 'transformDumpDir', 'verifyTransform', 'sessionLog']}

SUPPORT_COLUMNS = ['ID', 'Area', 'Change', 'Outcome', 'Conditions', 'Next action', 'Reference']


def metadata(repo):
    repo = Path(repo)
    result = json.loads((repo/'docs/site/manifest.json').read_text())
    if 'source_version' in result:
        raise ValueError('Documentation version must come only from gradle.properties')
    result['source_version'] = re.search(r'^pluginVersion=(.+)$',
        (repo/'gradle.properties').read_text(), re.M).group(1).strip()
    reviewed = date.fromisoformat(result['reviewed'])
    months = ('January','February','March','April','May','June','July','August','September','October','November','December')
    result['reviewed_label'] = str(reviewed.day)+' '+months[reviewed.month-1]+' '+str(reviewed.year)
    if not re.fullmatch(r'[a-f0-9]{40}', result['source_commit']):
        raise ValueError('Evidence baseline must be an exact source commit')
    return result


def support_records(repo):
    tokens = MarkdownIt('commonmark').enable('table').parse(
        (Path(repo)/'docs/reload-support.md').read_text())
    rows = []; row = None
    for i, token in enumerate(tokens):
        if token.type == 'tr_open': row = []
        elif token.type == 'inline' and row is not None: row.append(token)
        elif token.type == 'tr_close': rows.append(row); row = None
    def plain(token):
        return ''.join(t.content for t in token.children or [] if t.type in ('text','code_inline','html_inline'))
    if not rows or [plain(t) for t in rows[0]] != SUPPORT_COLUMNS:
        raise ValueError('Support table has missing or reordered columns')
    records = []; ids = set()
    for row in rows[1:]:
        if len(row) != len(SUPPORT_COLUMNS): raise ValueError('Incomplete support row')
        values = [plain(t) for t in row]
        links = [t.attrGet('href') for t in row[-1].children or [] if t.type == 'link_open']
        if len(links) != 1: raise ValueError('Support row needs one canonical reference')
        key, area, title, status, conditions, action, _ = values
        if not re.fullmatch(r'[a-z0-9]+(?:-[a-z0-9]+)*',key) or key in ids:
            raise ValueError('Invalid or duplicate support ID: ' + key)
        if status not in LABELS: raise ValueError('Unknown support outcome: ' + status)
        if not all((area,title,conditions,action)): raise ValueError('Empty support condition/action')
        source = links[0]
        if urlsplit(source).scheme or source.startswith('/'):
            raise ValueError('Support scope must link to a canonical docs reference')
        target = (Path(repo)/'docs'/urlsplit(source).path).resolve()
        if not target.is_relative_to(Path(repo).resolve()):
            raise ValueError('Escaping support reference: '+source)
        source = target.relative_to(Path(repo).resolve()).as_posix() + (('#'+urlsplit(source).fragment) if urlsplit(source).fragment else '')
        ids.add(key)
        records.append(dict(id=key, category=area, title=title, status=status,
                            conditions=conditions, action=action, source=source,
                            presentation='note' if status == 'note' else 'row'))
    if not records: raise ValueError('Empty support table')
    return records


def expand_guide(text, renderer, info):
    if re.search(r"https://github\.com/onurkat/reclazz/blob/[^/]+/(?:docs/[^\s<>\"]+\.md|README\.md)",text):
        raise ValueError("Use a canonical REF for guide reading links")
    values = {'VERSION': info['source_version'], 'BASELINE': info['source_commit'],
              'BASELINE_SHORT': info['source_commit'][:7], 'REVIEWED': info['reviewed'],
              'REVIEWED_DATE': info['reviewed_label']}
    for key, value in values.items(): text = text.replace('{{'+key+'}}', escape(value))
    text = re.sub(r'\{\{REF ([^}]+)\}\}',
        lambda m: escape(renderer.resolve_link('README.md',m[1]),quote=True),text)
    def include(match):
        source, anchor = match[1].split('#',1)
        body = renderer.render(source, section=anchor)
        link = renderer.resolve_link('README.md',match[1])
        return body + '<p class="source-link"><a href="' + escape(link,quote=True) + '">Read the complete reference →</a></p>'
    return re.sub(r'\{\{INCLUDE ([^}]+)\}\}',include,text)


def guide_evidence(renderer, guide):
    """Show the recorded observation and its bounds, with the original data alongside."""
    sections = []
    for name, (target, title) in EVIDENCE_GUIDES.items():
        if target != guide:
            continue
        relative = 'docs/feature-evidence/' + name + '.json'
        data = (renderer.repo / relative).read_bytes()
        record = json.loads(data)
        asset = 'docs/source-assets/' + relative
        renderer.assets[asset] = data
        if record.get('claims'):
            example = record['claims'][0]
            description = example['statement']
            limit = example['limitation']
            label = 'Example from the recorded checks'
        else:
            description = record.get('scope') or record['existing_behavior']
            limit = (record.get('limits') or record['limitations'])[0]
            label = 'What the record covers'
        sections.append(
            '<section><h2 id="evidence-' + name + '">' + escape(title) + ' evidence</h2>'
            '<p><strong>' + label + '.</strong> ' + escape(description) + '</p>'
            '<p><strong>Scope.</strong> ' + escape(limit) + '</p>'
            '<p class="source-link"><a download href="/' + asset + '">Download data (JSON)</a></p></section>')
    return ''.join(sections)


def ai_index(repo, pages, info, public_pages, support, revision, claims):
    """Publish one canonical answer per question, then link to each language's guide hub."""
    from html import unescape
    readme = (Path(repo)/'README.md').read_text()
    intro = readme.split('# Reclazz\n', 1)[1].strip().split('\n\n', 1)[0]
    definition = ' '.join(intro.replace('**', '').split())
    lines = ['# Reclazz', '', '> ' + definition, '',
             f'Build revision {revision}.',
             'Check the conditions for each change and verify the result in the running application.']

    def section(title):
        lines.extend(['', '## ' + title, ''])

    def link(label, url, note):
        lines.append(f'- [{label}]({url}): {note}')

    section('Facts')
    lines.append(f'- **Source version** {claims.get("version", info["source_version"])}')
    if claims:
        lines.extend([
            f'- **Minimum Java version for the agent** {claims["agent_java_min"]}',
            f'- **Tested JDKs** {claims["jdk_tested"]}',
            f'- **IntelliJ IDEA builds** {claims["intellij_builds"]}',
            f'- **Required SAP Commerce scenarios in the default live suite** {claims["sap_scenarios"]}',
            '- **License** Apache 2.0',
            '- **Price** Free',
        ])

    if public_pages:
        section('Product, setup and guides')
        for route, document in public_pages.items():
            if language_of(route) != 'en' or route == HUBS['en']:
                continue
            head = document.split('</head>', 1)[0]
            title = unescape(re.search(r'<title>(.*?)</title>', head, re.S)[1])
            description = unescape(re.search(r'<meta name="description" content="([^"]+)"', head)[1])
            link(title, ORIGIN + route, description)

    section('Documentation and references')
    for page in pages:
        route = '/docs/' + (page['slug']+'/' if page['slug'] else '')
        link(page['nav_title'], ORIGIN + route, page['description'])

    section('Reload conditions')
    link('Reload support matrix (JSON)', ORIGIN + '/docs/assets/support.json',
         'All recorded changes, conditions and next actions.')
    for row in support:
        if row['id'] in ('method-body', 'backoffice-config', 'webapp-reload', 'items', 'sap-schema'):
            link(row['title'], ORIGIN + '/docs/support-matrix/#' + row['id'],
                 row['conditions'] + ' ' + row['action'])

    restarts = [row for row in support if row['status'] == 'restart']
    if restarts:
        section('Changes that require a restart')
        for row in restarts:
            link(row['title'], ORIGIN + '/docs/support-matrix/#' + row['id'],
                 row['conditions'] + ' ' + row['action'])

    home = public_pages.get(HOMES['en'], '').split('</head>', 1)[0]
    for raw in re.findall(r'<script type="application/ld\+json">(.*?)</script>', home, re.S):
        schema = json.loads(raw)
        if schema.get('@type') == 'FAQPage':
            section('Frequently asked questions')
            for question in schema['mainEntity']:
                link(question['name'], question['url'], question['acceptedAnswer']['text'])

    if HUBS['en'] in public_pages:
        section('Guides by language')
        for lang, route in HUBS.items():
            link(LANGUAGES[lang][0], ORIGIN + route, 'Troubleshooting guides.')
    return '\n'.join(lines) + '\n'


def heading_ids(path):
    tokens = MarkdownIt('commonmark', {'html':True}).parse(Path(path).read_text())
    ids = set(); counts = Counter()
    for i, token in enumerate(tokens):
        if token.type == 'heading_open':
            inline = tokens[i+1]
            text = ''.join(t.content for t in inline.children or [] if t.type in ('text','code_inline'))
            anchor = slug(text); n = counts[anchor]; counts[anchor] += 1
            ids.add(anchor + ('-'+str(n) if n else ''))
        if token.type in ('html_block','inline'):
            ids.update(re.findall(r'<a id="([A-Za-z0-9_-]+)"',token.content))
    return ids


def source_link_errors(repo):
    """Check source Markdown too: GitHub reading must work without website aliases."""
    repo = Path(repo).resolve(); errors = []; anchors = {}
    sources = list((repo/'docs').glob('*.md')) + [repo/'README.md',repo/'SECURITY.md']
    for source in sources:
        for token in MarkdownIt('commonmark').parse(source.read_text()):
            for child in token.children or []:
                if child.type != 'link_open': continue
                href = str(child.attrGet('href')); parsed = urlsplit(href)
                if parsed.scheme or parsed.netloc or not parsed.path: continue
                if parsed.path.startswith('/'): continue
                target = (source.parent/unquote(parsed.path)).resolve()
                if not target.is_relative_to(repo):
                    errors.append(str(source.relative_to(repo))+': escaping source link '+href); continue
                if not target.exists(): errors.append(str(source.relative_to(repo))+': missing source '+href)
                elif parsed.fragment and target.suffix == '.md':
                    if target not in anchors: anchors[target] = heading_ids(target)
                    if unquote(parsed.fragment) not in anchors[target]:
                        errors.append(str(source.relative_to(repo))+': missing source anchor '+href)
    return errors


def readable_surface_errors(repo):
    repo = Path(repo).resolve()
    source = repo / 'docs/feature-evidence.md'
    if not source.is_file():
        return []
    sections = {}
    current = None
    for line in source.read_text(encoding='utf-8').splitlines():
        if line.startswith('### '):
            current = line[4:]
        elif line.startswith('**Shipped surfaces:**'):
            sections.setdefault(current, []).append(line)
    errors = []
    sources = RegistrySources(repo)
    for _, record in registries(repo):
        for claim in record['claims']:
            name = claim['id']
            for item in claim['shipped_surfaces']:
                try:
                    if sources.surface(item) != item.get('block_sha256'):
                        raise ValueError('block digest changed')
                except (OSError, ValueError) as error:
                    errors.append(f"{name}: {item['path']} {item['quote']}: {error}; {HINT}")
            if sections.pop(name, []) != [references(claim)]:
                errors.append(f"Human-readable evidence digest drift: {name}; {HINT}")
    for unknown in sections:
        errors.append(f"Evidence references have no claim: {unknown}")
    return errors


# Marketing facts are extracted from repository sources, never from saved output.
def marketing_claims(repo):
    repo = Path(repo)
    specs = json.loads((repo/'website/claims.json').read_text())
    installation = (repo/'docs/installation.md').read_text()
    gradle = (repo/'build.gradle.kts').read_text()
    def match(pattern, text):
        result = re.search(pattern, text, re.M)
        if not result: raise ValueError('Marketing source extractor did not match: '+pattern)
        return result
    first = match(r'sinceBuild = "(\d+)"', gradle)[1]
    last = match(r'untilBuild = "(\d+)\.\*"', gradle)[1]
    def idea(value): return '20'+value[:2]+'.'+value[2:]
    values = {
        'sap_scenarios': match(r'default suite now contains \*\*(\d+) scenarios', (repo/'docs/sap-commerce-live-tests.md').read_text())[1],
        'intellij_builds': idea(first)+' to '+idea(last),
        'agent_java_min': match(r'target \*\*Java (\d+)\+', installation)[1],
        'jdk_tested': match(r'JDK (\d+/\d+) are the baseline test', installation)[1]+'; JDK '+match(r'\*\*JDK (\d+) runtime:\*\*', installation)[1]+' runtime tested locally',
        'version': match(r'^pluginVersion=(.+)$', (repo/'gradle.properties').read_text())[1].strip(),
    }
    if set(specs) != set(values): raise ValueError('Unknown or missing marketing claim')
    for k, value in values.items():
        if specs[k]['value'] != value: raise ValueError('Marketing claim mismatch: '+k)
    return values


def translate_claim(key, value, *, tested, separator):
    """Fail if the source no longer contains the phrase we intend to translate."""
    if key == 'jdk_tested':
        phrase, replacement = 'runtime tested locally', tested
    elif key == 'intellij_builds':
        phrase, replacement = ' to ', separator
    else:
        return value
    if phrase not in value:
        raise ValueError(f'Unexpected {key} format: missing {phrase!r}')
    return value.replace(phrase, replacement)


def expand_claims(text, values, locale="en"):
    def replace(m):
        key = m[1]
        if key not in values:
            raise ValueError('Unknown marketing claim: ' + key)
        value = values[key]
        if locale == 'tr':
            value = translate_claim(key, value, tested='çalışma zamanı yerel olarak test edildi', separator=' ile ')
        return escape(value, quote=True)
    return re.sub(r'\{\{CLAIM:([^}]+)\}\}', replace, text)


def turkish_catalog(repo, values):
    source = (Path(repo) / 'website/i18n/tr.json').read_text()
    return json.loads(expand_claims(source, values, 'tr'))


FAQ_IDS = ('faq-project-files', 'faq-sap-version', 'faq-restart', 'faq-build', 'faq-state')
HOME_FAQ = [
    ('What does it change in my project?',
     'The Reclazz plugin adds the Java agent to tomcat.javaoptions and tomcat.debugjavaoptions in local.properties. If you use an optional config directory, it writes to 95-local.properties there. Keep the machine-specific JAR path out of version control.',
     'Projemde ne değişiyor?',
     'Reclazz eklentisi Java ajanını local.properties dosyasındaki tomcat.javaoptions ve tomcat.debugjavaoptions seçeneklerine ekler. Ek yapılandırma dizini kullanıyorsanız ayarları o dizindeki 95-local.properties dosyasına yazar. Makinenize özel JAR yolunu sürüm kontrolüne eklemeyin.'),
    ('Which SAP Commerce version is it tested on?',
     'The live test suite runs against a clean SAP Commerce 2211 installation.',
     'Hangi SAP Commerce sürümünde test ediliyor?',
     'Canlı test paketi temiz bir SAP Commerce 2211 kurulumunda çalışır.'),
    ('What happens when a change needs a restart?',
     'The Reload Log in IntelliJ says so. When the change belongs to one storefront, it offers to reload only that storefront instead of the whole server.',
     'Bir değişiklik yeniden başlatma gerektirirse ne olur?',
     'IntelliJ’deki Reload Log bunu söyler. Değişiklik tek bir storefront’a aitse, tüm sunucu yerine yalnızca o storefront’u yeniden yüklemeyi önerir.'),
    ('What if my build fails halfway?',
     'When you build in IntelliJ IDEA, class files from a failed or unfinished build are held. They apply together with the next successful build.',
     'Derleme yarıda kalırsa ne olur?',
     'IntelliJ IDEA’da derlediğinizde, başarısız ya da yarım kalan bir derlemenin sınıf dosyaları bekletilir. Bir sonraki başarılı derlemeyle birlikte uygulanır.'),
    ('Will I keep my application state?',
     'Changing a method body alone keeps existing object fields. If Spring recreates a bean as part of the edit, that bean starts with fresh state.',
     'Uygulamamın durumu korunur mu?',
     'Yalnızca bir metot gövdesini değiştirdiğinizde nesnelerin mevcut alanları korunur. Spring değişiklik sırasında bir bean’i yeniden oluşturursa o bean başlangıç durumuna döner.'),
]


def marketing_faq(values):
    from html import unescape
    visible=[]; schema=[]
    for i,(anchor,(q,a,_,_)) in enumerate(zip(FAQ_IDS, HOME_FAQ, strict=True)):
        q=expand_claims(q,values);a=expand_claims(a,values)
        visible.append('<details class="marketing-faq"><summary id="'+anchor+'" data-i18n="faq.q'+str(i)+'">'+q+'</summary><p data-i18n="faq.a'+str(i)+'">'+a+'</p></details>')
        schema.append({'@type':'Question','url':'https://reclazz.com/#'+anchor,'name':unescape(q),'acceptedAnswer':{'@type':'Answer','text':unescape(a)}})
    return ''.join(visible), '<script type="application/ld+json">'+json.dumps({'@context':'https://schema.org','@type':'FAQPage','mainEntity':schema},ensure_ascii=False).replace('<','\\u003c')+'</script>'


# The home page table of SAP Commerce changes. Outcome labels come from docs/reload-support.md, never from this copy.
HOME_GROUPS = [
    ('java', 'Java code', 'Java kodu', '', '', ['method-body', 'added-method', 'sap-value-rebind']),
    ('types', 'Type system', 'Tip sistemi', '', '', ['items', 'sap-schema']),
    ('spring', 'Spring XML', 'Spring XML', '', '', ['xml-property', 'interceptor', 'sap-process']),
    ('web', 'Storefront and OCC', 'Storefront ve OCC', '', '', ['sap-webroot', 'occ', 'webapp-reload']),
    ('backoffice', 'Backoffice', 'Backoffice', '', '', ['backoffice-config', 'sap-localization', 'backoffice-module']),
    ('data', 'Data', 'Veri', 'Off by default, for development systems', 'Varsayılan olarak kapalı, geliştirme sistemleri için', ['impex', 'sap-solr-reindex']),
    ('restart', 'Still a restart', 'Hâlâ yeniden başlatma gerektirenler', '', '', ['superclass', 'extension']),
]
HOME_IDS = [key for group in HOME_GROUPS for key in group[5]]
HOME_ROWS = {
    'method-body': ('Method bodies', 'Build the edited class; the next call runs the new code.',
                    'Metot gövdeleri', 'Düzenlenen sınıfı derleyin; bir sonraki çağrı yeni kodu çalıştırır.'),
    'added-method': ('New methods', 'On a stock JDK 17+. Build the class and the callers that use them together. Reflection on the original class lists a new method only after a restart, unless a supported framework adapter covers that use.',
                     'Yeni metotlar', 'Standart JDK 17+ üzerinde. Sınıfı ve onu kullanan çağıranları birlikte derleyin. Orijinal sınıf üzerinden reflection, desteklenen bir framework adaptörü kapsamıyorsa yeni metodu ancak yeniden başlatmadan sonra listeler.'),
    'sap-value-rebind': ('local.properties edits', 'Changed keys reach the platform Config, and @Value fields on existing singletons get the new value. Code that reads a key only at startup still needs a restart.',
                         'local.properties değişiklikleri', 'Değişen anahtarlar platformun Config’ine ulaşır, mevcut singleton’lardaki @Value alanları yeni değeri alır. Bir anahtarı yalnızca açılışta okuyan kod için yine yeniden başlatma gerekir.'),
    'items': ('Save *-items.xml or *-beans.xml', 'Models and DTOs are regenerated and reloaded.',
              '*-items.xml veya *-beans.xml kaydetme', 'Model ve DTO sınıfları yeniden üretilip yüklenir.'),
    'sap-schema': ('New database columns', 'Runs the schema-only Update Running System; adds columns, never drops them.',
                   'Yeni veritabanı sütunları', 'Yalnızca şema için Update Running System çalıştırır; sütun ekler, asla silmez.'),
    'xml-property': ('Bean property edits', 'Including services whose only start-up step is the one inherited from AbstractService. Unsupported values are reported as a restart.',
                     'Bean property değişiklikleri', 'Tek başlangıç adımı AbstractService’ten miras alınan servisler dahil. Desteklenmeyen değerler yeniden başlatma olarak bildirilir.'),
    'interceptor': ('Interceptor mappings', 'The interceptor registries of each owner are updated.',
                    'Interceptor eşlemeleri', 'Her sahibin interceptor kayıtları güncellenir.'),
    'sap-process': ('Business process XML', 'Newly started processes use the edited definition; running ones keep theirs.',
                    'İş süreci XML’i', 'Yeni başlayan süreçler düzenlenen tanımı kullanır; çalışanlar kendi tanımında kalır.'),
    'sap-webroot': ('JSP, tags, includes and static files', 'The next request uses the saved file.',
                    'JSP, tag, include ve statik dosyalar', 'Bir sonraki istek kaydedilen dosyayı kullanır.'),
    'occ': ('OCC field sets, mappings and populators', 'Each through its own path; check the actual OCC response.',
            'OCC field set, eşleme ve populator’lar', 'Her biri kendi yoluyla yenilenir; gerçek OCC yanıtını kontrol edin.'),
    'webapp-reload': ('web.xml and other storefront start-up changes', 'Reloads only that storefront when you ask, in a few seconds. Its sessions end.',
                      'web.xml ve storefront açılışında okunan diğer değişiklikler', 'İstediğinizde yalnızca o storefront’u birkaç saniyede yeniden yükler. Oturumları kapanır.'),
    'backoffice-config': ('*-backoffice-config.xml', 'Runs the same reset as pressing F4; configuration changed in the UI is reset too.',
                          '*-backoffice-config.xml', 'F4’e basmakla aynı sıfırlamayı çalıştırır; arayüzde yapılan yapılandırma değişiklikleri de sıfırlanır.'),
    'sap-localization': ('Labels and type localization', 'The caches that serve them are refreshed.',
                         'Etiketler ve tip yerelleştirmesi', 'Bunları sunan önbellekler yenilenir.'),
    'backoffice-module': ('Java Backoffice modules', 'New views pick up the change; views already open keep theirs.',
                          'Java Backoffice modülleri', 'Yeni açılan görünümler değişikliği alır; açık olanlar eskisiyle kalır.'),
    'impex': ('Import ImpEx on save', 'Writes to live development data. REMOVE lines need a second switch.',
              'Kaydedince ImpEx içe aktarma', 'Canlı geliştirme verisine yazar. REMOVE satırları için ikinci bir ayar gerekir.'),
    'sap-solr-reindex': ('Update Solr documents after a provider reloads', 'Local standalone Solr, up to 10,000 documents.',
                         'Provider yenilenince Solr belgelerini güncelleme', 'Yerel, bağımsız Solr; en fazla 10.000 belge.'),
    'superclass': ('Changed superclass', 'Reclazz names the file. For a class of one storefront, reloading only that storefront can replace the server restart.',
                   'Değişen üst sınıf', 'Reclazz dosyayı söyler. Tek bir storefront’a ait bir sınıf için yalnızca o storefront’u yeniden yüklemek sunucu yeniden başlatmasının yerini tutabilir.'),
    'extension': ('New extension', 'The extension list is fixed at startup.',
                  'Yeni extension', 'Extension listesi açılışta sabitlenir.'),
}
HOME_STATUS_TR = {'works': 'Yenilenir', 'opt-in': 'Ayar gerekir', 'conditional': 'Koşullu', 'restart': 'Yeniden başlatma gerekir',
                  'unverified': 'Doğrulanmadı', 'note': 'Not', 'not-reloaded': 'Uygulanmaz'}
# Spring Boot DevTools is not used with SAP Commerce, so the home summary leaves it out; /compare/ keeps it.
HOME_COMPARE_SKIP = ('devtools',)


def home_turkish_rows():
    """Turkish strings for the generated home table, keyed like its data-i18n attributes."""
    result = {}
    for gid, _, tr, _, note_tr, _ in HOME_GROUPS:
        result['matrix.' + gid] = tr
        if note_tr: result['matrix.' + gid + '.note'] = note_tr
    for key, (_, _, title, body) in HOME_ROWS.items():
        result['row.' + key + '.title'] = title
        result['row.' + key + '.body'] = body
    return result


def marketing_cards(records, renderer):
    by_id = {row['id']: row for row in records}
    out = []
    for gid, title, _, note, _, keys in HOME_GROUPS:
        small = f'<small data-i18n="matrix.{gid}.note">{escape(note)}</small>' if note else ''
        out.append(f'<div class="group"><h3><span data-i18n="matrix.{gid}">{escape(title)}</span>{small}</h3><ul class="rows">')
        for key in keys:
            status = by_id[key]['status']
            row_title, body, _, _ = HOME_ROWS[key]
            out.append(f'<li class="row" data-support-id="{key}" data-support-status="{status}"><div>'
                       f'<b data-i18n="row.{key}.title">{escape(row_title)}</b>'
                       f'<span data-i18n="row.{key}.body">{escape(body)}</span></div>'
                       f'<a class="tag tag-{status}" href="/docs/support-matrix/#{key}" data-i18n="status.{status}">{TABLE_LABELS[status]}</a></li>')
        out.append('</ul></div>')
    return ''.join(out)


def compare_source_key(source):
    if 'key' in source: return source['key']
    if 'record' in source: return 'record:'+source['record']
    if 'doc' in source: return 'doc:'+source['doc']
    return ''


def comparison_table(repo, renderer, values, summary=False):
    model=json.loads((Path(repo)/'website/compare.json').read_text()); products=model['products']
    rows=[x for x in model['rows'] if not summary or x['id'] in model['home']]
    if summary: products={k:v for k,v in products.items() if k not in HOME_COMPARE_SKIP}
    def translated(key,text):
        return (' data-i18n="'+key+'"' if summary else '')+'>'+escape(text)
    out='<div class="cmp-wrap" tabindex="0" role="region" aria-label="Hot reload comparison"><table class="cmp"><caption'+translated('cmp.caption','Compare the development workflow')+'</caption><thead><tr><th scope="col"'+translated('cmp.capability','Capability')+'</th>'
    out+=''.join('<th scope="col">'+escape(p)+'</th>' for p in products.values())+'</tr></thead><tbody>'
    for row in rows:
        out+='<tr data-compare-row="'+row['id']+'"><th scope="row"'+translated('cmp.'+row['id']+'.label',row['label'])+'</th>'
        for product,c in row['cells'].items():
            if product not in products: continue
            source=c['source'];href=''
            if 'key' in source: href=next(s['url'] for s in model['sources'].values() if s['key']==source['key'])
            elif 'record' in source: href='/docs/support-matrix/#'+source['record']
            elif 'doc' in source: href='/license/' if source['doc']=='README.md#license-and-support' else renderer.resolve_link('README.md',source['doc'])
            elif 'measured' in source:
                raise ValueError('Measured comparison sources are not allowed')
            key='cmp.'+row['id']+'.'+product
            text=expand_claims(c['text'],values)
            out+='<td data-product="'+product+'" data-verdict="'+c['verdict']+'"><span'+translated(key,text)+'</span>'
            if href: out+=' <a class="comparison-source" href="'+escape(href,quote=True)+'"'+translated('cmp.source','Source')+'</a>'
            out+='</td>'
        out+='</tr>'
    return out+'</tbody></table></div>'
