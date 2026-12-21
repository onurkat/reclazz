"""Build independent language routes from the approved page bodies and translations."""
from html import escape, unescape
from html.parser import HTMLParser
import json
import re
from urllib.parse import urlsplit

from website.content import expand_claims, translate_claim
from website.languages import (ORIGIN, PAIRS, LANGUAGES, HOMES, STARTS, HUBS, PRODUCTS, GUIDES,
                               language_of, alternate_links)

ARTICLE_INFO = {
    'author': {'@type': 'Organization', 'name': 'Reclazz'},
    'publisher': {'@type': 'Organization', 'name': 'Reclazz'},
    'image': ORIGIN + '/reclazz-preview.jpg',
}
SETUP_ALT = {
    'agent': 'Install Reclazz adds -javaagent to tomcat.javaoptions and tomcat.debugjavaoptions in local.properties.',
    'antAlt': 'Run ant server regenerates the startup configuration before you restart SAP Commerce.',
    'assistantAlt': 'Optional MCP connections for Claude Code, Cursor, VS Code and Codex.',
    'settingsAlt': 'Reclazz project settings for SAP Commerce, Spring, JPA and tests.',
}
TURKISH_HEADS = {
    '/tr/': ('Reclazz: SAP Commerce ve Spring için Ücretsiz Hot Reload',
             "Reclazz ile Java, Spring ve SAP Commerce (Hybris) projelerinde desteklenen değişiklikleri çalışan uygulamaya yükleyin. IntelliJ IDEA eklentisini deneyin."),
    '/tr/baslangic/': ("Reclazz IntelliJ IDEA eklentisi nasıl kurulur?",
             'IntelliJ IDEA için ücretsiz Reclazz eklentisini kurun. Java veya SAP Commerce projenizde ilk kod değişikliğini çalışan sunucuda doğrulayın.'),
}
# Shared controls carry accessible labels as well as visible copy.
CONTROLS = {
    'Reclazz summary for language models': 'Dil modelleri için Reclazz özeti',
    'Close search': 'Aramayı kapat', 'Demo video, click to play': 'Demo videosu, oynatmak için tıklayın',
    'Play video': 'Videoyu oynat', 'Pause video': 'Videoyu duraklat',
    'Setup steps': 'Kurulum adımları', 'Reload examples': 'Hot reload örnekleri',
    SETUP_ALT['agent']: 'Sihirbazın Install Reclazz adımı, local.properties içindeki tomcat.javaoptions ve tomcat.debugjavaoptions satırlarına -javaagent ekler.',
    SETUP_ALT['antAlt']: 'Sihirbazın Run ant server adımı, SAP Commerce yeniden başlatılmadan önce başlangıç yapılandırmasını oluşturur.',
    SETUP_ALT['assistantAlt']: 'Sihirbazda Claude Code, Cursor, VS Code ve Codex için isteğe bağlı MCP bağlantıları.',
    SETUP_ALT['settingsAlt']: 'SAP Commerce, Spring, JPA ve testler için Reclazz proje ayarları.',
    'Hot reload comparison': 'Hot reload karşılaştırması', 'Legal links': 'Yasal bilgiler',
    'Main navigation': 'Ana menü', 'Mobile main navigation': 'Mobil ana menü',
    'Product links': 'Ürün bağlantıları', 'Project links': 'Proje bağlantıları',
    'Reclazz home': 'Reclazz ana sayfası', 'Site navigation': 'Site menüsü', 'Switch color theme': 'Renk temasını değiştir',
    'What would you like to reload?': 'Neyi yeniden yüklemek istiyorsunuz?',
    'Search documentation': 'Belgelerde ara',
    'Search guides, changes and limits. Your query stays in this browser.': 'Kılavuzlarda, değişikliklerde ve sınırlarda arayın. Sorgunuz bu tarayıcıda kalır.',
    '↑ ↓ to select · Enter to open · Esc to close': '↑ ↓ ile seç · Enter ile aç · Esc ile kapat',
}


def inline_translation(value):
    """Catalog markup is limited to b, code and links with a single quoted href."""
    stack = []
    parts = re.split(r'(<[^<>]*>)', value)
    for i, part in enumerate(parts):
        if i % 2 == 0:
            if re.search(r'<(?!\s)', part):
                raise ValueError('unfinished tag')
            parts[i] = escape(unescape(part), quote=False)
        elif part in ('<b>', '<code>'):
            stack.append(part[1:-1])
        elif stack and part == f'</{stack[-1]}>':
            stack.pop()
        else:
            link = re.fullmatch(r'<a href="([^"]+)">', part)
            if not link or 'a' in stack:
                raise ValueError('unsupported tag')
            href = unescape(link[1])
            url = urlsplit(href)
            if (re.search(r'[\s\\\x00-\x1f\x7f]', href) or href.startswith('//')
                    or (url.scheme and (url.scheme != 'https' or not url.hostname))):
                raise ValueError('expected a relative or HTTPS link')
            parts[i] = f'<a href="{escape(href)}">'
            stack.append('a')
    if stack:
        raise ValueError('unclosed tag')
    return ''.join(parts)


