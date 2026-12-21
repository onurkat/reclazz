"""Prepare a public IndexNow batch before Pages replaces the previous build."""
import hashlib
import json
from pathlib import Path
import re
import urllib.error
import urllib.request
from urllib.parse import urlsplit

from website.languages import ORIGIN

KEY = '4ea98cb35d5de31b8855abb888c7c97b'
MANIFEST = 'docs/assets/build-manifest.json'


def fingerprint(document, revision):
    """Compare rendered content without the shared navigation, CSS or pinned revision."""
    parts = re.findall(r'<title>.*?</title>|<meta name="description"[^>]*>|'
                       r'<script type="application/ld\+json">.*?</script>|<main\b.*?</main>',
                       document, re.S)
    source = 'https://github.com/onurkat/reclazz/blob/'
    stable = '\n'.join(parts).replace(source + revision + '/', source)
    return hashlib.sha256(stable.encode('utf-8')).hexdigest()


def payload(current, previous):
    # Only the checked build supplies URLs. The live copy is used for comparison only.
    changed = sorted(url for url, digest in current.items() if previous.get(url) != digest)
    if not changed:
        return None
    return {'host': urlsplit(ORIGIN).hostname, 'key': KEY, 'keyLocation': f'{ORIGIN}/{KEY}.txt',
            'urlList': changed}


def previous_pages():
    request = urllib.request.Request(f'{ORIGIN}/{MANIFEST}', headers={'Cache-Control': 'no-cache'})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.load(response).get('indexnow', {})
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return {}
        raise


if __name__ == '__main__':
    current = json.loads((Path('build/site') / MANIFEST).read_text())['indexnow']
    batch = payload(current, previous_pages())
    if batch:
        print('payload=' + json.dumps(batch, separators=(',', ':')))
