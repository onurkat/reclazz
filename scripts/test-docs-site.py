#!/usr/bin/env python3
"""Regressions for full Markdown preservation and single-source build failures."""
from pathlib import Path
import sys
sys.dont_write_bytecode = True
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import tempfile
import unittest
import json
import re
from unittest.mock import patch
from website import build, guides, layout
from website.languages import LANGUAGES, TOPICS, HOMES, HUBS, STARTS, GUIDES, PRODUCTS, ORIGIN, language_of
from website.content import expand_guide, marketing_claims, turkish_catalog, metadata, support_records, source_link_errors, readable_surface_errors
from website.markdown import MarkdownRenderer, reference_pages
from website.check import Document, output_differences, source_index_errors, publication_errors

class DocumentationBuildTest(unittest.TestCase):
    def seo_output(self):
        # Supply a deterministic VCS date while exercising the real page inputs.
        def date_for_sources(repo, revision, sources, *, complete=None, first=False):
            paths = {str(p) for p in sources}
            self.assertFalse(any(p.endswith(('.css', '.js', 'layout.py')) for p in paths))
            self.assertNotIn('docs/site/manifest.json', paths)
            if first:
                if paths == {'website/i18n/guides/tr.json'}:
                    return '2026-09-01'
                return '2026-08-10' if paths == {'docs/installation.md'} else None
            if paths == {'website/i18n/de.json'}:
                return '2026-09-14'
            if paths == {'website/i18n/product/de.json'}:
                return '2026-09-15'
            if paths == {'website/i18n/guides/tr.json'}:
                return '2026-09-16'
            if 'website/localized.py' in paths or 'website/guides.py' in paths:
                return '2026-09-25'
            if 'website/static/index.html' in paths:
                return '2026-09-20'
            if 'docs/installation.md' in paths:
                return '2026-09-21'
            return None
        with patch.object(build, 'has_full_history', return_value=True), patch.object(build, 'history_date', date_for_sources):
            return build.generate('9a9f58e4')

    def test_trust_pages_document_port_files_and_verification(self):
        repo = Path(__file__).resolve().parents[1]
        security = (repo / 'SECURITY.md').read_text()
        for route in ('privacy', 'tr/guven'):
            page = (repo / 'website/static' / route / 'index.html').read_text()
            for port_file in ('.idea/reclazz/agent.port', '.reclazz/agent.port'):
                self.assertIn(port_file, security)
                self.assertIn(port_file, page)
            for source in ('SECURITY.md', 'agent/src/test/java/com/onurkat/reclazz/NoOutboundNetworkTest.java',
                           'agent/src/main/java/com/onurkat/reclazz/agent/StatusServer.java'):
                self.assertIn('href="https://github.com/onurkat/reclazz/blob/main/' + source + '"', page)

    def test_authored_trust_pages_keep_their_language_and_sitemap_policy(self):
        output = self.seo_output()
        origin = 'https://reclazz.com'
        sentence = 'İzlenen dizine yazabilen biri, çalışan JVM içinde kod çalıştırabilir.'
        authored = Path(__file__).resolve().parents[1] / 'website/static/tr/guven/index.html'
        self.assertIn(sentence, authored.read_text())
        for lang, route, partner in [('tr', '/tr/guven/', '/privacy/'), ('en', '/privacy/', '/tr/guven/')]:
            page = self.markup(output[route[1:] + 'index.html'])
            self.assertEqual(lang == 'tr', sentence in page)
            self.assertIn('<html lang="' + lang + '"', page)
            self.assertIn('class="site-language" href="' + partner + '"', page)
            self.assertIn('rel="canonical" href="' + origin + route + '"', page)
            self.assertIn('name="robots" content="noindex, follow"', page)
            for code, path in [('en', '/privacy/'), ('tr', '/tr/guven/'), ('x-default', '/privacy/')]:
                self.assertIn('hreflang="' + code + '" href="' + origin + path + '"', page)
            self.assertNotIn('<loc>' + origin + route + '</loc>', self.markup(output['sitemap.xml']))

    def test_seo_public_heads_and_navigation(self):
        output = self.seo_output()
        home = self.markup(output['index.html'])
        expected = {'index.html': 'Reclazz: Free Hot Reload for SAP Commerce and Spring Boot',
                    'docs/index.html': 'Reclazz documentation',
                    'get-started/index.html': 'Get started with Reclazz in IntelliJ IDEA',
                    'compare/index.html': 'Reclazz vs JRebel, DevTools and HotswapAgent'}
        for name, title in expected.items():
            self.assertIn('<title>' + title + '</title>', self.markup(output[name]))
        descriptions = {
            'get-started': 'Install the free Reclazz plugin in IntelliJ IDEA, set up a Java or SAP Commerce project and verify a method change in the running application.',
            'compare': 'How Reclazz compares with JRebel, Spring Boot DevTools and HotswapAgent for SAP Commerce and Spring: what reloads, what it costs, how you set it up.',
        }
        for name, description in descriptions.items():
            self.assertIn('<meta name="description" content="' + description + '"', self.markup(output[name + '/index.html']))
        self.assertRegex(home, r'<meta name="description" content="[^"]*Hybris')
        self.assertIn('SAP Commerce (Hybris)', home.split('<body', 1)[1])
        for page in ('license', 'privacy'):
            self.assertIn('name="robots" content="noindex, follow"', self.markup(output[page + '/index.html']))
            self.assertIn('href="/' + page + '/"', home)
        schemas = [json.loads(raw) for raw in re.findall(r'<script type="application/ld\+json">(.*?)</script>', home, re.S)]
        site = next(s for s in schemas if s.get('@type') == 'WebSite')
        self.assertEqual(('Reclazz', 'Reclazz hot reload', 'https://reclazz.com/'),
                         (site['name'], site['alternateName'], site['url']))
        self.assertTrue(any(s.get('@type') == 'SoftwareApplication' for s in schemas))
        from website.check import homepage_schema_errors
        self.assertEqual([], homepage_schema_errors(home))
        removed = re.sub(r'<script type="application/ld\+json">(.*?)</script>',
                         lambda m: '' if json.loads(m.group(1)).get('@type') == 'WebSite' else m.group(), home, flags=re.S)
        self.assertIn('Missing homepage WebSite named Reclazz', homepage_schema_errors(removed))
        self.assertRegex(home, r'class="hv-btn" href="https://plugins.jetbrains.com/')
        self.assertRegex(home, r'class="header-install" href="/get-started/"')
        product = home.split('<nav aria-label="Product links">')[1].split('</nav>')[0]
        self.assertEqual(['/get-started/', '/docs/', '/docs/sap-commerce/', '/compare/'],
                         re.findall(r'href="([^"]+)"', product)[:4])

    def test_seo_breadcrumbs_and_title_bounds(self):
        output = self.seo_output()
        for name in ('docs/index.html', 'docs/quickstart/index.html', 'docs/reference/index.html', 'docs/reference/maven/index.html'):
            page = self.markup(output[name])
            schemas = [json.loads(raw) for raw in re.findall(r'<script type="application/ld\+json">(.*?)</script>', page, re.S)]
            self.assertTrue(any(s.get('@type') == 'TechArticle' for s in schemas))
            crumbs = next(s for s in schemas if s.get('@type') == 'BreadcrumbList')['itemListElement']
            parts = name.removesuffix('index.html').strip('/').split('/')
            urls = ['https://reclazz.com/'] + ['https://reclazz.com/' + '/'.join(parts[:i]) + '/' for i in range(1,len(parts)+1)]
            self.assertEqual(urls, [c['item'] for c in crumbs])
            self.assertEqual(list(range(1, len(urls)+1)), [c['position'] for c in crumbs])
        for name, content in output.items():
            if name.endswith('.html'):
                title = re.search(r'<title>(.*?)</title>', self.markup(content), re.S).group(1)
                self.assertLessEqual(len(title), 60, name)
                self.assertLessEqual(title.lower().count('reclazz'), 1, name)

    def test_seo_history_command_and_fallback(self):
        import subprocess
        sources = ['docs/with space.md', 'docs/guide.md']
        with patch.object(build.subprocess, 'run') as run:
            self.assertIsNone(build.history_date(self.root, 'fixture-revision', sources))
            run.assert_not_called()
            (self.root / '.git').touch()
            run.return_value.stdout = 'true\n'
            self.assertIsNone(build.history_date(self.root, 'fixture-revision', sources))
            self.assertEqual(['git', 'rev-parse', '--is-shallow-repository'], run.call_args.args[0])
            run.side_effect = [subprocess.CompletedProcess([], 0, 'false\n'),
                               subprocess.CompletedProcess([], 0, '2026-09-21\n')]
            self.assertEqual('2026-09-21', build.history_date(self.root, 'fixture-revision', sources))
            self.assertEqual(['git', 'log', '-1', '--format=%cs', '--end-of-options', 'fixture-revision', '--',
                              'docs/guide.md', 'docs/with space.md'], run.call_args.args[0])
            run.side_effect = [subprocess.CompletedProcess([], 0, '2026-06-14\n2026-09-21\n')]
            self.assertEqual('2026-06-14', build.history_date(self.root, 'fixture-revision', sources, complete=True, first=True))
            self.assertIn('--reverse', run.call_args.args[0])
            self.assertNotIn('-1', run.call_args.args[0])
            run.side_effect = subprocess.CalledProcessError(128, 'git')
            self.assertIsNone(build.history_date(self.root, 'fixture-revision', sources))

    def test_seo_sitemap_uses_page_sources(self):
        import xml.etree.ElementTree as ET
        output = self.seo_output()
        root = ET.fromstring(output['sitemap.xml'])
        rows = root.findall('{*}url')
        dates = {row.findtext('{*}loc'): row.findtext('{*}lastmod') for row in rows}
        self.assertEqual(len(rows), len(dates))
        self.assertEqual('2026-09-20', dates['https://reclazz.com/'])
        self.assertEqual('2026-09-21', dates['https://reclazz.com/docs/reference/installation/'])
        self.assertIsNone(dates['https://reclazz.com/get-started/'])
        self.assertEqual('2026-09-14', dates[ORIGIN + STARTS['de']])
        self.assertEqual('2026-09-15', dates[ORIGIN + PRODUCTS['hybris']['de']])
        self.assertIsNone(dates[ORIGIN + HOMES['fr']])
        self.assertIsNone(dates[ORIGIN + STARTS['tr']])
        self.assertIsNone(dates[ORIGIN + HUBS['en']])
        self.assertEqual('2026-09-16', dates[ORIGIN + GUIDES['scheduled']['tr']])
        for route in ('/docs/reference/installation/', '/docs/java/'):
            page = self.markup(output[build.route_file(route)])
            schemas = [json.loads(raw) for raw in re.findall(r'<script type="application/ld\+json">(.*?)</script>', page, re.S)]
            article = next(s for s in schemas if s['@type'] == 'TechArticle')
            date = dates['https://reclazz.com' + route]
            self.assertEqual(date, article.get('dateModified'), route)
            self.assertEqual(bool(date), 'dateModified' in article, route)
            self.assertEqual('2026-08-10' if date else None, article.get('datePublished'), route)
        for lang, published in (('en', None), ('tr', '2026-09-01')):
            page = self.markup(output[build.route_file(GUIDES['java'][lang])])
            schemas = re.findall(r'<script type="application/ld\+json">(.*?)</script>', page, re.S)
            article, = [s for s in map(json.loads, schemas) if s['@type'] == 'TechArticle']
            self.assertEqual(published, article.get('datePublished'))
            self.assertEqual(dates[ORIGIN + GUIDES['java'][lang]], article.get('dateModified'))
        self.assertNotIn('https://reclazz.com/license/', dates)
        self.assertNotIn('https://reclazz.com/privacy/', dates)
        self.assertFalse(root.findall('.//{*}priority') or root.findall('.//{*}changefreq'))

    def setUp(self):
        tmp=tempfile.TemporaryDirectory(prefix='reclazz docs ');self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name);(self.root/'docs').mkdir()
        self.write('docs/index.md','# Source index\n\n[First](first.md)\n[Second](second.md)\n')
        self.write('docs/first.md','# First\n\n## Same\nOne\n\n## Same\nTwo\n')
        self.write('docs/second.md','# Second\n\n## Destination\nText.\n')
        self.disposition({p.relative_to(self.root).as_posix():{'publish':'/docs/reference/'+('' if p.stem=='index' else p.stem+'/')} for p in (self.root/'docs').glob('*.md')})
    def write(self,path,text):
        p=self.root/path;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(text)
    def renderer(self):return MarkdownRenderer(self.root,reference_pages(self.root))
    def disposition(self, entries):
        self.write('docs/site/manifest.json',json.dumps({'sources':entries}))
    def test_unclassified_source_is_rejected(self):
        self.disposition({'docs/index.md':{'publish':'/docs/reference/'}})
        with self.assertRaisesRegex(ValueError,'Unclassified source'):reference_pages(self.root)
    def test_external_source_is_not_published(self):
        self.disposition({
            'docs/index.md':{'publish':'/docs/reference/'},
            'docs/first.md':{'publish':'/docs/reference/first/'},
            'docs/second.md':{'external':'docs/second.md'}})
        self.assertNotIn('docs/second.md',{p['markdown'] for p in reference_pages(self.root)})
        result=self.renderer().render_inline('docs/first.md','[Read](second.md#destination)')
        self.assertIn('https://github.com/onurkat/reclazz/blob/main/docs/second.md#destination',result)
    def test_external_bad_fragment_is_rejected(self):
        self.disposition({
            'docs/index.md':{'publish':'/docs/reference/'},
            'docs/first.md':{'publish':'/docs/reference/first/'},
            'docs/second.md':{'external':'docs/second.md'}})
        with self.assertRaisesRegex(ValueError,'Missing external source anchor'):
            self.renderer().render_inline('docs/first.md','[Read](second.md#absent)')
    def test_complete_reference_preserves_duplicate_heading_anchors(self):
        rendered=self.renderer().render('docs/first.md')
        self.assertIn('id="same"',rendered);self.assertIn('id="same-1"',rendered)
        self.assertIn('One',rendered);self.assertIn('Two',rendered)
    def test_fences_escape_code_and_do_not_create_fake_headings(self):
        self.write('docs/first.md','# First\n\n```html\n# Not a heading\n<script>unsafe()</script>\n```\n')
        result=self.renderer().render('docs/first.md')
        self.assertIn('&lt;script&gt;unsafe()&lt;/script&gt;',result)
        self.assertNotIn('<script>',result);self.assertNotIn('id="not-a-heading"',result)
        self.assertIn('class="code-block"',result)
    def test_generic_types_and_placeholders_render_as_text_not_html(self):
        self.write('docs/first.md','# First\n\nRoute <route>, type <String> and header <header> stay visible.\n')
        rendered=self.renderer().render('docs/first.md')
        self.assertIn('&lt;header&gt;',rendered)
        self.assertIn('&lt;String&gt;',rendered)
        self.assertNotIn('<header>',rendered)
    def test_explicit_legacy_empty_anchors_remain_linkable(self):
        self.write('docs/first.md','# First\n\n<a id="legacy-section"></a>\n\n## Current title\n')
        rendered=self.renderer().render('docs/first.md')
        self.assertIn('legacy-section',Document(rendered).ids)
    def test_tables_keep_escaped_pipes_in_inline_code(self):
        self.write('docs/first.md','# First\n\n| A | B |\n|---|---|\n| `a\\|b` | value |\n')
        result=self.renderer().render('docs/first.md')
        self.assertIn('<code>a|b</code>',result);self.assertEqual(2,result.count('<td>'))
        self.assertIn('class="table-scroll"',result)
    def test_relative_markdown_links_become_local_reference_routes(self):
        self.write('docs/first.md','# First\n\n[Next](second.md#destination)\n')
        self.assertIn('href="/docs/reference/second/#destination"',self.renderer().render('docs/first.md'))
    def test_source_code_links_keep_the_selected_revision(self):
        self.write('src/Main.java','class Main {}')
        self.write('docs/first.md','# First\n\n[Code](../src/Main.java)\n')
        renderer=MarkdownRenderer(self.root,reference_pages(self.root),'abc123')
        self.assertIn('/blob/abc123/src/Main.java',renderer.render('docs/first.md'))
    def test_source_directory_links_use_a_repository_tree_url(self):
        (self.root/'scripts/probes').mkdir(parents=True)
        self.write('docs/first.md','# First\n\n[Probe](../scripts/probes/)\n')
        self.assertIn('/tree/main/scripts/probes',self.renderer().render('docs/first.md'))
    def test_json_evidence_download_is_copied_without_changing_bytes(self):
        self.write('docs/feature-evidence/proof.json','{"verdict":"UNVERIFIED"}\n')
        self.write('docs/first.md','# First\n\n[Record](feature-evidence/proof.json)\n')
        renderer=self.renderer();result=renderer.render('docs/first.md')
        self.assertIn('/docs/source-assets/docs/feature-evidence/proof.json',result)
        self.assertEqual(b'{"verdict":"UNVERIFIED"}\n',renderer.assets['docs/source-assets/docs/feature-evidence/proof.json'])
    def test_missing_link_is_rejected_instead_of_silently_published(self):
        self.write('docs/first.md','# First\n\n[Missing](missing.md)\n')
        with self.assertRaisesRegex(ValueError,'Missing repository link'):self.renderer().render('docs/first.md')
    def test_links_cannot_escape_the_repository(self):
        self.write('docs/first.md','# First\n\n[Escape](../../private.md)\n')
        with self.assertRaisesRegex(ValueError,'Escaping'):self.renderer().render('docs/first.md')
    def test_new_source_must_be_added_to_the_canonical_index(self):
        self.assertEqual([],source_index_errors(self.root))
        self.write('docs/forgotten.md','# Forgotten\n')
        self.assertEqual(['Unindexed source document: forgotten.md'],source_index_errors(self.root))
        with self.assertRaisesRegex(ValueError,'Unclassified source'): reference_pages(self.root)
        data=json.loads((self.root/'docs/site/manifest.json').read_text())
        data['sources']['docs/forgotten.md']={'publish':'/docs/reference/forgotten/'}
        self.write('docs/site/manifest.json',json.dumps(data))
        self.assertIn('docs/forgotten.md',{p['markdown'] for p in reference_pages(self.root)})
    def test_one_source_edit_changes_rendered_output_and_stale_output_fails(self):
        renderer=self.renderer();before=renderer.render('docs/first.md')
        output=self.root/'output';output.mkdir();(output/'first.html').write_text(before)
        self.assertEqual([],output_differences(output,{'first.html':before}))
        self.write('docs/first.md','# First\n\n## Same\nChanged live reference text.\n')
        after=renderer.render('docs/first.md');self.assertNotEqual(before,after)
        self.assertEqual(['Stale or missing output: first.html'],output_differences(output,{'first.html':after}))
    def test_missing_and_obsolete_output_fail_the_check(self):
        output=self.root/'output';output.mkdir();(output/'retired.html').write_text('old')
        self.assertEqual(['Stale or missing output: current.html','Obsolete output: retired.html'],output_differences(output,{'current.html':'current'}))
    def test_the_reference_library_has_a_stable_root_route(self):
        index=next(p for p in reference_pages(self.root) if p['markdown']=='docs/index.md')
        self.assertEqual('reference',index['slug'])

    def site_fixture(self):
        self.write("SECURITY.md", "# Security\n")
        self.write("requirements-docs.txt", "# Fixture\n")
        self.write('README.md','# Reclazz\n\nCanonical introduction.\n\n## Why Reclazz?\n')
        self.write('gradle.properties','pluginVersion=9.8.7\n')
        self.write('docs/usage.md','# Usage\n\n| Argument | Default | Description |\n|---|---|---|\n| `verbose` | `false` | Logging |\n')
        page=lambda slug: dict(slug=slug,title=slug or 'Overview',description='Guide',
            group='Start here',eyebrow='Guide',nav_title=slug or 'Overview',sources=['docs/first.md'])
        self.write('docs/site/manifest.json',json.dumps(dict(source_commit='a'*40,
            reviewed='2026-10-19',pages=[page(''),page('support-matrix'),page('quickstart')])))
        self.write('docs/site/overview.html','<h1>Overview</h1><p>{{VERSION}} · {{REVIEWED_DATE}}</p>')
        self.write('docs/site/quickstart.html','<h2 id="setup">Setup</h2>{{INCLUDE docs/first.md#same}}')
        self.write('docs/site/support-matrix.html','{{MATRIX}}')
        self.write('docs/reload-support.md','# Reload support reference\n\n'
            '| ID | Area | Change | Outcome | Conditions | Next action | Reference |\n'
            '|---|---|---|---|---|---|---|\n'
            '| example | Java | Synthetic edit | conditional | Watched class only | Compile and verify | [Scope](first.md#same) |\n')
        for asset in ('docs.css','docs.js','theme.js'):
            self.write('website/static/docs/assets/'+asset,'/* fixture */')
        self.write('website/static/sitemap.xml','<urlset></urlset>')
        for asset in ('site.css','site.js','marketing.css'):
            self.write('website/static/assets/'+asset,'/* fixture */')
        p=self.root/'docs/site/manifest.json';data=json.loads(p.read_text())
        data['sources']={p.relative_to(self.root).as_posix():{'publish':'/docs/reference/'+('' if p.stem=='index' else p.stem+'/')} for p in (self.root/'docs').glob('*.md')}
        p.write_text(json.dumps(data))
        self.write('website/routes.json','{}')
        self.write('website/legacy-routes.txt','/docs/')
    def generate(self):
        with patch.object(build,'REPO',self.root),patch.object(build,'SOURCE',self.root/'docs/site'),patch.object(build,'ROOT',self.root/'website/static'):
            return build.generate('fixture-revision')
    def test_canonical_setup_edit_updates_guide_and_reference(self):
        self.site_fixture();before=self.generate()
        self.write('docs/first.md','# First\n\n## Same\nNew setup command.\n')
        after=self.generate()
        for route in ('docs/quickstart/index.html','docs/reference/first/index.html'):
            self.assertNotEqual(before[route],after[route]);self.assertIn('New setup command.',after[route])
    def test_missing_excerpt_heading_is_rejected(self):
        self.site_fixture()
        self.write('docs/site/quickstart.html','{{INCLUDE docs/first.md#missing}}')
        with self.assertRaisesRegex(ValueError,'Missing.*section'):self.generate()
    def test_excerpt_cannot_escape_source_tree(self):
        with self.assertRaisesRegex(ValueError,'Escaping'):
            self.renderer().render('../private.md',section='missing')
    def test_support_edit_updates_interactive_and_readable_reference(self):
        self.site_fixture();before=self.generate()
        p=self.root/'docs/reload-support.md';p.write_text(p.read_text().replace('Watched class only','New bounded condition'))
        after=self.generate()
        for route in ('docs/support-matrix/index.html','docs/reference/reload-support/index.html'):
            self.assertNotEqual(before[route],after[route]);self.assertIn('New bounded condition',after[route])
        self.assertEqual('New bounded condition',json.loads(after['docs/assets/support.json'])[0]['conditions'])
    def test_support_unknown_outcome_and_duplicate_id_are_rejected(self):
        self.site_fixture();p=self.root/'docs/reload-support.md';original=p.read_text()
        p.write_text(original.replace('| conditional |','| certified |'))
        with self.assertRaisesRegex(ValueError,'Unknown support outcome'):support_records(self.root)
        p.write_text(original+original.splitlines()[-1]+'\n')
        with self.assertRaisesRegex(ValueError,'duplicate support ID'):support_records(self.root)
    def test_reading_links_stay_local_and_code_links_keep_revision(self):
        self.site_fixture();self.write('src/Main.java','class Main {}')
        info=metadata(self.root)
        text=expand_guide('<a href="{{REF docs/second.md#destination}}">Read</a><a href="{{REF src/Main.java}}">Code</a>',self.renderer(),info)
        self.assertIn('href="/docs/reference/second/#destination"',text)
        self.assertIn('/blob/main/src/Main.java',text)
        with self.assertRaisesRegex(ValueError,'Missing repository link'):
            expand_guide('{{REF docs/absent.md}}',self.renderer(),info)
    def test_inline_fragment_links_keep_the_canonical_document(self):
        result=self.renderer().render_inline("docs/first.md", "[Scope](#same)")
        self.assertIn("/docs/reference/first/#same",result)
    def test_source_reading_rejects_retired_readme_anchor(self):
        self.write('README.md','# Reclazz\n')
        self.write('SECURITY.md','# Security\n')
        self.write('docs/first.md','# First\n\n[Old](../README.md#retired)\n')
        self.assertIn('missing source anchor',source_link_errors(self.root)[0])
    def test_metadata_and_ai_index_follow_canonical_inputs(self):
        self.site_fixture();before=self.generate()
        self.write('gradle.properties','pluginVersion=9.8.8\n')
        self.write('README.md','# Reclazz\n\nUpdated introduction.\n\n## Why Reclazz?\n')
        after=self.generate()
        self.assertIn('9.8.8',after['docs/index.html']);self.assertNotIn('9.8.7',after['docs/index.html'])
        self.assertIn('Docs for</span> 9.8.8',after['docs/index.html'])
        self.assertIn('Updated introduction.',after['llms.txt']);self.assertNotIn('Canonical introduction.',after['llms.txt'])
        self.assertIn('9.8.8',after['llms.txt'])
    def test_search_targets_sections_without_repeating_evidence_registry(self):
        self.site_fixture();self.write('docs/feature-evidence.md','# Evidence\n\n## Proof\n'+'LONG_REGISTRY '*20000)
        p=self.root/'docs/site/manifest.json';data=json.loads(p.read_text());data['sources']['docs/feature-evidence.md']={'external':'docs/feature-evidence.md'};p.write_text(json.dumps(data))
        from website.markdown import github_anchor_map
        self.write('website/routes.json',json.dumps({'/docs/reference/feature-evidence/':{'destination':'https://github.com/onurkat/reclazz/blob/{revision}/docs/feature-evidence.md','source':'docs/feature-evidence.md','fragments':github_anchor_map(self.root/'docs/feature-evidence.md')}}))
        output=self.generate();index=json.loads(output['docs/assets/search-index.json'])
        self.assertTrue(any(x['url']=='/docs/reference/second/#destination' for x in index))
        evidence=[x for x in index if x['url'].startswith('/docs/reference/feature-evidence/')]
        self.assertEqual([],evidence)
        self.assertNotIn('LONG_REGISTRY',json.dumps(index))

    def test_authored_github_reading_link_cannot_bypass_canonical_routes(self):
        self.site_fixture()
        with self.assertRaisesRegex(ValueError,'canonical REF'):
            expand_guide('<a href="https://github.com/onurkat/reclazz/blob/main/docs/first.md#same">Read</a>',self.renderer(),metadata(self.root))
    def test_duplicate_authored_version_is_rejected(self):
        self.site_fixture();p=self.root/'docs/site/manifest.json';data=json.loads(p.read_text())
        data['source_version']='stale';p.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError,'gradle.properties'):metadata(self.root)
    def test_missing_external_file_and_double_disposition_are_rejected(self):
        data=json.loads((self.root/'docs/site/manifest.json').read_text())
        data['sources']['docs/missing.md']={'external':'docs/missing.md'}
        self.disposition(data['sources'])
        with self.assertRaisesRegex(ValueError,'Missing disposition source'):reference_pages(self.root)
        del data['sources']['docs/missing.md']
        data['sources']['docs/second.md']['external']='docs/second.md'
        self.disposition(data['sources'])
        with self.assertRaisesRegex(ValueError,'exactly one disposition'):reference_pages(self.root)
    def test_missing_legacy_route_and_redirect_chains_are_rejected(self):
        self.site_fixture()
        self.write('website/legacy-routes.txt','/retired/')
        with self.assertRaisesRegex(ValueError,'Legacy route without'):self.generate()
        self.write('website/legacy-routes.txt','')
        self.write('website/routes.json',json.dumps({'/old/':{'destination':'/other/'},'/other/':{'destination':'/docs/'}}))
        with self.assertRaisesRegex(ValueError,'Redirect loop, chain'):self.generate()
        self.write('website/routes.json',json.dumps({'/old/':{'destination':'/old/'}}))
        with self.assertRaisesRegex(ValueError,'Redirect loop, chain'):self.generate()
    def external_fixture(self):
        self.public_fixture()
        from website.markdown import github_anchor_map
        p=self.root/'docs/site/manifest.json';data=json.loads(p.read_text())
        data['sources']['docs/second.md']={'external':'docs/second.md'};p.write_text(json.dumps(data))
        self.write('website/routes.json',json.dumps({'/docs/reference/second/':{
            'source':'docs/second.md','destination':'https://github.com/onurkat/reclazz/blob/{revision}/docs/second.md',
            'fragments':github_anchor_map(self.root/'docs/second.md')}}))
    def test_removed_clean_route_and_html_alias_go_directly_to_github(self):
        self.external_fixture();output=self.generate()
        a=self.markup(output['docs/reference/second/index.html'])
        b=self.markup(output['docs/reference/second.html'])
        self.assertEqual(a,b)
        self.assertIn('/blob/fixture-revision/docs/second.md',a)
        self.assertIn('"destination": "destination"',a)
        self.assertIn('target.search = location.search',a)
        self.assertIn('data.fragments[fragment]',a)
        self.assertIn('location.replace(target.href)',a)
        self.assertIn('http-equiv="refresh"',a)
        self.assertIn('name="robots" content="noindex"',a)
        self.assertNotIn('/docs/reference/second/',output['sitemap.xml'])
        self.assertNotIn('/docs/reference/second/',output['docs/assets/search-index.json'])
        self.assertIn('<h1>Retained content</h1>',self.markup(output['index.html']))
        record=json.loads(output['docs/assets/build-manifest.json'])['documents']['docs/second.md']
        self.assertIn('sha256',record);self.assertEqual('docs/second.md',record['external'])
    def test_missing_moved_fragment_mapping_is_rejected(self):
        self.external_fixture()
        p=self.root/'website/routes.json';data=json.loads(p.read_text())
        del data['/docs/reference/second/']['fragments']['destination'];p.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError,'Moved fragment missing'):self.generate()
    def delivered_fixture(self):
        self.external_fixture();generated=self.generate();folder=self.root/'delivered'
        for name,value in generated.items():
            p=folder/name;p.parent.mkdir(parents=True,exist_ok=True)
            p.write_bytes(value if isinstance(value,bytes) else value.encode())
        return folder,json.loads(generated['docs/assets/build-manifest.json'])
    def delivered_errors(self,folder,manifest):
        with patch.object(build,'REPO',self.root):return publication_errors(folder,manifest)
    def test_redirect_canonical_identifies_the_page_without_losing_navigation_fragments(self):
        folder, manifest = self.delivered_fixture()
        route = '/docs.html'
        path = folder / build.route_file(route)
        destination = '/docs/quickstart/#setup'
        canonical = 'https://reclazz.com/docs/quickstart/'
        record = manifest['redirects'][route] = {'destination': destination, 'fragments': {'install': 'setup'}}
        page = build.redirect_html(record)
        self.assertEqual([canonical], Document(page).canonical)
        self.assertIn('http-equiv="refresh" content="0; url=' + destination + '"', page)
        self.assertIn('<a href="' + destination + '">', page)
        self.assertIn('target.search = location.search', page)
        self.assertIn('data.fragments[fragment]', page)
        path.write_text(page)
        self.assertEqual([], self.delivered_errors(folder, manifest))
        for invalid in ('/docs/quickstart/', canonical + '#setup'):
            path.write_text(page.replace(canonical, invalid))
            self.assertIn('Invalid redirect stub: ' + route, self.delivered_errors(folder, manifest))
        external = 'https://github.com/onurkat/reclazz/blob/fixture-revision/docs/second.md'
        page = build.redirect_html({'destination': external + '#destination'})
        self.assertEqual([external], Document(page).canonical)
        self.assertIn('<a href="' + external + '#destination">', page)
    def test_delivered_internal_html_link_and_missing_stub_are_rejected(self):
        folder,manifest=self.delivered_fixture()
        self.assertEqual([],self.delivered_errors(folder,manifest))
        p=folder/'docs/quickstart/index.html';p.write_text(p.read_text()+'<a href="/privacy.html?lang=en#policy">Policy</a>')
        self.assertTrue(any('Internal HTML link' in e for e in self.delivered_errors(folder,manifest)))
        (folder/'docs/quickstart.html').unlink()
        self.assertIn('Missing redirect stub: /docs/quickstart.html',self.delivered_errors(folder,manifest))
    def test_stale_external_digest_and_unpublished_search_are_rejected(self):
        folder,manifest=self.delivered_fixture()
        manifest['documents']['docs/second.md']['sha256']='0'*64
        p=folder/'docs/assets/search-index.json';data=json.loads(p.read_text());data.append({'url':'/docs/reference/second/#destination'})
        p.write_text(json.dumps(data))
        errors=self.delivered_errors(folder,manifest)
        self.assertIn('Wrong canonical source digest: docs/second.md',errors)
        self.assertIn('Search points to unpublished page: /docs/reference/second/#destination',errors)
    def test_external_github_anchors_keep_duplicates_and_inline_formatting(self):
        from website.markdown import github_anchor_map
        self.write('docs/second.md',"# Second\n\n## This'll be a _Helpful_ Section About the Greek Letter Θ!\n\n## Same\n\n## Same\n\n## Same-1\n")
        anchors=github_anchor_map(self.root/'docs/second.md')
        self.assertIn('thisll-be-a-helpful-section-about-the-greek-letter-θ',anchors.values())
        self.assertEqual({'same','same-1','same-1-1'},{value for value in anchors.values() if value.startswith('same')})
    def test_footer_only_page_is_not_in_sidebar_or_previous_next_navigation(self):
        self.site_fixture()
        p=self.root/'docs/site/manifest.json';data=json.loads(p.read_text())
        data['pages'].append(dict(slug='evidence',title='Evidence',description='Evidence',group='Footer',eyebrow='Evidence',nav_title='Evidence',sources=['docs/first.md']))
        p.write_text(json.dumps(data));self.write('docs/site/evidence.html','<h2 id="proof">Proof</h2>')
        for name,html in self.generate().items():
            if not name.startswith('docs/') or not name.endswith('/index.html') or name=='docs/evidence/index.html':continue
            for nav in re.findall(r'<nav[^>]*(?:aria-label="Documentation"|aria-label="Mobile documentation"|class="page-pager")[^>]*>(.*?)</nav>',html,re.S):
                self.assertNotIn('href="/docs/evidence/"',nav,name)
    def test_internal_links_do_not_show_external_arrows(self):
        self.public_fixture();output=self.generate()
        html=output['docs/index.html']
        for match in re.finditer(r'<a\b[^>]*href="(/[^"]*)"[^>]*>(.*?)</a>',html,re.S):
            self.assertNotIn('↗',match[2])
        self.assertRegex(output['docs/reference/first/index.html'],r'Edit on GitHub <!-- @license lucide-static[^<]*-->\s*<svg class="icon ')
        self.assertNotIn('Sources &amp; version scope',html)
        self.assertIn('Docs for</span> 9.8.7',html)

    def test_small_text_and_primary_button_colors_keep_minimum_contrast(self):
        css=(Path(__file__).resolve().parents[1]/'website/static/assets/tokens.css').read_text()
        def luminance(value):
            channels=[int(value[i:i+2],16)/255 for i in (0,2,4)]
            linear=[v/12.92 if v<=.04045 else ((v+.055)/1.055)**2.4 for v in channels]
            return sum(v*w for v,w in zip(linear,[.2126,.7152,.0722]))
        def ratio(a,b):
            low,high=sorted([luminance(a),luminance(b)]);return (high+.05)/(low+.05)
        from website.check import contrast_errors
        self.assertEqual([],contrast_errors(css))

    def public_fixture(self):
        self.site_fixture()
        for path in ('index.html','compare/index.html','privacy/index.html','license/index.html'):
            self.write('website/static/'+path,'<!doctype html><html lang="en"><head><title>Public page</title>{{SITE_HEAD}}</head><body>{{SITE_HEADER}}<main id="main"><h1>Retained content</h1></main>{{SITE_FOOTER}}{{SITE_UTILITIES}}</body></html>')
    @staticmethod
    def markup(value):return value.decode() if isinstance(value,bytes) else value
    def test_public_and_docs_pages_have_one_shared_navigation_and_footer(self):
        self.public_fixture();output=self.generate()
        for name in ('index.html','compare/index.html','privacy/index.html','license/index.html','docs/index.html'):
            html=self.markup(output[name])
            self.assertEqual(1,len(re.findall(r'<header\b',html)),name)
            self.assertEqual(1,len(re.findall(r'<footer\b',html)),name)
            self.assertEqual(1,len(re.findall(r'<main\b',html)),name)
            self.assertIn('aria-label="Main navigation"',html)
            self.assertIn('id="search-dialog"',html)
            self.assertIn('id="theme-toggle"',html)
            self.assertNotIn('{{SITE_',html)
    def test_shared_footer_change_updates_public_and_docs_output(self):
        self.public_fixture();before=self.generate()
        with patch.object(layout,'footer',return_value='<footer>Changed common footer</footer>'):
            after=self.generate()
        for name in ('index.html','compare/index.html','privacy/index.html','license/index.html','docs/index.html'):
            self.assertNotEqual(before[name],after[name]);self.assertIn('Changed common footer',self.markup(after[name]))
    def test_public_page_cannot_bypass_shared_shell(self):
        self.public_fixture();p=self.root/'website/static/privacy/index.html'
        p.write_text(p.read_text().replace('{{SITE_FOOTER}}','<footer>Private copy</footer>'))
        with self.assertRaisesRegex(ValueError,'SITE_FOOTER'):self.generate()
    def test_public_locale_and_active_navigation_match_page_context(self):
        self.public_fixture();output=self.generate()
        self.assertIn('class="site-language" href="/tr/"',self.markup(output['index.html']))
        for name in ('compare/index.html','privacy/index.html','license/index.html','docs/index.html'):
            self.assertNotIn('id="langToggle"',self.markup(output[name]))
        self.assertIn('<a href="/compare/" aria-current="page">',self.markup(output['compare/index.html']))
    def test_sap_setup_navigation_keeps_en_tr_destinations_and_active_state(self):
        for active,href,label,other in (
            ('setup','/docs/sap-commerce/','SAP Commerce setup','/tr/sap-commerce-kurulum/'),
            ('setup-tr','/tr/sap-commerce-kurulum/','SAP Commerce kurulumu','/docs/sap-commerce/')):
            header=layout.header(active)
            self.assertEqual(2,header.count('href="'+href+'" aria-current="page"'))
            self.assertEqual(2,Document(header).active)
            self.assertIn(label,header)
            from website.languages import language_menu
            self.assertIn('<!--language-menu-->', header)
            self.assertIn('href="'+other+'" lang=', language_menu(href, 'Language', 'Home'))
            self.assertNotIn('href="/docs/" aria-current',header)
            footer=layout.footer(setup_tr=active=='setup-tr')
            self.assertIn('href="'+href+'" data-sap-setup',footer)
            for en,tr in LocalizedLandingTest.pairs[2:]:
                self.assertIn(tr if active=='setup-tr' else en, Document(footer).links)
        for active in ('home','docs','compare'):
            header=layout.header(active,bilingual=active=='home')
            self.assertEqual(2,header.count('href="/docs/sap-commerce/"'))
            self.assertNotIn('href="/docs/sap-commerce/" aria-current',header)
        self.assertIn('data-i18n="nav.sapSetup"',layout.header('home',True))

    def test_native_license_disclosure_retains_the_complete_text(self):
        source=(Path(__file__).resolve().parents[1]/'website/static/license/index.html').read_text()
        self.assertRegex(source,r'<details class="license-text"')
        self.assertRegex(source,r'<summary[^>]*>Full License Text')
        text=re.search(r'<pre>(.*?)</pre>',source,re.S)[1]
        for number in range(1,10):self.assertRegex(text,r'\b'+str(number)+r'\. ')
        self.assertIn('END OF TERMS AND CONDITIONS',text)
        self.assertIn('Copyright 2024-2026 Onur Kat and Reclazz Contributors',text)

    def test_stale_human_readable_evidence_digest_is_rejected(self):
        from website.evidence import block_hash
        item = {'path': 'docs/first.md', 'quote': 'One'}
        item['block_sha256'] = block_hash(item['path'], (self.root/item['path']).read_text(), item['quote'])
        self.write('docs/feature-evidence/sample.json', json.dumps({'claims': [
            {'id': 'TEST', 'shipped_surfaces': [item]}]}))
        self.write('docs/feature-evidence.md', '### TEST\\n\\n**Shipped surfaces:** stale digest\\n')
        errors = readable_surface_errors(self.root)
        self.assertEqual(1, len(errors))
        self.assertIn('Human-readable evidence digest drift: TEST', errors[0])



