#!/usr/bin/env python3
"""Check home layouts and localized product demos in Chrome. Run after build-docs-site.py."""
import argparse
import functools
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from threading import Thread

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from website.languages import LANGUAGES

PROBE = b"""<!doctype html><title>Home layout check</title><pre id="result">pending</pre>
<script>
const languages = __LANGUAGES__;
const home = lang => lang === 'en' ? '/' : '/' + lang + '/';
const setup = lang => lang === 'tr' ? '/tr/baslangic/' : home(lang) + 'get-started/';
const visible = el => el && el.checkVisibility({opacityProperty: true, visibilityProperty: true});

function checkPicker(doc, lang, path, destination) {
  const root = doc.documentElement;
  const where = path + ' at ' + root.clientWidth;
  if (root.lang !== lang || doc.location.pathname !== path) throw new Error('Wrong language at ' + where);
  const picker = doc.querySelector('details.language-picker');
  const trigger = picker && picker.querySelector('summary');
  const nav = picker && picker.querySelector('nav');
  if (!visible(trigger) || !nav || picker.open) throw new Error('Missing or open language menu ' + where);
  trigger.click();
  const links = [...nav.querySelectorAll('a.site-language')];
  if (!picker.open || !visible(nav) || links.length !== languages.length) {
    throw new Error('Incomplete language menu ' + where);
  }
  for (const [i, code] of languages.entries()) {
    const link = links[i];
    const current = link.getAttribute('aria-current');
    if (!visible(link) || link.lang !== code || link.getAttribute('hreflang') !== code ||
        link.origin !== location.origin || link.pathname + link.hash !== destination(code) ||
        (link.hash && (link.hasAttribute('data-shared-sections') || link.querySelector('small'))) ||
        current !== (code === lang ? 'true' : null)) {
      throw new Error('Wrong language link for ' + code + ' on ' + where);
    }
  }
  const bounds = nav.getBoundingClientRect();
  if (bounds.left < -1 || bounds.right > root.clientWidth + 1 ||
      nav.scrollWidth > nav.clientWidth + 1 || root.scrollWidth > root.clientWidth + 1) {
    throw new Error('Language menu overflows ' + where);
  }
  const last = links[links.length - 1];
  last.focus();
  if (doc.activeElement !== last) throw new Error('Cannot focus language link ' + where);
  last.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true}));
  if (picker.open || doc.activeElement !== trigger) throw new Error('Language menu Escape failed ' + where);
}

async function check(width, locales) {
  const frame = document.createElement('iframe');
  // Keep focusing a step from scrolling the test page or autoplaying the films.
  frame.style.cssText = 'position:fixed;left:-4000px;border:0;height:900px;width:' + width + 'px';
  document.body.append(frame);
  for (const [index, lang] of locales.entries()) {
    const path = home(lang);
    localStorage.setItem('reclazz-lang', lang === 'en' ? 'tr' : 'en');
    const loaded = new Promise(resolve => frame.onload = resolve);
    document.getElementById('result').textContent = 'load ' + path + ' at ' + frame.style.width;
    if (index === 0) {
      frame.src = path + '#faq-project-files';
    } else {
      // Follow each language link with the FAQ answer open.
      const picker = frame.contentDocument.querySelector('details.language-picker');
      picker.querySelector('summary').click();
      picker.querySelector('nav a.site-language[lang="' + lang + '"]').click();
    }
    await loaded;
    const doc = frame.contentDocument;
    await doc.fonts.ready;
    if (doc.documentElement.scrollWidth > doc.documentElement.clientWidth) throw new Error('Horizontal overflow at ' + path + width);
    if (width === 1366) {
      const labels = doc.querySelectorAll('.site-header .header-links a, .site-header .header-install');
      if (!labels.length) throw new Error('Missing header links at ' + path);
      const range = doc.createRange();
      for (const item of labels) {
        // Ignore the separate SVG icon after the label.
        range.selectNodeContents(item.firstChild);
        if (!visible(item) || new Set([...range.getClientRects()].map(r => Math.round(r.top))).size !== 1) {
          throw new Error('Wrapped or hidden header at ' + path + ' 1366px: ' + item.textContent.trim());
        }
      }
    }
    // Inspect every example before interacting with the page. Films below the fold
    // should have distinct visible boxes without first selecting a tab.
    const boxes = [];
    let previousRow;
    for (const key of ['java', 'bo', 'sf', 'items']) {
      const demo = doc.getElementById('example-' + key);
      const video = demo && demo.querySelector('video');
      const toggle = demo && demo.querySelector('button.film-toggle');
      const where = path + '#example-' + key + ' at ' + width;
      if (!visible(video) ||
          video.closest('[hidden], [inert], [aria-hidden=true], [role=tabpanel]')) {
        throw new Error('Hidden or missing example ' + where);
      }
      if (!visible(toggle) || toggle.disabled || toggle.tabIndex < 0 || toggle.dataset.for !== video.id ||
          !toggle.dataset.playing || toggle.offsetWidth < 44 || toggle.offsetHeight < 44) throw new Error('Broken control ' + where);
      const box = video.getBoundingClientRect();
      if (!box.width || !box.height || box.left < -1 || box.right > doc.documentElement.clientWidth + 1 ||
          boxes.some(r => r.left < box.right && box.left < r.right && r.top < box.bottom && box.top < r.bottom)) {
        throw new Error('Clipped or overlapping example ' + where);
      }
      boxes.push(box);
      if (key === 'java') {
        if (!video.dataset.src || video.getAttribute('src') !== video.dataset.src) throw new Error('Hero source missing ' + where);
        const preloads = [...doc.querySelectorAll('link[rel=preload][as=image]')].filter(
          link => frame.contentWindow.matchMedia(link.media).matches);
        const poster = width <= 600 ? video.dataset.mobilePoster : video.dataset.poster;
        if (preloads.length !== 1 || preloads[0].href !== video.poster || video.getAttribute('poster') !== poster) {
          throw new Error('Preload and poster do not match ' + where);
        }
        const hero = doc.querySelector('.hero-grid').getBoundingClientRect();
        const copy = doc.querySelector('.hero-copy').getBoundingClientRect();
        if (width > 900 && (box.width < hero.width * .50 || box.left < copy.right - 1)) {
          throw new Error('Expected a large hero video on the right ' + where);
        }
        continue;
      }
      const row = demo.getBoundingClientRect();
      const heading = demo.querySelector('h2');
      const caption = demo.querySelector('figcaption');
      if (!visible(heading) || !visible(caption) || !heading.textContent.trim() || !caption.textContent.trim()) {
        throw new Error('Missing example text ' + where);
      }
      if (!row.width || !row.height || (previousRow && row.top < previousRow.bottom - 1)) {
        throw new Error('Expected separate rows in Backoffice, storefront, items.xml order ' + where);
      }
      previousRow = row;
      const text = [heading.getBoundingClientRect(), caption.getBoundingClientRect()];
      if (width <= 900) {
        if (Math.abs(box.left - row.left) > 1 || Math.abs(box.right - row.right) > 1 ||
            text.some(r => r.top < box.bottom - 1 && r.bottom > box.top + 1)) {
          throw new Error('Expected a single column and full-width video ' + where);
        }
      } else {
        const videoLeft = key !== 'sf';
        if (box.width < row.width * .55 ||
            text.some(r => videoLeft ? r.left < box.right - 1 : r.right > box.left + 1) ||
            text.every(r => r.bottom <= box.top || r.top >= box.bottom)) {
          throw new Error('Expected video on the ' + (videoLeft ? 'left' : 'right') +
                          ' at least 55% wide beside the text ' + where);
        }
      }
    }
    const question = doc.getElementById('faq-project-files');
    if (doc.location.hash !== '#faq-project-files' || !question || !question.closest('details').open) {
      throw new Error('FAQ deep link failed ' + path);
    }
    doc.documentElement.style.scrollBehavior = 'auto';
    checkPicker(doc, lang, path, home);
    document.getElementById('result').textContent = 'steps ' + path + ' at ' + width;
    const steps = doc.querySelectorAll('.hv-steps [role=tab]');
    if (steps.length !== 3) throw new Error('Missing setup steps at ' + path);
    // The test iframe is positioned offscreen. Request the lazy preview explicitly
    // so image decoding tests the selected source without depending on a scroll.
    doc.getElementById('setup-img').loading = 'eager';
    const key = width <= 900 ? 'ArrowDown' : 'ArrowRight';
    steps[0].dispatchEvent(new KeyboardEvent('keydown', {key}));
    if (doc.activeElement !== steps[1] || steps[1].getAttribute('aria-selected') !== 'true' ||
        doc.getElementById('setup-img').getAttribute('src') !== steps[1].dataset.img) {
      throw new Error('Setup keyboard navigation at ' + path + width);
    }
    const preview = doc.getElementById('setup-img');
    if (!preview.complete) await new Promise((resolve, reject) => {
      preview.onload = resolve;
      preview.onerror = () => reject(new Error('Setup image failed ' + path));
    });
    if (!preview.naturalWidth || preview.currentSrc !== preview.src) throw new Error('Wrong setup preview ' + path);
    const range = doc.createRange();
    range.selectNodeContents(doc.querySelector('.hero-copy h1 span'));
    const lines = new Set([...range.getClientRects()].map(r => Math.round(r.top))).size;
    const maxLines = lang === 'en' || lang === 'tr' ? 3 : 4;
    if (lines < 1 || lines > maxLines) throw new Error(lang + ' at ' + width + 'px: ' + lines + ' lines');
  }
  frame.remove();
}
async function checkSearch(path, query, id, guideRow = false) {
  const frame = document.createElement('iframe');
  frame.style.cssText = 'border:0;height:844px;width:320px';
  const loaded = new Promise(resolve => frame.onload = resolve);
  frame.src = path;
  document.body.append(frame);
  await loaded;
  const doc = frame.contentDocument;
  if (path.startsWith('/docs/')) checkPicker(doc, 'en', path, code => code === 'en' ? path : home(code));
  const dialog = doc.getElementById('search-dialog');
  const opener = doc.getElementById('search-open');
  const input = doc.getElementById('docs-search');
  async function closeWith(element) {
    let closed = false;
    dialog.addEventListener('close', () => { closed = true; }, {once: true});
    element.click();
    if (dialog.open) throw new Error('Search dialog did not close');
    // Let Chrome dispatch close on the next frame before virtual time jumps to the end.
    while (!closed) await scheduler.yield();
  }
  async function search(term) {
    input.value = term;
    const ready = new Promise(resolve => {
      const observer = new MutationObserver(() => { observer.disconnect(); resolve(); });
      observer.observe(doc.getElementById('search-results'), {childList: true});
    });
    if (!dialog.open) opener.click();
    else input.dispatchEvent(new Event('input'));
    await ready;
    return [...doc.querySelectorAll('.search-result')].map(link => link.getAttribute('href'));
  }
  if (path === '/docs/spring/' && (await search('spring'))[0] !== path) throw new Error('Spring guide not ranked first');
  if (path === setup('de')) {
    for (const term of ['Neustart', 'Einrichtung']) {
      const hits = await search(term);
      if (!hits.some(url => url.startsWith('/de/'))) throw new Error('Missing German results for ' + term);
    }
    const empty = await search('zzznomatchzzz');
    if (empty.length || !doc.getElementById('search-status').textContent.includes('restart')) {
      throw new Error('Missing English search hint in German');
    }
  }
  await search(query);
  const link = doc.querySelector('.search-result[href="' + path + '#' + id + '"]');
  if (!link) throw new Error('Missing search result for ' + query);
  if (guideRow) {
    // Fixture only. The published Spring result points to the heading.
    const row = doc.querySelector('tr[data-guide-id="' + id + '"]');
    id = 'fixture-guide-row';
    row.id = id;
    link.hash = id;
  }
  const target = doc.getElementById(id);
  await closeWith(link);
  if (doc.location.hash !== '#' + id || target.getAttribute('tabindex') !== '-1' || doc.activeElement !== target) {
    throw new Error('Same-page search lost focus at ' + path + '#' + id);
  }
  target.dispatchEvent(new KeyboardEvent('keydown', {key: 'k', ctrlKey: true, bubbles: true, cancelable: true}));
  if (!dialog.open || doc.activeElement !== input) throw new Error('Search shortcut did not focus the input');
  await closeWith(doc.getElementById('search-close'));
  if (doc.activeElement !== opener) throw new Error('Search did not restore focus to its button');
  frame.remove();
}
async function checkMedia() {
  const frame = document.createElement('iframe');
  frame.style.cssText = 'border:0;height:844px;width:390px';
  document.body.append(frame);
  const hybris = code => home(code) + 'hybris-hot-reload/';
  const sap = code => code === 'en' ? '/docs/sap-commerce/' : code === 'tr' ? '/tr/sap-commerce-kurulum/' : setup(code) + '#sap-commerce';
  for (const [lang, destination] of [['tr', sap], ...languages.map(code => [code, hybris]),
                                     ...languages.map(code => [code, setup])]) {
    const path = destination(lang);
    const loaded = new Promise(resolve => frame.onload = resolve);
    frame.src = destination === sap ? path + '#ilk-deneme' : path;
    document.getElementById('result').textContent = 'load ' + path + ' at ' + frame.style.width;
    await loaded;
    const doc = frame.contentDocument;
    await doc.fonts.ready;
    checkPicker(doc, lang, path, destination);
    if (destination === hybris) {
      const install = doc.querySelector('main .guide-section ol li:first-child a');
      if (install?.getAttribute('href') !== setup(lang) + '#sap-commerce') {
        throw new Error('Wrong SAP Commerce installation link at ' + path);
      }
      const toggle = doc.querySelector('.film-toggle');
      if (!toggle || !toggle.dataset.playing || toggle.offsetWidth < 44 || toggle.offsetHeight < 44) throw new Error('Broken video control at ' + path);
    } else {
      if (destination === setup && !doc.getElementById('sap-commerce')) {
        throw new Error('Missing SAP Commerce setup section at ' + path);
      }
      const links = doc.querySelectorAll('a:has(> .wizard-picture)');
      if (!links.length) throw new Error('No setup images at ' + path);
      for (const theme of ['dark','light']) {
        doc.documentElement.dataset.theme = theme;
        await Promise.resolve();
        for (const link of links) {
          if (!link.href.endsWith('-' + theme + '.webp')) throw new Error('Wrong full-size image at ' + path);
        }
      }
    }
    if (destination === sap) {
      if (!doc.getElementById('ilk-deneme')) throw new Error('Missing source setup section');
      // The Turkish document has its own section IDs. English links to localized setup.
      for (const code of ['en', 'de']) {
        const next = new Promise(resolve => frame.onload = resolve);
        const picker = frame.contentDocument.querySelector('details.language-picker');
        picker.querySelector('summary').click();
        picker.querySelector('a[lang="' + code + '"]').click();
        await next;
        const target = frame.contentDocument;
        const {pathname, hash} = target.location;
        if (pathname + hash !== sap(code) || (hash && !target.getElementById(hash.slice(1)))) {
          throw new Error('Wrong SAP Commerce language destination ' + pathname + hash);
        }
        if (code === 'en') checkPicker(target, code, pathname, sap);
      }
    }
  }
  frame.remove();
}
(async () => {
  const result = document.getElementById('result');
  try {
    await checkMedia();
    for (const width of [360, 900, 901, 1920]) await check(width, languages);
    for (const width of [320, 390, 1024, 1280, 1440, 1600, 2560]) await check(width, ['en']);
    await check(1366, ['en', 'fr', 'ru', 'uk']);
    result.textContent = 'Checking search focus';
    await checkSearch('/docs/support-matrix/', 'items.xml', 'items');
    await checkSearch('/docs/spring/', 'Kafka', 'kafka', true);
    await checkSearch(setup('de'), 'Einstellungen', 'settings');
    result.textContent = 'PASS';
  } catch (e) { result.textContent = String(e); }
})();
</script>""".replace(b'__LANGUAGES__', json.dumps(list(LANGUAGES)).encode('ascii'))


