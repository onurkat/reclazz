"""Practical guides use recorded examples or the inputs and controls of a repository test."""
from html import escape
import json

from website import layout
from website.languages import ORIGIN, TOPICS, HOMES, HUBS, GUIDES, STARTS, language_of, language_menu
from website.localized import translate, local_links

# A small development-only service, adapted from ExistingScheduledMetadataReloadTest.
JOBS = """package com.example.demo;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class Jobs {
    public final AtomicInteger calls = new AtomicInteger();
    public static volatile int lastVersion;

    @Scheduled(fixedDelay = 25)
    public void tick() {
        calls.incrementAndGet();
        lastVersion = 1;
    }
}"""

# Video anchor (when available), index label, support record and example values.
EXAMPLES = {
    'java': ('java', 'Java', 'method-body', (
        ('Gradle · Spring Boot', './gradlew classes'), ('Maven', 'mvn compile'), ('SAP Commerce', 'ant build'))),
    'properties': (None, 'Spring Boot', 'boot-properties', (
        ('application.properties', 'svc.url=new\nsvc.timeout=abc'),)),
    'scheduled': (None, '@Scheduled', 'scheduled', (
        ('Jobs.java', JOBS),)),
    'occ': (None, 'OCC', 'occ', (
        ('levelMapping', '<entry key="BASIC" value="code,label"/>'),)),
    'items': ('items', 'items.xml', 'sap-schema', (('Product', 'careInstructions'), ('Reclazz', 'autoUpdateRunningSystem=true'))),
    'backoffice': ('bo', 'Backoffice', 'backoffice-config', (
        ('*-backoffice-config.xml', 'manufacturerName'), ('Reclazz', 'backofficeConfigReset=false'))),
    'storefront': ('sf', 'web.xml', 'webapp-reload', (
        ('WEB-INF/web.xml', 'shop.storeNotice'), ('SAP Commerce 2211', '/yacceleratorstorefront'))),
}


# Paths are relative to the revision supplied by the site build.
TESTS = {
    'java': 'integration-test/src/main/kotlin/com/onurkat/reclazz/inttest/tests/MethodBodyChangeTest.kt',
    'items': 'integration-test/src/main/kotlin/com/onurkat/reclazz/inttest/tests/ItemsSchemaLiveTest.kt',
    'backoffice': 'scripts/test-sap-backoffice-live.py',
    'storefront': 'agent/src/test/java/com/onurkat/reclazz/platform/WebappContextsTest.java',
    'properties': 'agent/src/test/java/com/onurkat/reclazz/e2e/PropertyChangeIsAllOrNothingTest.java',
    'scheduled': 'agent/src/test/java/com/onurkat/reclazz/e2e/ExistingScheduledMetadataReloadTest.java',
    'occ': 'integration-test/src/main/kotlin/com/onurkat/reclazz/inttest/tests/OccFieldSetLiveTest.kt',
}
OBSERVATIONS = {
    'properties': [('old / 10', 'old / 10'), ('new / abc', 'old / 10'), ('new / 20', 'new / 20')],
    'scheduled': [('1', '1'), ('2', '1'), ('3', '1'), ('4', '1')],
    'occ': [('code', 'code, label'), ('code, label', 'code, label'), ('code', 'code, label')],
}
RELATED = {
    'java': ('properties', 'scheduled'),
    'properties': ('java', 'scheduled'),
    'scheduled': ('java', 'properties'),
    'items': ('occ', 'backoffice'),
    'occ': ('items', 'storefront'),
    'backoffice': ('items', 'occ'),
    'storefront': ('occ', 'items'),
}


def observations(topic, entry):
    rows = OBSERVATIONS[topic]
    if topic == 'scheduled':
        stages = [f'{delay} {entry["unit"]}' for delay in (25, 40, 60, 25)]
    else:
        stages = entry['stages']
    if len(entry['columns']) != 3 or len(stages) != len(rows):
        raise ValueError(f'Incomplete observation table for {topic}')
    headings = ''.join(f'<th scope="col">{escape(label)}</th>' for label in entry['columns'])
    body = ''.join(f'<tr><th scope="row">{escape(stage)}</th>'
                   f'<td>{escape(first)}</td><td>{escape(second)}</td></tr>'
                   for stage, (first, second) in zip(stages, rows))
    return (f'<table class="guide-results"><caption>{escape(entry["caption"])}</caption>'
            f'<thead><tr>{headings}</tr></thead><tbody>{body}</tbody></table>')


def guide_index(lang, copy):
    rows = []
    for topic in TOPICS:
        label = EXAMPLES[topic][1]
        entry = copy[topic]
        rows.append(f'<a class="guide-row" href="{GUIDES[topic][lang]}"><span>{label}</span>'
                    f'<div><h2>{escape(entry["title"])}</h2><p>{escape(entry["lead"])}</p></div>'
                    '<span aria-hidden="true">→</span></a>')
    return '<div class="guide-list">' + ''.join(rows) + '</div>'