class LocalizedLandingTest(unittest.TestCase):
    pairs = (('/', '/tr/'), ('/get-started/', '/tr/baslangic/'),
             ('/jrebel-alternative/', '/tr/jrebel-alternatifi/'), ('/hybris-hot-reload/', '/tr/hybris-hot-reload/'))

    @classmethod
    def setUpClass(cls):
        with patch.object(build, 'has_full_history', return_value=True), patch.object(build, 'history_date', return_value='2026-11-27'):
            cls.output = build.generate('fixture-revision')

    def page(self, route):
        key = route.strip('/') + '/index.html' if route != '/' else 'index.html'
        self.assertIn(key, self.output.keys(), route)
        return DocumentationBuildTest.markup(self.output[key])

    def test_product_pages_and_localized_setup(self):
        from website.check import ContentTree, node_text
        for lang, home in HOMES.items():
            start = STARTS[lang]
            target = lang if lang in HUBS else 'en'
            with self.subTest(lang=lang):
                page = self.page(home)
                tree = ContentTree(page)
                links = Document(page).links
                menu = [n for n in tree.nodes if n['attrs'].get('class') == 'site-language']
                self.assertEqual([name for name, _ in LANGUAGES.values()],
                                 [node_text(n, ignore=('span',)).strip() for n in menu])
                self.assertIn(HUBS[target], links)
                self.assertEqual(start + '#java', next(n['attrs']['href'] for n in tree.nodes
                                                       if n['attrs'].get('data-i18n') == 'hero.java'))
                for topic in ('items', 'backoffice', 'storefront'):
                    self.assertIn(GUIDES[topic][target], links)
                for detail in ('IntelliJ IDEA', '/yacceleratorstorefront', 'autoUpdateRunningSystem', 'ImpEx', 'Solr'):
                    self.assertIn(detail, node_text(tree.root))
                setup = self.page(start)
                self.assertIn(GUIDES['java'][target], Document(setup).links)
                nodes = ContentTree(setup).nodes
                pictures = [n['attrs'] for n in nodes if n['tag']=='img' and '/assets/setup/' in n['attrs'].get('src','')]
                self.assertEqual(4, len(pictures))
                self.assertTrue(all(picture.get('alt') for picture in pictures))
                self.assertIn('local.properties', pictures[0]['alt'])
                main = node_text(next(n for n in nodes if n['tag']=='main'))
                for action in ('Marketplace', 'Set Up Reclazz', 'Build Project', 'macOS', 'Cmd+F9', 'Windows', 'Linux', 'Ctrl+F9'):
                    self.assertIn(action, main)
                hybris = PRODUCTS['hybris'][lang]
                self.assertIn(hybris, Document(self.page(PRODUCTS['jrebel'][lang])).links)
                for key in ('bo', 'items', 'sf'):
                    self.assertIn(home + '#example-' + key, Document(self.page(hybris)).links)

    def test_indexnow_uses_only_changed_canonical_pages(self):
        from website import indexnow
        import xml.etree.ElementTree as ET
        current = json.loads(self.output['docs/assets/build-manifest.json'])['indexnow']
        urls = sorted(item.text for item in ET.fromstring(self.output['sitemap.xml']).findall('.//{*}loc'))
        first = indexnow.payload(current, {})
        key = first['key']
        self.assertRegex(key, r'^[a-f0-9]{32}$')
        self.assertEqual(key, self.output[key + '.txt'].decode('utf-8'))
        self.assertEqual(('reclazz.com', ORIGIN + '/' + key + '.txt'), (first['host'], first['keyLocation']))
        self.assertEqual(urls, first['urlList'])
        self.assertIsNone(indexnow.payload(current, current))
        previous = dict(current)
        del previous[urls[0]]
        previous[urls[-1]] = 'old'
        previous['https://example.org/'] = 'external'
        self.assertEqual([urls[0], urls[-1]], indexnow.payload(current, previous)['urlList'])

    def test_indexnow_first_deploy_and_unavailable_manifest(self):
        import io
        from urllib.error import HTTPError
        from website import indexnow
        with patch.object(indexnow.urllib.request, 'urlopen') as fetch:
            fetch.return_value = io.BytesIO(b'{"build_revision":"previous"}')
            self.assertEqual({}, indexnow.previous_pages())
            fetch.return_value = io.BytesIO(b'{"indexnow":{"/":"saved"}}')
            self.assertEqual({'/':'saved'}, indexnow.previous_pages())
            fetch.side_effect = HTTPError('https://reclazz.com/', 404, 'Missing', {}, None)
            self.assertEqual({}, indexnow.previous_pages())
            fetch.side_effect = HTTPError('https://reclazz.com/', 503, 'Unavailable', {}, None)
            with self.assertRaises(HTTPError):
                indexnow.previous_pages()

    def test_indexnow_ignores_build_revision_and_navigation(self):
        from website.indexnow import fingerprint
        page = self.page(GUIDES['java']['en'])
        self.assertIn('/blob/fixture-revision/', page)
        before = fingerprint(page, 'fixture-revision')
        repinned = page.replace('/blob/fixture-revision/', '/blob/new/').replace('class="site-header', 'class="next-header')
        self.assertEqual(before, fingerprint(repinned, 'new'))
        self.assertNotEqual(before, fingerprint(page.replace('pong-v2', 'pong-v3'), 'fixture-revision'))
        self.assertNotEqual(before, fingerprint(page.replace('<title>', '<title>New '), 'fixture-revision'))

    def test_published_catalogs_and_guide_scope(self):
        manifest = json.loads(self.output['docs/assets/build-manifest.json'])
        self.assertEqual({'docs/assets/search-index.json'}, set(manifest['on_demand_data']))
        self.assertFalse(any(name.startswith('assets/i18n/') for name in self.output))
        expected = {base + slug + '/' for base in ('/guides/', '/tr/rehberler/') for slug in TOPICS.values()}
        expected.update(('/guides/', '/tr/rehberler/'))
        self.assertEqual(expected, {'/'+name.removesuffix('index.html') for name in self.output
                                    if name.endswith('index.html') and re.search(r'(^|/)(guides|rehberler)/', name)})

    def test_public_copy(self):
        for group in (HOMES, STARTS, *PRODUCTS.values(), HUBS, *GUIDES.values()):
            for route in group.values():
                page = self.page(route)
                self.assertNotIn('{{', page)
                self.assertIsNone(re.search(r'[\u2013\u2014]|\bSAP\b(?! Commerce)', page.split('<body', 1)[1]), route)
                self.assertIsNone(re.search(r'[\U0001f1e6-\U0001f1ff]', page), route)

    def test_guide_experiments_show_the_control_and_link_the_matching_test(self):
        from website.check import ContentTree, node_text
        docs = {'properties':'configuration', 'scheduled':'spring', 'occ':'sap-commerce'}
        for lang, hub in HUBS.items():
            listing = Document(self.page(hub)).links
            for topic, paths in GUIDES.items():
                route = paths[lang]
                with self.subTest(route=route):
                    self.assertIn(route, listing)
                    tree = ContentTree(self.page(route))
                    links = {n['attrs']['href'] for n in tree.nodes if n['tag']=='a'}
                    source = guides.TESTS[topic]
                    self.assertTrue((build.REPO / source).is_file())
                    self.assertIn('https://github.com/onurkat/reclazz/blob/fixture-revision/' + source, links)
                    self.assertIn('/docs/support-matrix/#' + guides.EXAMPLES[topic][2], links)
                    observation, = [node_text(n, ignore=('a',)).strip() for n in tree.nodes
                                    if n['attrs'].get('class') == 'guide-observation']
                    self.assertTrue(observation)
                    if topic == 'java':
                        self.assertIn('pong-v2', observation)
                        self.assertNotIn('pong-v1', observation)
                    if lang == 'tr' and topic in ('storefront','occ'):
                        self.assertNotRegex(node_text(tree.root), r"\b(?:storefront|map)'")
                    if topic in guides.OBSERVATIONS:
                        self.assertIn(paths['en'], Document(self.page('/docs/' + docs[topic] + '/')).links)
                        expected = [value for row in guides.OBSERVATIONS[topic] for value in row]
                        self.assertEqual(expected, [node_text(n) for n in tree.nodes if n['tag']=='td'])
                        self.assertEqual(3, sum(n['attrs'].get('scope') == 'col' for n in tree.nodes))
                        self.assertTrue(any(n['tag']=='caption' and node_text(n) for n in tree.nodes))
                        self.assertFalse(any('#example-' in link for link in links))
                    if topic == 'scheduled':
                        self.assertEqual([f'{n} ms' for n in (25, 40, 60, 25)],
                                         [node_text(n) for n in tree.nodes if n['attrs'].get('scope') == 'row'])

    def test_guide_examples_follow_test_inputs(self):
        for topic, expected in [('java', 'expectedBody = "pong-v2"'), ('properties', 'svc.timeout=abc'),
                                ('scheduled', '{40, 60, 25}')]:
            self.assertIn(expected, (build.REPO / guides.TESTS[topic]).read_text())

    def test_translation_markup_and_link_policy(self):
        from website.localized import translate
        template = '<p data-i18n="example">Original</p>'
        valid = '<b>Try</b> <a href="/docs/"><code>Java</code></a> <a href="https://example.org/">Source</a>'
        self.assertIn(valid, translate(template, {'example': valid}, '/tr/'))
        for value in ('<i>x</i>', '<b>open', 'Text <code', '<a href="/docs/" rel="x">x</a>',
                      '<a href="//example.org">x</a>', '<a href="&#x6a;avascript:void(0)">x</a>'):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, '/tr/.*example'):
                translate(template, {'example': value}, '/tr/')

    def test_turkish_claim_templates(self):
        from website.content import expand_claims
        values = {'jdk_tested': '17/21; JDK 25 runtime tested locally', 'intellij_builds': '2023.3 to 2026.3'}
        for key, expected in [('jdk_tested', '17/21; JDK 25 çalışma zamanı yerel olarak test edildi'),
                              ('intellij_builds', '2023.3 ile 2026.3')]:
            template = '{{CLAIM:' + key + '}}'
            self.assertEqual(expected, expand_claims(template, values, 'tr'))
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, key):
                expand_claims(template, {key: 'changed template'}, 'tr')
        self.assertEqual('17+', expand_claims('{{CLAIM:agent_java_min}}+', {'agent_java_min': '17'}, 'tr'))

    def test_localized_claims_reject_changed_templates(self):
        from website.localized import localized_claims
        from website.content import marketing_claims
        values = marketing_claims(build.REPO)
        for key, snippet in [('intellij_builds', ' to '), ('jdk_tested', 'runtime tested locally')]:
            changed = dict(values)
            changed[key] = changed[key].replace(snippet, 'other')
            with self.assertRaisesRegex(ValueError, key):
                localized_claims(changed, 'local')

    def test_indexable_pages_have_localized_social_previews(self):
        from website.check import ContentTree
        self.assertIn('reclazz-preview.jpg', self.output)
        cases = [
            ('/', 'website', 'en_US', 'Reclazz: Free Hot Reload for SAP Commerce and Spring Boot'),
            ('/de/get-started/', 'website', 'de_DE', 'Reclazz in IntelliJ IDEA installieren und testen'),
            ('/tr/rehberler/java-hot-reload/', 'article', 'tr_TR', 'Derlemeden sonra Java metodu hâlâ eski değeri döndürüyor'),
            ('/docs/', 'article', 'en_US', 'Reclazz documentation'),
        ]
        for route, kind, locale, title in cases:
            head = ContentTree(self.page(route).split('</head>', 1)[0])
            meta = {a.get('property', a.get('name')): a['content'] for n in head.nodes
                    if n['tag']=='meta' and 'content' in (a := n['attrs'])}
            self.assertEqual((kind, locale, title, ORIGIN + route),
                             (meta['og:type'], meta['og:locale'], meta['og:title'], meta['og:url']))
            self.assertEqual('summary_large_image', meta['twitter:card'])
            self.assertEqual(ORIGIN + '/reclazz-preview.jpg', meta['og:image'])
            for key in ('image', 'image:alt', 'title', 'description'):
                self.assertEqual(meta['og:' + key], meta['twitter:' + key])
            if locale == 'de_DE':
                self.assertIn('kostenloser Hot Reload', meta['og:image:alt'])

    def test_software_metadata_follows_the_product(self):
        for lang, route in HOMES.items():
            schemas = re.findall(r'<script type="application/ld\+json">(.*?)</script>', self.page(route), re.S)
            org, = [s for s in map(json.loads, schemas) if s['@type'] == 'Organization']
            self.assertEqual(('Reclazz', ORIGIN + '/', ['https://github.com/onurkat/reclazz']),
                             (org['name'], org['url'], org['sameAs']))
            self.assertTrue(org['logo'].startswith(ORIGIN + '/'))
            self.assertIn(org['logo'].removeprefix(ORIGIN + '/'), self.output)
            app, = [s for s in map(json.loads, schemas) if s['@type'] == 'SoftwareApplication']
            self.assertEqual(ORIGIN + route, app['url'])
            self.assertEqual('https://plugins.jetbrains.com/plugin/33498-reclazz', app['installUrl'])
            self.assertIn('https://github.com/onurkat/reclazz', app['sameAs'])
            if lang != 'en':
                self.assertNotIn('Optional plugin', app['softwareRequirements'])

    def test_devtools_restart_advice_is_linked_from_spring(self):
        spring = self.page('/docs/spring/')
        help_page = self.page('/docs/troubleshooting/')
        self.assertIn('/docs/troubleshooting/#devtools-restart', Document(spring).links)
        self.assertIn('devtools-restart', Document(help_page).ids)
        for text in (spring, help_page):
            self.assertIn('-Dspring.devtools.restart.enabled=false', text)

    def test_guides_describe_the_edit_in_the_search_title(self):
        for slug, topic in [('quickstart', 'Java hot reload quickstart'), ('java', 'Java hot reload and JVM limits'),
                            ('sap-commerce', 'SAP Commerce hot reload setup')]:
            self.assertIn('<title>' + topic + ' | Reclazz docs</title>', self.page('/docs/' + slug + '/'))

    def test_guides_without_sections_omit_both_contents_menus(self):
        page = self.page('/docs/reference/reload-support/')
        self.assertNotIn('class="mobile-toc"', page)
        self.assertNotIn('class="page-toc"', page)

    def test_setup_guides_keep_each_other_discoverable(self):
        en, tr = '/docs/sap-commerce/', '/tr/sap-commerce-kurulum/'
        for route, partner in ((en, tr), (tr, en)):
            page = self.page(route)
            self.assertIn('href="' + partner + '"', page.split('<main', 1)[1].split('</main>', 1)[0])
        self.assertIn('aria-label="Ana menü"', self.page(tr))
        self.assertIn('aria-label="Aramayı kapat"', self.page(tr))

    def test_turkish_setup_tabs_and_video_controls(self):
        from website.check import ContentTree
        page = self.page('/tr/')
        self.assertIn('aria-label="Kurulum adımları"', page)
        self.assertIn('aria-label="Hot reload örnekleri"', page)
        self.assertNotIn('aria-label="Play video"', page)
        self.assertNotIn('aria-label="Pause video"', page)
        attrs = [n['attrs'] for n in ContentTree(page).nodes]
        tabs = [a['data-alt'] for a in attrs if 'data-alt' in a]
        self.assertEqual(3, len(tabs))
        self.assertTrue(all('sihirbaz' in label.lower() for label in tabs))
        self.assertEqual(tabs[0], next(a['alt'] for a in attrs if a.get('id') == 'setup-img'))

    def test_home_demos_are_available_without_tab_selection(self):
        from website.check import ContentTree, descendants, node_text
        films = {'java': 'live-reload', 'bo': 'backoffice-config',
                 'sf': 'storefront-reload', 'items': 'items-xml'}
        for route, suffix in (('/', ''), ('/tr/', '-tr')):
            nodes = ContentTree(self.page(route)).nodes
            self.assertEqual(4, sum(n['tag'] == 'video' for n in nodes), route)
            by_id = {n['attrs']['id']: n for n in nodes if 'id' in n['attrs']}
            for key, film in films.items():
                with self.subTest(route=route, demo=key):
                    demo = by_id['example-' + key]
                    self.assertNotIn(demo['attrs'].get('role'), ('tab', 'tabpanel'))
                    self.assertNotIn('hidden', demo['attrs'])
                    video, = [n['attrs'] for n in descendants(demo) if n['tag'] == 'video']
                    self.assertIn('controls', video)
                    self.assertNotIn('hidden', video)
                    src = video['data-src' if key == 'java' else 'src']
                    self.assertEqual('/assets/setup/' + film + suffix + '.webm', src)
                    poster = video['data-poster' if key == 'java' else 'poster']
                    self.assertEqual('/assets/setup/' + film + '-poster' + suffix + '.webp', poster)
                    if key == 'java':
                        self.assertNotIn('poster', video)
                        phone = '/assets/setup/live-reload-phone' + suffix + '.webp'
                        self.assertEqual(phone, video['data-mobile-poster'])
                        self.assertIn(phone.lstrip('/'), self.output)
                        preloads = {n['attrs']['href'] for n in nodes if n['tag'] == 'link' and
                                    n['attrs'].get('rel') == 'preload' and n['attrs'].get('as') == 'image'}
                        self.assertEqual({phone, poster}, preloads)
                    for asset in (src, poster):
                        self.assertIn(asset.lstrip('/'), self.output.keys())
                    self.assertTrue(node_text(by_id[video['aria-describedby']]).strip())
                    toggle, = [n['attrs'] for n in descendants(demo) if n['tag'] == 'button'
                               and 'film-toggle' in n['attrs'].get('class', '').split()]
                    self.assertEqual(video['id'], toggle['data-for'])
                    self.assertEqual('Videoyu oynat' if suffix else 'Play video', toggle['aria-label'])

    def test_demo_conditions_and_linkable_localized_answers(self):
        from website.check import ContentTree, descendants, node_text
        for route in ('/', '/tr/'):
            nodes = ContentTree(self.page(route)).nodes
            by_id = {n['attrs']['id']: n for n in nodes if 'id' in n['attrs']}
            for key, scope in [('bo', 'backoffice-config'), ('sf', 'webapp-reload'), ('items', 'sap-schema')]:
                demo = by_id['example-' + key]
                links = {n['attrs']['href'] for n in descendants(demo) if n['tag'] == 'a'}
                self.assertIn('/docs/support-matrix/#' + scope, links, route)
            self.assertIn('95-local.properties', self.page(route))
            self.assertIn('href="#faq-project-files"', self.page(route))

    def test_machine_index_includes_real_pages_answers_and_support_conditions(self):
        from xml.etree import ElementTree as ET
        index = self.output['llms.txt']
        self.assertTrue(index.startswith('# Reclazz\n\n> '))
        self.assertIn('fixture-revision', index)
        facts = index.split('## Facts\n', 1)[1].split('\n## ', 1)[0]
        claims = marketing_claims(build.REPO)
        for key in ('version', 'agent_java_min', 'jdk_tested', 'intellij_builds', 'sap_scenarios'):
            self.assertIn(str(claims[key]), facts)
        self.assertIn('Apache 2.0', facts)
        self.assertIn('Free', facts)
        self.assertNotIn('evidence baseline', index)
        self.assertEqual(5, index.count('](https://reclazz.com/#faq-'))
        urls = []
        for line in index.splitlines():
            if '](' not in line:
                continue
            self.assertRegex(line, r'^- \[.+?\]\(https://reclazz\.com/[^)]*\): .+')
            url = re.search(r'\]\(([^)]+)\)', line)[1]
            urls.append(url)
            path, _, fragment = url.removeprefix(ORIGIN).partition('#')
            if path.endswith('/'):
                markup = self.page(path)
                if fragment:
                    self.assertIn(fragment, Document(markup).ids)
            else:
                self.assertIn(path.lstrip('/'), self.output)
        self.assertEqual(len(urls), len(set(urls)))
        self.assertEqual([ORIGIN + route for route in HUBS.values()], urls[-len(HUBS):])
        for loc in ET.fromstring(self.output['sitemap.xml']).findall('.//{*}loc'):
            route = loc.text.removeprefix(ORIGIN)
            self.assertEqual(language_of(route) == 'en' or route in HUBS.values(), loc.text in urls, route)
        self.assertIn(ORIGIN + '/docs/assets/support.json', urls)
        for row in json.loads(self.output['docs/assets/support.json']):
            if row['status'] == 'restart' or row['id'] in ('method-body', 'backoffice-config', 'webapp-reload', 'items', 'sap-schema'):
                self.assertIn(ORIGIN + '/docs/support-matrix/#' + row['id'], urls)
                self.assertIn(row['conditions'], index)
                self.assertIn(row['action'], index)

    def test_turkish_templates_have_visible_translations(self):
        from website.check import ContentTree, node_text
        for en,tr in self.pairs[:2]:
            page = self.page(tr)
            self.assertNotIn('/assets/home.js',page)
            self.assertNotIn('What would you like to reload?',page)
            self.assertIn('Dokümantasyon',page)
            english, turkish = ContentTree(self.page(en)), ContentTree(page)
            def keyed(tree):
                return {n['attrs']['data-i18n']: n for n in tree.nodes if 'data-i18n' in n['attrs']}
            expected = turkish_catalog(build.REPO, marketing_claims(build.REPO))
            if en == '/get-started/':
                expected.update(json.loads((build.REPO/'website/i18n/start-tr.json').read_text()))
            self.assertEqual(keyed(english).keys(), keyed(turkish).keys())
            for key, node in keyed(turkish).items():
                # The layout renderer draws the external-link arrow as an SVG.
                want = node_text(ContentTree(expected[key]).root).removesuffix('↗').strip()
                got = node_text(node, ignore=('svg',)).removesuffix('↗').strip()
                self.assertEqual(want, got, key)
            def unkeyed(node):
                if isinstance(node, str):
                    if node.strip():
                        yield node.strip()
                elif node['attrs'].get('class') == 'language-picker':
                    # The native language names match in every locale.
                    return
                elif node['tag'] not in ('script','style','svg','code','pre') and 'data-i18n' not in node['attrs']:
                    for child in node['children']:
                        yield from unkeyed(child)
            shared = {'Esc','⌘ K','GitHub','HotswapAgent / DCEVM','JRebel','Java / Spring',
                      'Reclazz','SAP Commerce','Spring Boot DevTools'}
            def body_text(tree):
                return set(unkeyed(next(n for n in tree.nodes if n['tag']=='body')))
            for text in body_text(english) & body_text(turkish) - shared:
                self.assertRegex(text,r'^(?:[0-9.:]+(?: ·)?|© [0-9]{4} Onur Kat)$',tr)

    def test_landing_links_comparison_and_demo(self):
        for route,link in [('/', '/jrebel-alternative/'),('/tr/', '/tr/jrebel-alternatifi/'),
                           ('/compare/','/jrebel-alternative/'),('/docs/sap-commerce/','/hybris-hot-reload/')]:
            self.assertIn(link,Document(self.page(route)).links)
        for route in self.pairs[2]:
            page=self.page(route)
            self.assertIn('https://manuals.jrebel.com/jrebel/misc/integrations.html',Document(page).links)
            self.assertIn('https://www.jrebel.com/products/jrebel/chat-pricing-request',Document(page).links)
    def test_demo_films_carry_no_caption_tracks(self):
        # The films have their step text burned in and no sound. A caption track only repeats it, and a phone set to
        # another language picked that language's track over the page's (Turkish captions on the English home page).
        from website.check import ContentTree
        for name, content in self.output.items():
            if name.endswith('.html'):
                self.assertNotIn('<track', DocumentationBuildTest.markup(content), name)
        for en,tr in (self.pairs[0], self.pairs[3]):
            for route,suffix in ((en,''),(tr,'-tr')):
                nodes = ContentTree(self.page(route)).nodes
                video = next(n['attrs'] for n in nodes if n['tag']=='video')
                self.assertEqual('/assets/setup/live-reload'+suffix+'.webm', video['data-src'])
                self.assertNotIn('src', video)
                self.assertIn('aria-describedby', video, route)
    def test_missing_translation_rejected(self):
        from website import localized
        with self.assertRaisesRegex(ValueError,'missing.key'):
            localized.translate('<span data-i18n="missing.key">English</span>', {}, '/tr/')