def localized_claims(values, tested):
    claims = {key: translate_claim(key, value, tested=tested, separator='-')
              for key, value in values.items()}
    claims['jdk_tested'] = claims['jdk_tested'].replace('; ', '. ')
    return claims


class TranslationSpans(HTMLParser):
    """Collect keyed element interiors while preserving original SVG, scripts and formatting."""
    def __init__(self, text, catalog, route):
        super().__init__(convert_charrefs=False)
        self.lines = [0]
        self.lines.extend(m.end() for m in re.finditer('\n', text))
        self.catalog, self.route, self.text = catalog, route, text
        self.pending = []
        self.edits = []
        self.feed(text)
        self.close()

    def character_offset(self):
        line, column = self.getpos()
        return self.lines[line - 1] + column

    def handle_starttag(self, tag, attrs):
        key = dict(attrs).get('data-i18n')
        if key:
            if not self.catalog.get(key):
                raise ValueError(f'{self.route}: missing translation {key}')
            self.pending.append((tag, key, self.character_offset() + len(self.get_starttag_text())))
        elif self.pending and tag == self.pending[-1][0]:
            self.pending.append((tag, None, 0))

    def handle_endtag(self, tag):
        if self.pending and self.pending[-1][0] == tag:
            _, key, start = self.pending.pop()
            if key:
                end = self.character_offset()
                original = self.text[start:end]
                icons = re.findall(r'<svg\b[^>]*class="icon [^"]*"[^>]*>.*?</svg>', original, re.S)
                try:
                    value = inline_translation(self.catalog[key])
                except ValueError as error:
                    raise ValueError(f'{self.route}: invalid translation {key}: {error}') from error
                self.edits.append((start, end, value + ''.join(icons)))


def translate(text, catalog, route, controls=CONTROLS):
    spans = TranslationSpans(text, catalog, route)
    for start, end, content in sorted(spans.edits, reverse=True):
        text = text[:start] + content + text[end:]
    for en, tr in controls.items():
        for attr in ('aria-label', 'placeholder', 'title', 'alt', 'data-alt'):
            text = text.replace(f' {attr}="{en}"', f' {attr}="{escape(tr)}"')
        text = text.replace('>' + en + '<', '>' + escape(tr, quote=False) + '<')
    return text


def breadcrumb(route, title, lang, guides_label):
    links = [('Reclazz', HOMES[lang])]
    if lang in HUBS and route.startswith(HUBS[lang]) and route != HUBS[lang]:
        links.append((guides_label, HUBS[lang]))
    links.append((title, route))
    return {'@context':'https://schema.org', '@type':'BreadcrumbList', 'itemListElement':[
        {'@type':'ListItem','position':i,'name':label,'item':ORIGIN+url}
        for i,(label,url) in enumerate(links,1)]}


def schema_tag(obj):
    return '<script type="application/ld+json">' + json.dumps(obj, ensure_ascii=False).replace('<',r'\u003c') + '</script>'


def page_metadata(text, route, indexable, guides_label='Guides', modified=None, image_alt=None, *, published=None):
    """Use the final translated title and description for search and sharing."""
    head = text.split('</head>', 1)[0]
    title = unescape(re.search(r'<title>(.*?)</title>', head, re.S)[1])
    lang = language_of(route)
    guide = lang in HUBS and route.startswith(HUBS[lang]) and route != HUBS[lang]
    docs = route.startswith('/docs/')
    tags = [alternate_links(route)]
    if route in HOMES.values():
        tags.append(schema_tag({'@context':'https://schema.org', '@type':'Organization',
                                'name':'Reclazz', 'url':ORIGIN + '/', 'logo':ORIGIN + '/apple-touch-icon.png',
                                'sameAs':['https://github.com/onurkat/reclazz']}))
    elif not docs:
        tags.append(schema_tag(breadcrumb(route, title, lang, guides_label)))
    if indexable:
        description = unescape(re.search(r'<meta name="description" content="([^"]+)"', head)[1])
        if guide:
            article = {**ARTICLE_INFO, '@context':'https://schema.org', '@type':'TechArticle', 'headline':title,
                       'description':description, 'inLanguage':lang, 'url':ORIGIN + route}
            if published:
                article['datePublished'] = published
            if modified:
                article['dateModified'] = modified
            tags.append(schema_tag(article))
        image = ORIGIN + '/reclazz-preview.jpg'
        alt = ('Reclazz, Java, Spring ve SAP Commerce için hot reload' if lang == 'tr'
               else 'Reclazz, hot reload for Java, Spring and SAP Commerce')
        if lang not in ('en','tr'):
            if not image_alt:
                raise ValueError(f'{route}: missing localized image description')
            alt = image_alt
        shared = {'title': title, 'description': description, 'image': image, 'image:alt': alt}
        og = {'type': 'article' if docs or guide or route == PAIRS['/docs/sap-commerce/'] else 'website',
              'site_name': 'Reclazz', 'url': ORIGIN + route, 'locale': LANGUAGES[lang][1],
              **shared, 'image:width': '1200', 'image:height': '630'}
        twitter = {'card': 'summary_large_image', **shared}
        tags.extend(f'<meta property="og:{key}" content="{escape(value)}">' for key, value in og.items())
        tags.extend(f'<meta name="twitter:{key}" content="{escape(value)}">' for key, value in twitter.items())
    return text.replace('</head>', '\n'.join(tags) + '\n</head>', 1)