def article(lang, copy, topic, labels, source_base):
    entry = copy[topic]
    key, _, scope, examples = EXAMPLES[topic]
    steps = ''.join('<li>'+escape(step)+'</li>' for step in entry['steps'])
    if topic in OBSERVATIONS:
        condition = entry['reference']
        result = observations(topic, entry)
        (filename, code), = examples
        snippet = (f'<figure class="guide-code"><figcaption>{escape(filename)}</figcaption>'
                   f'<pre><code>{escape(code)}</code></pre></figure>')
    else:
        condition = labels['features.title' if topic == 'java' else f'clip.{key}.link']
        result = ''
        snippet = '<dl>' + ''.join(f'<dt>{escape(title)}</dt><dd><code>{escape(value)}</code></dd>'
                                   for title, value in examples) + '</dl>'
    related = ''.join(f'<a href="{GUIDES[other][lang]}">{escape(copy[other]["title"])}</a>'
                      for other in RELATED[topic])
    demo = (f'<a class="watch-demo" href="{HOMES[lang]}#example-{key}">'
            f'{escape(copy["watch"])}</a>') if key else ''
    show_with_steps = topic == 'java' or topic in OBSERVATIONS
    return f'''<div class="guide-body">
<div class="guide-prose">
<section id="steps"><h2>{escape(copy["steps"])}</h2><ol>{steps}</ol>{snippet if show_with_steps else ""}</section>
<section id="verify"><h2>{escape(copy["verify"])}</h2><p>{escape(entry["verify"])}</p>
{result}<p class="guide-observation">{escape(entry["observation"])}
<a class="watch-demo" href="{escape(source_base + TESTS[topic])}">{escape(copy["test"])} ↗</a></p>{demo}</section>
<section id="limits"><h2>{escape(copy["limits"])}</h2><p>{escape(entry["limits"])}</p>{"" if show_with_steps else snippet}</section>
</div>
<aside><h2>{escape(copy["technical"])}</h2>
<a href="{STARTS[lang]}">{escape(labels["hero.start"])}</a>
<a href="/docs/support-matrix/#{scope}">{escape(condition)} <small>EN</small></a>
<h2>{escape(copy["more"])}</h2>{related}</aside></div>'''


def add_guides(output, sources, repo, manifest, index, tr, source_base):
    directory = repo / 'website/i18n'
    names = {}
    for lang in HUBS:
        path = directory / 'guides' / (lang + '.json')
        copy = json.loads(path.read_text())
        names[lang] = copy['nav']
        shell = layout.header('home', True) + '<!--guide-body-->' + layout.footer(
            manifest['reviewed'][:4], True, manifest['source_version']) + layout.utilities()
        if lang == 'en':
            labels = {'hero.start': 'How to set it up', 'features.title': 'What reloads on SAP Commerce',
                      'clip.sf.link': 'When a storefront can reload on its own',
                      'clip.bo.link': 'What the F4 reset changes', 'clip.items.link': 'How to update the schema in development'}
        else:
            labels = tr
            shell = local_links(translate(shell, labels, HUBS[lang]), lang)
        for topic in (None, *TOPICS):
            route = GUIDES[topic][lang] if topic else HUBS[lang]
            title = copy[topic]['title'] if topic else copy['headline']
            lead = copy[topic]['lead'] if topic else copy['intro']
            if topic:
                if len(copy[topic]['steps']) != 3:
                    raise ValueError(f'{route}: expected three guide steps')
                crumb = f'<a href="{HUBS[lang]}">← {escape(copy["nav"])}</a>'
                body = article(lang, copy, topic, labels, source_base)
                record = copy[topic]
                index.append({'title':title, 'section':copy['nav'], 'lang':lang, 'url':route,
                              'text':' '.join([lead, *record['steps'], record['verify'], record['observation'], record['limits'],
                                               *(v for _, v in EXAMPLES[topic][3])])})
            else:
                crumb = f'<a href="{HOMES[lang]}">← Reclazz</a>'
                body = guide_index(lang, copy)
            intro = 'guide-intro guide-properties' if topic == 'properties' else 'guide-intro'
            main = (f'<main id="main" tabindex="-1"><div class="{intro}">{crumb}'
                    f'<h1>{escape(title)}</h1><p>{escape(lead)}</p></div>{body}</main>')
            output[route.lstrip('/') + 'index.html'] = f'''<!doctype html>
<html lang="{lang}" data-theme="light"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>{escape(title)}</title><meta name="description" content="{escape(lead)}">
<link rel="canonical" href="{ORIGIN + route}"><link rel="icon" href="/favicon.svg">
{layout.head()}<link rel="stylesheet" href="/assets/guides.css">
</head><body class="field-guide">{shell.replace('<!--guide-body-->', main)}</body></html>'''
            # A linked test or reference can predate the published guide.
            sources[route] = {path.relative_to(repo).as_posix()}
    return names


def navigation(document, route, name, ui):
    """Insert the switcher after translation so its destinations are never rewritten."""
    lang = language_of(route)
    label = ui.get('language', 'Dil' if lang == 'tr' else 'Language')
    home = 'Ana sayfa' if lang == 'tr' else 'Home'
    if ui:
        strings = json.dumps(ui, ensure_ascii=False).replace('<', r'\u003c')
        document = document.replace('</head>', f'<script type="application/json" id="site-strings">{strings}</script></head>')
        document = document.replace('<span aria-hidden="true" data-i18n="demo.short">',
                                    '<span class="video-language">'+escape(ui['videoLanguage'])+' · </span><span aria-hidden="true" data-i18n="demo.short">')
    document = document.replace('<!--language-menu-->', language_menu(route, label, home))
    hub = HUBS.get(lang, HUBS['en'])
    current = ' aria-current="true"' if route.startswith(hub) else ''
    if lang not in HUBS:
        name = ui['guides'] + ' (EN)'
    link = f'<a class="guide-link" href="{hub}"{current}>{escape(name)}</a>'
    document = document.replace('<!--guide-link-->', link)
    return document