class DesignGateTest(unittest.TestCase):
    def test_description_limit_counts_decoded_text(self):
        from website.check import page_quality_errors
        with tempfile.TemporaryDirectory() as tmp:
            page = Path(tmp) / 'index.html'
            for length in (160, 161):
                page.write_text('<meta name="description" content="' + '&amp;' * length + '">')
                errors = page_quality_errors(tmp, page)
                self.assertEqual(length > 160, any('Description exceeds' in e for e in errors))

    def test_automatic_requests_cover_script_image_css_and_preconnect(self):
        from website.check import automatic_request_errors
        cases=[('js',"fetch('https://api.example.com')"),('html','<img src="https://example.com/a.svg">'),('css','a{background:url(https://example.com/a.png)}'),('html','<link rel="preconnect" href="https://fonts.googleapis.com">')]
        for kind,text in cases:
            with self.subTest(kind=kind,text=text):self.assertTrue(automatic_request_errors(text,kind))
        self.assertEqual([],automatic_request_errors('<a href="https://example.com">External navigation</a>'))
    def test_raw_record_is_only_reachable_as_explicit_data(self):
        from website.check import page_quality_errors
        with tempfile.TemporaryDirectory() as tmp:
            page = Path(tmp) / 'index.html'
            for href in ('/records/run.json?rev=1', '/example.xml', '/docs/source-assets/run.txt'):
                with self.subTest(href=href):
                    page.write_text(f'<a href="{href}">Read conditions</a>')
                    self.assertIn('Content link opens raw data: ' + href, page_quality_errors(tmp, page))
                    page.write_text(f'<a href="{href}" download>Download data</a>')
                    self.assertEqual([], page_quality_errors(tmp, page))

    def test_total_scripts_and_styles_are_budgeted_per_page(self):
        from website.check import page_quality_errors
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            for ext,size in [('js',23000),('css',36000)]:
                for name in ['a','b']:(root/(name+'.'+ext)).write_text(' '*size)
            p=root/'index.html';p.write_text('<script src="a.js"></script><script src="b.js"></script><link rel="stylesheet" href="a.css"><link rel="stylesheet" href="b.css">')
            errors=page_quality_errors(root,p)
            self.assertTrue(any('JS budget' in e for e in errors));self.assertTrue(any('CSS budget' in e for e in errors))
            (root/'b.js').write_text('');(root/'b.css').write_text('')
            self.assertEqual([],page_quality_errors(root,p))
    def test_404_is_checked_and_relative_assets_rejected(self):
        from website.check import page_quality_errors
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);p=root/'404.html';p.write_text('<script src="assets/x.js"></script>')
            errors=page_quality_errors(root,p)
            self.assertIn('404 shared shell missing',errors)
            self.assertIn('404 relative asset/link: assets/x.js',errors)
    def test_heading_skip_is_rejected_at_every_level(self):
        from website.check import page_quality_errors
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);p=root/'index.html'
            for level in (3,4,5,6):
                p.write_text('<h1>Title</h1><h'+str(level)+'>Skipped</h'+str(level)+'>')
                self.assertTrue(any('Heading level skipped' in e for e in page_quality_errors(root,p)),level)
    def test_scroll_wrappers_require_keyboard_access_in_delivered_html(self):
        from website.check import page_quality_errors
        from website.layout import accessible_scroll_regions
        cases=['<pre><code>long code</code></pre>', '<div class="table-scroll"><table><caption>Results</caption><tr><td>Value</td></tr></table></div>', '<div class="terminal-body">Example</div>', '<div class="comparison-wrapper"><table></table></div>', '<aside class="sidebar"><nav><a href="/">Home</a></nav></aside>']
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);p=root/'index.html'
            for markup in cases:
                with self.subTest(markup=markup):
                    p.write_text(markup)
                    self.assertTrue(any('Scrollable region' in e for e in page_quality_errors(root,p)))
                    fixed=accessible_scroll_regions(markup);p.write_text(fixed)
                    self.assertEqual([],page_quality_errors(root,p))
                    for attribute in ['tabindex="0"','role="region"','aria-label=']:
                        p.write_text(fixed.replace(attribute, 'data-removed=' if attribute.endswith('=') else '',1))
                        self.assertTrue(any('Scrollable region' in e for e in page_quality_errors(root,p)),attribute)
    def test_mobile_menu_is_built_before_progressive_enhancement(self):
        output=build.generate()
        page=output['docs/quickstart/index.html']
        self.assertIn('class="docs-menu-bar"',page)
        self.assertIn('class="drawer-open" aria-controls="docs-drawer"',page)
        self.assertIn('<dialog class="drawer-dialog" id="docs-drawer"',page)
        self.assertIn('class="mobile-toc"',page)
        self.assertIn('class="mobile-nav"',page)
    def test_low_contrast_mutation_is_rejected(self):
        from website.check import contrast_errors
        css=(build.ROOT/'assets/tokens.css').read_text()
        self.assertEqual([], contrast_errors(css))
        # Match the shipped declarations. Each theme's background gives a 1:1 contrast.
        mutated = re.sub(r'(--muted:\s*)[^;}]+', r'\g<1>var(--bg)', css)
        errors = contrast_errors(mutated)
        for theme in ('dark', 'light'):
            with self.subTest(theme=theme):
                self.assertIn(f'Contrast below 4.5: {theme} muted/bg', errors)
    def test_preview_nested_missing_route_serves_404_with_working_assets(self):
        from http.server import SimpleHTTPRequestHandler,ThreadingHTTPServer
        from threading import Thread
        from urllib.request import urlopen
        from urllib.error import HTTPError
        from website.check import AssetDocument
        output=build.generate()
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            for name,value in output.items():
                p=root/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(value if isinstance(value,bytes) else value.encode())
            class Handler(SimpleHTTPRequestHandler):
                def __init__(self,*args,**kw):super().__init__(*args,directory=str(root),**kw)
                def log_message(self,*args):pass
                def send_error(self,code,message=None,explain=None):
                    if code!=404:return super().send_error(code,message,explain)
                    self.send_response(404);self.send_header('Content-Type','text/html');self.end_headers();self.wfile.write((root/'404.html').read_bytes())
            server=ThreadingHTTPServer(('127.0.0.1',0),Handler);thread=Thread(target=server.serve_forever,daemon=True);thread.start()
            try:
                base='http://127.0.0.1:'+str(server.server_port)
                with self.assertRaises(HTTPError) as failure:urlopen(base+'/docs/reference/does/not/exist/')
                self.assertEqual(404,failure.exception.code);text=failure.exception.read().decode()
                self.assertIn('We couldn’t find that page.',text)
                self.assertIn('id="search-dialog"',text)
                for asset in AssetDocument(text).requests:
                    if asset.startswith('/'):
                        with urlopen(base+asset) as response:self.assertEqual(200,response.status,asset)
            finally:server.shutdown();server.server_close();thread.join()