class Site(SimpleHTTPRequestHandler):
    def do_GET(self):
        if self.path != '/__home_layout__':
            return super().do_GET()
        self.send_response(200)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.end_headers()
        self.wfile.write(PROBE)

    def log_message(self, format, *args):
        pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--site', type=Path, default=Path('build/site'))
    parser.add_argument('--browser', default=shutil.which('google-chrome') or shutil.which('chromium'))
    args = parser.parse_args()
    if not args.browser or not (args.site / 'index.html').is_file():
        parser.error('Supply a Chrome executable and a built site')
    handler = functools.partial(Site, directory=str(args.site.resolve()))
    with ThreadingHTTPServer(('127.0.0.1', 0), handler) as server, tempfile.TemporaryDirectory() as profile:
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            result = subprocess.run([args.browser, '--headless', '--disable-background-networking',
                                     '--no-first-run', '--user-data-dir=' + profile, '--dump-dom',
                                     '--virtual-time-budget=120000', f'http://127.0.0.1:{server.server_port}/__home_layout__'],
                                    capture_output=True, text=True, timeout=240, check=True)
        finally:
            server.shutdown()
    output = result.stdout.partition('<pre id="result">')[2].partition('</pre>')[0]
    if output != 'PASS':
        raise SystemExit('Site layout check failed: ' + (output or 'missing result'))
    print(f'PASS: {len(LANGUAGES)} languages at four widths, English at twelve, single-line headers at 1366px, navigation, demos, SAP Commerce setup and search focus')


if __name__ == '__main__':
    main()