def translated_page(text, catalog, en, route, controls=CONTROLS):
    lang = language_of(route)
    if lang == 'tr':
        title, description = TURKISH_HEADS[route]
    elif en == '/':
        title, description = catalog['meta.title'], catalog['meta.description']
    elif en == STARTS['en']:
        title, description = catalog['meta.startTitle'], catalog['meta.startDescription']
    else:
        topic = next(key for key, paths in PRODUCTS.items() if paths['en'] == en)
        title, description = catalog[topic+'.title'], catalog[topic+'.description']
    text = translate(text, catalog, route, controls).replace('<html lang="en"', f'<html lang="{lang}"', 1)
    text = re.sub(r'<title>.*?</title>', lambda _: '<title>'+escape(title,quote=False)+'</title>', text, count=1)
    text = re.sub(r'(<meta name="description" content=")[^"]*', lambda m: m[1]+escape(description), text, count=1)
    text = text.replace('rel="canonical" href="'+ORIGIN+en+'"','rel="canonical" href="'+ORIGIN+route+'"')
    text = local_links(text, lang)
    def schema(match):
        obj = json.loads(match[1])
        if obj.get('@type') != 'WebSite':
            obj['inLanguage'] = lang
        if obj.get('@type') == 'FAQPage':
            for i,qa in enumerate(obj['mainEntity']):
                qa['url'] = qa['url'].replace(ORIGIN + en + '#', ORIGIN + route + '#', 1)
                qa['name'] = unescape(catalog[f'faq.q{i}'])
                qa['acceptedAnswer']['text'] = unescape(catalog[f'faq.a{i}'])
        if obj.get('@type') == 'SoftwareApplication':
            obj['url'] = ORIGIN + route
            obj['description'] = description
            obj['softwareRequirements'] = unescape(catalog['meta.softwareRequirements'])
        return schema_tag(obj)
    if lang == 'tr':
        text = turkish_video_assets(text)
    return re.sub(r'<script type="application/ld\+json">(.*?)</script>',schema,text,flags=re.S)


def turkish_video_assets(text):
    for asset in ('live-reload.webm', 'live-reload-poster.webp', 'live-reload-phone.webp',
                  'backoffice-config.webm', 'backoffice-config-poster.webp', 'storefront-reload.webm', 'storefront-reload-poster.webp',
                  'items-xml.webm', 'items-xml-poster.webp'):
        name, extension = asset.rsplit('.', 1)
        text = text.replace('/assets/setup/'+asset, '/assets/setup/'+name+'-tr.'+extension)
    return text


def demo_markup(home, lang):
    match = re.search(r'<figure class="session-film"[^>]*>.*?</figure>',home,re.S)
    if not match:
        raise ValueError('Missing home demo')
    # The localized movie already has captions in its frames.
    figure = match[0]
    if lang == 'tr':
        figure = turkish_video_assets(figure)
    return figure