class Stage3ContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Build the site here instead of reading build/site, which exists only after a
        # local build: the Documentation workflow runs these tests first, on a clean checkout.
        import tempfile
        cls._tmp=tempfile.TemporaryDirectory()
        cls.site=Path(cls._tmp.name)/'site'
        for name,content in build.generate().items():
            target=cls.site/name;target.parent.mkdir(parents=True,exist_ok=True)
            target.write_bytes(content if isinstance(content,bytes) else content.encode('utf-8'))
    @classmethod
    def tearDownClass(cls):cls._tmp.cleanup()
    def setUp(self):
        from website.content import support_records
        self.records=support_records(build.REPO)
        class Renderer:
            def resolve_link(self,*args):return '/docs/reference/'
        self.renderer=Renderer()
    def matrix(self,records=None):return build.support_matrix(self.records if records is None else records,self.renderer)
    def test_T1_every_row_and_note_has_the_source_badge(self):
        from website.check import rendered_records_errors
        html=self.matrix();self.assertEqual([],rendered_records_errors(html,self.records))
        for status in ('works','opt-in','conditional','restart','unverified','note'):
            bad=html.replace('class="badge '+status+'"','class="badge wrong"',1)
            self.assertTrue(any('badge mismatch' in e for e in rendered_records_errors(bad,self.records)),status)
        self.assertTrue(any('badge mismatch' in e for e in rendered_records_errors(html.replace('Reloads</span>','Incorrect</span>',1),self.records)))
    def test_T2_note_omission_duplicate_and_misclassification_fail(self):
        from website.check import rendered_records_errors
        html=self.matrix()
        self.assertEqual({'jpa-retry','jpa-active','jdk-new','messaging-advanced','xml-unsupported-noop','unknown-files','serializer','condition-recheck'},{r['id'] for r in self.records if r['presentation']=='note'})
        self.assertTrue(all((r['presentation']=='note')==(r['status']=='note') for r in self.records))
        from website.check import stage3_contract_errors
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);assets=root/'docs/assets';assets.mkdir(parents=True)
            download=self.records;search=json.loads((self.site/'docs/assets/search-index.json').read_text())
            (assets/'support.json').write_text(json.dumps(download));(assets/'search-index.json').write_text(json.dumps(search))
            self.assertNotIn('Support download coverage/content drift',stage3_contract_errors(build.REPO,root))
            (assets/'support.json').write_text(json.dumps([r for r in download if r['id']!='jdk-new']))
            self.assertIn('Support download coverage/content drift',stage3_contract_errors(build.REPO,root))
            (assets/'search-index.json').write_text(json.dumps([r for r in search if r['url']!='/docs/support-matrix/#jdk-new']))
            self.assertIn('Support search coverage mismatch: jdk-new',stage3_contract_errors(build.REPO,root))
        omitted=re.sub(r'<div class="callout" id="jdk-new".*?</div>','',html,count=1,flags=re.S)
        self.assertNotEqual(html,omitted)
        self.assertTrue(any('coverage mismatch' in e for e in rendered_records_errors(omitted,self.records)))
        duplicate=re.search(r'<tr id="method-body".*?</tr>',html,re.S)[0]
        self.assertTrue(any('coverage mismatch' in e for e in rendered_records_errors(html+duplicate,self.records)))
        bad=html.replace('data-presentation="note"','data-presentation="row"',1)
        self.assertTrue(any('presentation/status mismatch' in e for e in rendered_records_errors(bad,self.records)))
    def test_T3_status_lock_rejects_a_source_change_with_matching_badge(self):
        from website.check import stage3_contract_errors,rendered_records_errors
        import copy
        records=copy.deepcopy(self.records);records[0]['status']='unverified'
        self.assertEqual([],rendered_records_errors(self.matrix(records),records))
        with patch('website.content.support_records',return_value=records):
            self.assertIn('Support status lock drift',stage3_contract_errors(build.REPO,self.site))
    def test_T4_overview_is_derived_and_badge_mutation_fails(self):
        from website.check import rendered_records_errors
        import copy
        html=build.support_summary(self.records,self.renderer)
        self.assertEqual([],rendered_records_errors(html,self.records,True))
        self.assertTrue(rendered_records_errors(html.replace('class="badge works"','class="badge restart"',1),self.records,True))
        records=copy.deepcopy(self.records);records[0]['conditions']='A changed canonical condition.'
        updated=build.support_summary(records,self.renderer)
        self.assertIn('A changed canonical condition.',updated)
        self.assertTrue(any('conditions drift' in e for e in rendered_records_errors(updated,self.records,True)))
    def test_T5_missing_frozen_fragment_fails(self):
        from website.check import stage3_contract_errors
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);target=root/'docs/quickstart/index.html';target.parent.mkdir(parents=True)
            original=(self.site/'docs/quickstart/index.html').read_text()
            self.assertIn('id="optional-command-line-plugin-installation"',original)
            target.write_text(original.replace('id="optional-command-line-plugin-installation"','id="removed-legacy-anchor"'))
            self.assertIn('Missing frozen fragment: docs/quickstart/index.html#optional-command-line-plugin-installation',stage3_contract_errors(build.REPO,root))
    def test_T6_panels_remain_available_without_javascript(self):
        from website.check import quickstart_panel_errors
        html=''.join('<section role="tabpanel" id="panel-'+str(i)+'"><h3>Route</h3><p>Steps</p></section>' for i in range(5))
        self.assertEqual([],quickstart_panel_errors(html))
        for bad in [html.replace('<section','<section hidden',1),html.replace('id="panel-0"','',1),html.replace('<h3>Route</h3>','',1),html.replace('role="tabpanel"','role="group"',1)]:self.assertTrue(quickstart_panel_errors(bad))
    def test_T7_em_dash_in_prose_fails_but_code_is_preserved(self):
        from website.check import rewritten_prose_errors
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);p=root/'docs/site/quickstart.html';p.parent.mkdir(parents=True)
            p.write_text('<p>A sentence.</p><pre><code>code — preserved</code></pre>')
            self.assertEqual([],rewritten_prose_errors(root))
            p.write_text('<p>A sentence — in prose.</p>')
            self.assertTrue(rewritten_prose_errors(root))
            p.write_text('<p>No dash.</p>');q=root/'docs/reload-support.md'
            q.write_text('| ID | Area | Change | Outcome | Conditions | Next action | Reference |\n|---|---|---|---|---|---|---|\n| x | Java | Edit | works | `code — kept` | Check | [Scope](usage.md) |\n')
            self.assertEqual([],rewritten_prose_errors(root))
            q.write_text(q.read_text().replace('`code — kept`','prose — rejected'))
            self.assertTrue(rewritten_prose_errors(root))

