"""The route map is shared by the language menu, search metadata and the build."""
from html import escape

ORIGIN = 'https://reclazz.com'
# Language code, native name and social sharing locale.
LANGUAGES = {
    'en': ('English', 'en_US'),
    'es': ('Español', 'es_ES'),
    'fr': ('Français', 'fr_FR'),
    'de': ('Deutsch', 'de_DE'),
    'tr': ('Türkçe', 'tr_TR'),
    'ru': ('Русский', 'ru_RU'),
    'uk': ('Українська', 'uk_UA'),
    'pt': ('Português', 'pt_PT'),
    'nl': ('Nederlands', 'nl_NL'),
    'sv': ('Svenska', 'sv_SE'),
}
PAIRS = {
    '/': '/tr/',
    '/privacy/': '/tr/guven/',
    '/get-started/': '/tr/baslangic/',
    '/jrebel-alternative/': '/tr/jrebel-alternatifi/',
    '/hybris-hot-reload/': '/tr/hybris-hot-reload/',
    '/docs/sap-commerce/': '/tr/sap-commerce-kurulum/',
}
TOPICS = {
    'java': 'java-hot-reload',
    'properties': 'spring-boot-application-properties',
    'scheduled': 'spring-scheduled',
    'items': 'sap-commerce-items-xml',
    'occ': 'sap-commerce-occ-fields',
    'backoffice': 'backoffice-f4',
    'storefront': 'storefront-web-xml',
}
HOMES = {lang: '/' if lang == 'en' else f'/{lang}/' for lang in LANGUAGES}
STARTS = {lang: base + ('baslangic/' if lang == 'tr' else 'get-started/') for lang, base in HOMES.items()}
HUBS = {'en': '/guides/', 'tr': '/tr/rehberler/'}
GUIDES = {topic: {lang: hub + slug + '/' for lang, hub in HUBS.items()} for topic, slug in TOPICS.items()}
PRODUCTS = {
    name: {lang: PAIRS['/' + slug + '/'] if lang == 'tr' else home + slug + '/'
           for lang, home in HOMES.items()}
    for name, slug in [('hybris','hybris-hot-reload'), ('jrebel','jrebel-alternative')]
}
GROUPS = [HOMES, STARTS, HUBS, *PRODUCTS.values(), *GUIDES.values()]
GROUPS.extend({'en': en, 'tr': tr} for en, tr in PAIRS.items() if en in ('/privacy/', '/docs/sap-commerce/'))
PARTNERS = {path: group for group in GROUPS for path in group.values()}


def language_of(route):
    code = route.split('/')[1]
    return code if code in LANGUAGES else 'en'


def alternate_links(route):
    variants = PARTNERS.get(route)
    if not variants:
        return ''
    targets = {**variants, 'x-default': variants['en']}
    return ''.join(f'<link rel="alternate" hreflang="{lang}" href="{ORIGIN}{path}">\n'
                   for lang, path in targets.items())


def language_menu(route, label, home_label):
    lang = language_of(route)
    variants = PARTNERS.get(route, {})
    sap_setup = variants.get('en') == '/docs/sap-commerce/'
    items = []
    for code, (name, _) in LANGUAGES.items():
        current = code == lang
        path = variants.get(code)
        if current:
            path = route if route != '/404.html' else HOMES[lang]
        elif not path and sap_setup:
            path = STARTS[code] + '#sap-commerce'
        attrs = ' aria-current="true"' if current else ''
        # The two separately authored SAP guides have different section IDs.
        if code in variants and not sap_setup:
            attrs += ' data-shared-sections'
        suffix = '<span aria-hidden="true">✓</span>' if current else ''
        if not path:
            path = HOMES[code]
            suffix = f'<small lang="{lang}">{escape(home_label)}</small>'
        items.append(f'<a class="site-language" href="{path}" lang="{code}" hreflang="{code}"{attrs}>'
                     f'{name}{suffix}</a>')
    return (f'<details class="language-picker"><summary aria-label="{escape(label)} · {LANGUAGES[lang][0]}">'
            f'{lang.upper()}</summary>'
            f'<nav aria-label="{escape(label)}">' + ''.join(items) + '</nav></details>')