def add_pages(output, sources, repo, renderer, values, controls, tr_catalog):
    def key(route):
        return route.lstrip('/') + 'index.html'

    def string(name):
        raw = output[name]
        return raw.decode() if isinstance(raw,bytes) else raw

    image_alts = {}
    catalog = dict(tr_catalog)
    start_catalog = {**catalog, **json.loads((repo/'website/i18n/start-tr.json').read_text())}
    catalog['meta.softwareRequirements'] = expand_claims(
        'JDK {{CLAIM:agent_java_min}}+. IntelliJ IDEA {{CLAIM:intellij_builds}} için isteğe bağlı eklenti.', values, 'tr')
    model = json.loads((repo/'website/compare.json').read_text())
    products = {row['id']:row['cells'] for row in model['rows']}
    urls = {entry['key']:entry['url'] for entry in model['sources'].values()}
    home = string('index.html')

    for en,tr in PAIRS.items():
        if en == '/docs/sap-commerce/':
            # Both authored guides link to the other language in the article itself.
            output[key(tr)] = translate(string(key(tr)), catalog, tr)
            continue
        for route,lang in ((en,'en'),(tr,'tr')):
            name = key(route)
            if route in TURKISH_HEADS:
                used = start_catalog if en == '/get-started/' else catalog
                text = translated_page(string(key(en)), used, en, tr)
                sources[route] = {'website/i18n/start-tr.json' if en == '/get-started/' else 'website/i18n/tr.json'}
            else:
                text = string(name)
                if '{{LANDING_DEMO}}' in text:
                    text = text.replace('{{LANDING_DEMO}}', demo_markup(home,lang))
                if '{{LANDING_SOURCE:' in text:
                    def source_link(match):
                        record = products[match[1]][match[2]]['source']
                        if 'key' in record: href = urls[record['key']]
                        elif 'record' in record: href = '/docs/support-matrix/#' + record['record']
                        elif 'doc' in record:
                            href = '/license/' if record['doc'] == 'README.md#license-and-support' else renderer.resolve_link('README.md',record['doc'])
                        elif not record: return ''
                        else: raise ValueError('Unknown comparison source: '+match[0])
                        label = 'Kaynak' if lang == 'tr' else 'Source'
                        return '<a class="comparison-source" href="' + escape(href,quote=True) + '">' + label + '</a>'
                    text = re.sub(r'\{\{LANDING_SOURCE:([\w-]+):(reclazz|jrebel)\}\}',source_link,text)
                    sources[route].add('website/compare.json')
                if lang == 'tr':
                    text = translate(text,catalog,route)
                    text = local_links(text, lang)
            output[key(route)] = text

    for lang, ui in controls.items():
        path = f'website/i18n/{lang}.json'
        entries = json.loads((repo/path).read_text())
        required = set(start_catalog) | {'meta.title', 'meta.description', 'meta.startTitle',
                                         'meta.startDescription', 'meta.imageAlt', 'meta.softwareRequirements'}
        if set(entries) != required or not all(entries.values()):
            raise ValueError(f'{path}: incomplete translation {set(entries) ^ required}')
        claims = localized_claims(values, ui['tested'])
        entries = {k:expand_claims(v, claims) for k,v in entries.items()}
        image_alts[lang] = entries['meta.imageAlt']
        product_path = f'website/i18n/product/{lang}.json'
        entries.update(json.loads((repo/product_path).read_text()))
        for group in (HOMES, STARTS, *PRODUCTS.values()):
            en, route = group['en'], group[lang]
            text = translated_page(string(key(en)), entries, en, route, control_labels(entries, ui))
            output[key(route)] = text
            # An untranslated template or common menu change cannot date a translation.
            sources[route] = {product_path if group in PRODUCTS.values() else path}
    return image_alts


def local_links(text, lang):
    links = dict(PAIRS) if lang == 'tr' else {'/': HOMES[lang], '/get-started/': STARTS[lang],
                                         '/docs/sap-commerce/': STARTS[lang] + '#sap-commerce'}
    for fragment in ('#java', '#sap-commerce'):
        links[STARTS['en'] + fragment] = STARTS[lang] + fragment
    if lang != 'tr':
        links.update({paths['en']: paths[lang] for paths in PRODUCTS.values()})
        text = text.replace('href="/#example-', f'href="{HOMES[lang]}#example-')
    if lang in HUBS:
        links.update({paths['en']: paths[lang] for paths in GUIDES.values()})
    for source, target in links.items():
        text = text.replace(f'href="{source}"', f'href="{target}"')
    return text.replace('data-sap-setup lang="en"', f'data-sap-setup lang="{lang}"')


def control_labels(entries, ui):
    return {
        'Source': entries['cmp.source'],
        'Reclazz and JRebel comparison': entries.get('jrebel.region', ui['compare']),
        'Play video': ui['play'], 'Pause video': ui['pause'],
        'Reload examples': ui['examples'], 'Setup steps': entries['install.title'],
        **{label: ui[key] for key, label in SETUP_ALT.items()},
        'Hot reload comparison': ui['compare'], 'Reclazz summary for language models': ui['summary'],
        'Main navigation': ui['main'], 'Mobile main navigation': ui['main'], 'Site navigation': ui['menu'],
        'Product links': entries['site.product'], 'Project links': entries['site.project'],
        'Legal links': entries['site.legal'], 'Reclazz home': entries['start.back'] + ' · Reclazz',
        'Search documentation': ui['search'], 'Close search': ui['close'],
        'What would you like to reload?': 'items.xml, Maven, @Value',
        'Search guides, changes and limits. Your query stays in this browser.': ui['suggest'],
        '↑ ↓ to select · Enter to open · Esc to close': ui['hint'],
        'Switch color theme': ui['dark']
    }