class Stage3bContractTest(unittest.TestCase):
    def setUp(self):
        self.records=support_records(build.REPO)
        class Renderer:
            def resolve_link(self,*args):return '/docs/reference/'
        self.renderer=Renderer()
    def test_T8_guide_rows_badges_links_and_unknown_ids(self):
        from website.check import guide_records_errors
        rows=build.guide_rows([r['id'] for r in self.records],self.records,self.renderer)
        assignment={'guide':[r['id'] for r in self.records]}
        rows=rows.replace('>Reloads<','>\n Reloads \n<') # SVG whitespace in delivered badges
        self.assertEqual([],guide_records_errors(self.records,{'guide':rows},assignment))
        for mutation in [rows.replace('class="badge works"','class="badge restart"',1),rows.replace('/docs/support-matrix/#method-body','/docs/support-matrix/#missing',1),rows.replace(self.records[0]['conditions'],'drift',1)]:
            self.assertTrue(guide_records_errors(self.records,{'guide':mutation},assignment))
        with self.assertRaisesRegex(ValueError,'Unknown guide support ID'):build.guide_rows(['absent'],self.records,self.renderer)
    def test_T9_all_locked_records_have_their_assigned_guide(self):
        from website.content import GUIDE_IDS
        from website.check import guide_records_errors
        lock=json.loads((build.REPO/'website/support-status.lock.json').read_text())
        self.assertEqual(93, len(lock))
        self.assertEqual(set(lock), {item for keys in GUIDE_IDS.values() for item in keys})
        self.assertIn('constructor-helper',GUIDE_IDS['spring'])
        pages={name:build.guide_rows(keys,self.records,self.renderer) for name,keys in GUIDE_IDS.items()}
        self.assertEqual([],guide_records_errors(self.records,pages,GUIDE_IDS))
        pages['spring']=pages['spring'].replace('data-guide-id="constructor-helper"','data-omitted="constructor-helper"')
        self.assertTrue(guide_records_errors(self.records,pages,GUIDE_IDS))
    def test_T10_frozen_redirect_fragment_must_exist_on_destination(self):
        from website.check import frozen_fragment_errors
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);(root/'website').mkdir();out=root/'output';(out/'docs/spring').mkdir(parents=True)
            (root/'website/fragments.json').write_text(json.dumps({'docs/messaging/index.html':['kafka']}))
            (root/'website/routes.json').write_text(json.dumps({'/docs/messaging/':{'destination':'/docs/spring/#messaging','fragments':{'kafka':'kafka'}}}))
            p=out/'docs/spring/index.html';p.write_text('<h2 id="kafka">Kafka</h2>')
            self.assertEqual([],frozen_fragment_errors(root,out));p.write_text('<h2>Kafka</h2>')
            self.assertTrue(frozen_fragment_errors(root,out))
            p.write_text('<h2 id="kafka">Kafka</h2>');(root/'website/routes.json').write_text(json.dumps({'/docs/messaging/':{'destination':'/docs/spring/','fragments':{}}}))
            self.assertTrue(frozen_fragment_errors(root,out))
    def test_T11_links_to_folded_guides_are_rejected(self):
        from website.check import stage3b_contract_errors
        with tempfile.TemporaryDirectory() as tmp:
            out=Path(tmp);p=out/'test.html';p.write_text('<a href="/docs/messaging/#kafka">Kafka</a>')
            self.assertTrue(any('Link to folded guide' in e for e in stage3b_contract_errors(build.REPO,out,self.records)))
            p.write_text('<a href="docs/boundaries/#pause">Pause</a>')
            self.assertTrue(any('Link to folded guide' in e for e in stage3b_contract_errors(build.REPO,out,self.records)))
            p.write_text('<a href="/docs/spring/#kafka">Kafka</a>')
            self.assertFalse(any('Link to folded guide' in e for e in stage3b_contract_errors(build.REPO,out,self.records)))
    def test_T12_every_option_is_grouped_exactly_once(self):
        from website.content import OPTION_GROUPS
        from website.check import option_group_errors
        options=[x for values in OPTION_GROUPS.values() for x in values]
        html=''.join('<tr data-option="'+key+'" data-option-group="'+group+'"></tr>' for group,keys in OPTION_GROUPS.items() for key in keys)
        self.assertEqual([],option_group_errors(html,options,OPTION_GROUPS))
        for bad in [html.replace('data-option="hybrisHome"','data-omitted="hybrisHome"',1),html+html,html.replace('data-option-group="Common"','data-option-group="Diagnostics"',1)]:self.assertTrue(option_group_errors(bad,options,OPTION_GROUPS))
        with self.assertRaisesRegex(ValueError,'grouped exactly once'):build.grouped_options([{'name':'unknown'}],None)

class UsageStructureContractTest(unittest.TestCase):
    def setUp(self):
        self.source=(build.REPO/'docs/usage.md').read_text()
        self.renderer=MarkdownRenderer(build.REPO,reference_pages(build.REPO))
        # The real shell supplies the source H1; the Markdown renderer supplies its sections.
        self.html='<h1 id="usage-guide">Usage</h1>'+self.renderer.render('docs/usage.md')
    def test_T13_usage_fragments_keep_duplicate_section_identity(self):
        from website.check import usage_contract_errors,frozen_fragment_errors
        from website.markdown import pinned_usage_headings,usage_heading_blocks
        self.assertEqual([],usage_contract_errors(build.REPO,rendered=self.html))
        blocks=usage_heading_blocks(self.source);pins,_=pinned_usage_headings(build.REPO,'docs/usage.md',self.source)
        setup={b['identity'][-2]:pins[b['line']]['id'] for b in blocks if b['title']=='Setup'}
        self.assertEqual('setup',setup['Option 1: Manual Setup']);self.assertEqual('setup-1',setup['Option 2: IntelliJ Automatic Mode (Recommended)'])
        bad=self.html.replace('id="setup"','id="TEMP"').replace('id="setup-1"','id="setup"').replace('id="TEMP"','id="setup-1"')
        self.assertTrue(any('C1 rendered usage id/identity' in e for e in usage_contract_errors(build.REPO,rendered=bad)))
        frozen=json.loads((build.REPO/'website/fragments.json').read_text())['docs/reference/usage/index.html']
        entries=json.loads((build.REPO/'website/usage-anchors.json').read_text())['headings']
        self.assertTrue({e['id'] for e in entries}.issubset(set(frozen)))
        self.assertTrue({e['id'] for e in entries}.issubset(set(Document(self.html).ids)))
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);(root/'website').mkdir();out=root/'output';p=out/'docs/reference/usage/index.html';p.parent.mkdir(parents=True)
            (root/'website/fragments.json').write_text(json.dumps({'docs/reference/usage/index.html':[e['id'] for e in entries]}))
            (root/'website/routes.json').write_text('{}');p.write_text(self.html)
            self.assertEqual([],frozen_fragment_errors(root,out))
            p.write_text(self.html.replace('id="setup"','id="removed"'))
            self.assertIn('Missing frozen fragment: docs/reference/usage/index.html#setup',frozen_fragment_errors(root,out))
    def test_T14_usage_bodies_and_only_whitelisted_intros_are_preserved(self):
        from website.check import usage_contract_errors
        from website.markdown import usage_heading_blocks
        self.assertEqual([],usage_contract_errors(build.REPO))
        blocks=usage_heading_blocks(self.source);a=next(b for b in blocks if b['identity'][-2:]==['Option 1: Manual Setup','Setup'])
        b=next(b for b in blocks if b['identity'][-2:]==['Option 2: IntelliJ Automatic Mode (Recommended)','Setup'])
        lines=self.source.splitlines(keepends=True);start=a['line']+1
        moved=next(i for i in range(start,a['end']) if lines[i].strip())
        line=lines[moved];bad=lines[:];bad[moved]='';bad[b['line']+1]=line+bad[b['line']+1]
        self.assertEqual(sorted(self.source.splitlines()),sorted(''.join(bad).splitlines()))
        self.assertTrue(any('C1 missing or changed' in e for e in usage_contract_errors(build.REPO,text=''.join(bad))))
        structure=json.loads((build.REPO/'website/usage-structure.json').read_text());intro=structure['groups'][0]['intro']
        self.assertTrue(any('C2 unlisted usage intro' in e for e in usage_contract_errors(build.REPO,text=self.source.replace(intro,intro+'\nUnexpected added sentence.',1))))
        # Tests read only tracked contracts and sources; there is no .collab import or runtime baseline dependency.
    def test_renamed_usage_titles_keep_source_and_unique_published_anchors(self):
        from website.content import heading_ids
        source_ids=heading_ids(build.REPO/'docs/usage.md')
        ids=Document(self.html).ids
        for anchor in ('sap-populator-and-list-merge-directives','project-settings-and-managed-sap-startup',
                       'new-sap-process-definitions','targeted-sap-solr-reindexing','sap-reload-outcomes-and-verification'):
            self.assertIn(anchor,source_ids)
            self.assertEqual(1,ids.count(anchor),anchor)
        self.assertNotIn('&lt;a name=',self.html)

    def test_different_source_alias_inside_pinned_heading_is_retained(self):
        anchor='sap-populator-and-list-merge-directives'
        source=self.source.replace('<a id="'+anchor+'"></a>','<a id="'+anchor+'"></a><a id="different-source-alias"></a>',1)
        original_read=Path.read_text
        def read(path,*args,**kwargs):
            if path.resolve()==(build.REPO/'docs/usage.md').resolve():return source
            return original_read(path,*args,**kwargs)
        with patch.object(Path,'read_text',read):rendered=self.renderer.render('docs/usage.md')
        ids=Document(rendered).ids
        self.assertEqual(1,ids.count(anchor));self.assertEqual(1,ids.count('different-source-alias'))

    def test_T15_usage_groups_own_every_original_manual_section_once(self):
        from website.check import usage_contract_errors
        from website.markdown import usage_heading_blocks
        self.assertEqual([],usage_contract_errors(build.REPO))
        blocks=usage_heading_blocks(self.source);b=next(b for b in blocks if b['title']=='New component classes after startup')
        chunk=b['heading']+b['body'];bad=self.source.replace(chunk,'',1)
        self.assertTrue(any('C3 usage membership' in e for e in usage_contract_errors(build.REPO,text=bad)))
        # Move a complete frozen section into another group: all body hashes survive, C3 must reject it.
        target='## Spring messaging\n';bad=self.source.replace(chunk,'',1).replace(target,chunk+target,1)
        self.assertTrue(any('C3 usage membership' in e for e in usage_contract_errors(build.REPO,text=bad)))


class MarketingContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from website.content import marketing_claims
        cls.repo=Path(__file__).resolve().parents[1]
        cls.output=build.generate()
        cls.home=cls.output['index.html'];cls.compare=cls.output['compare/index.html']
        cls.values=marketing_claims(cls.repo)
        cls.tr=turkish_catalog(cls.repo, cls.values)
    def test_T16_claim_source_and_rendered_mismatch_and_literal(self):
        from website.content import marketing_claims
        from website.check import marketing_render_errors
        import shutil
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            for n in ('website/claims.json','gradle.properties','build.gradle.kts','docs/installation.md','docs/sap-commerce-live-tests.md'):
                target=root/n;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(self.repo/n,target)
            target=root/'docs/sap-commerce-live-tests.md';target.write_text(target.read_text().replace('**65 scenarios','**66 scenarios'))
            with self.assertRaisesRegex(ValueError,'claim mismatch'):marketing_claims(root)
        self.assertIn('Rendered scenario claim mismatch',marketing_render_errors(self.repo,self.home.replace('defines 65 required','defines 66 required'),self.compare,self.tr))
        # The source guard is exercised through the real checker in an isolated source fixture.
        from website.check import marketing_contract_errors
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            shutil.copytree(self.repo/'website',root/'website',ignore=shutil.ignore_patterns('static','__pycache__'))
            shutil.copytree(self.repo/'docs',root/'docs');shutil.copy2(self.repo/'README.md',root/'README.md')
            for n in ('gradle.properties','build.gradle.kts'):shutil.copy2(self.repo/n,root/n)
            (root/'website/static/compare').mkdir(parents=True)
            (root/'website/static/index.html').write_text('64 required scenarios')
            (root/'website/static/compare/index.html').write_text('')
            self.assertIn('Hard-coded marketing claim',marketing_contract_errors(root,root/'absent'))
    def test_T17_comparison_provenance_contract_and_shared_cells(self):
        import copy
        from website.check import comparison_model_errors,marketing_render_errors
        model=json.loads((self.repo/'website/compare.json').read_text())
        self.assertEqual([],comparison_model_errors(self.repo))
        def mutated(fn):
            candidate=copy.deepcopy(model);fn(candidate);self.assertTrue(comparison_model_errors(self.repo,candidate))
        mutated(lambda m:m['rows'][1]['cells']['jrebel'].update(source={}))
        mutated(lambda m:m['rows'][0]['cells']['jrebel'].update(text='Free',verdict='yes'))
        mutated(lambda m:m['rows'][2]['cells']['reclazz'].update(verdict='yes'))
        mutated(lambda m:m['rows'][2]['cells']['reclazz']['source'].update(record='missing-record'))
        mutated(lambda m:m['sources']['jr-price'].update(url='https://example.com/unsupported'))
        for index,product in ((0,'reclazz'),(10,'jrebel'),(2,'devtools')):
            candidate=copy.deepcopy(model)
            candidate['rows'][index]['cells'][product]['source']={'measured':{'result':'synthetic'}}
            self.assertIn('Measured comparison sources are not allowed',comparison_model_errors(self.repo,candidate))
            # Building cannot publish a measured cell even when the checker is skipped.
            from website.content import comparison_table
            from unittest.mock import patch
            with patch('website.content.json.loads',return_value=candidate):
                with self.assertRaisesRegex(ValueError,'Measured comparison sources are not allowed'):
                    comparison_table(self.repo,type('Renderer',(),{'resolve_link':lambda self,*args:'/docs/'})(),self.values)
        mutated(lambda m:m.update(publish_measured=False))
        mutated(lambda m:m['sources']['jr-price'].update(local='/Users/example/private'))
        # The independent frozen contract must not become a hidden publication channel.
        import shutil
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);(root/'website').mkdir()
            shutil.copytree(self.repo/'docs',root/'docs');shutil.copy2(self.repo/'README.md',root/'README.md')
            contract=json.loads((self.repo/'website/compare-contract.json').read_text());contract['private_note']='/Users/example/private'
            (root/'website/compare-contract.json').write_text(json.dumps(contract))
            self.assertIn('Private or hidden comparison payload',comparison_model_errors(root,model))

        self.assertEqual([],marketing_render_errors(self.repo,self.home,self.compare,self.tr))
        self.assertIn('Home/full comparison mismatch',marketing_render_errors(self.repo,self.home.replace('Commercial; price by quote','Invented price'),self.compare,self.tr))
        self.assertIn('Measured comparison content is not allowed',marketing_render_errors(self.repo,self.home,self.compare+'<p class="measured-note">Synthetic result</p>',self.tr))
    def test_T18_translation_keys_are_complete_without_orphans(self):
        from website.check import marketing_render_errors
        tr=dict(self.tr);tr.pop('hero.title')
        self.assertIn('English/Turkish key mismatch',marketing_render_errors(self.repo,self.home,self.compare,tr))
        tr=dict(self.tr);tr['unused']='Orphan'
        self.assertIn('English/Turkish key mismatch',marketing_render_errors(self.repo,self.home,self.compare,tr))
    def test_T19_visible_FAQ_matches_structured_data(self):
        from website.check import marketing_render_errors
        changed=self.home.replace('What does it change in my project?</summary>','Changed question?</summary>')
        self.assertNotEqual(changed,self.home)
        self.assertIn('Visible FAQ differs from JSON-LD',marketing_render_errors(self.repo,changed,self.compare,self.tr))
        no_schema=re.sub(r'<script type="application/ld\+json">[^<]*FAQPage.*?</script>','',self.home,flags=re.S)
        self.assertIn('Missing or duplicate FAQ schema',marketing_render_errors(self.repo,no_schema,self.compare,self.tr))
    def test_T20_home_badges_follow_the_six_source_records(self):
        from website.check import marketing_render_errors
        statuses=re.findall(r'data-support-status="([a-z-]+)"',self.home)
        self.assertTrue(statuses)
        flipped='conditional' if statuses[0]!='conditional' else 'works'
        changed=self.home.replace('data-support-status="'+statuses[0]+'"','data-support-status="'+flipped+'"',1)
        self.assertIn('Home card status mismatch',marketing_render_errors(self.repo,changed,self.compare,self.tr))
    def test_T21_home_and_compare_frozen_fragments_resolve(self):
        from website.check import Document,frozen_fragment_errors
        import shutil
        frozen=json.loads((self.repo/'website/fragments.json').read_text())
        for name in ('index.html','compare/index.html'):
            self.assertFalse(set(frozen[name])-set(Document(self.output[name]).ids))
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);(root/'website').mkdir();(root/'website/fragments.json').write_text(json.dumps({'index.html':frozen['index.html']}))
            out=root/'out';out.mkdir();(out/'index.html').write_text(self.home.replace('id="sap-comparison"','id="removed"'))
            self.assertTrue(frozen_fragment_errors(root,out))

if __name__=='__main__':unittest.main(verbosity=2)
