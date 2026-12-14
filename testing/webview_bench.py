"""Run against a dedicated AikoQA emulator with the APK already installed."""

import argparse
import json
import re
import statistics
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from urllib.parse import urlsplit


PACKAGE = 'app.aikobrowser'
PORT = 18769
ART = Path(__file__).resolve().parents[1] / 'docs' / 'art'
IMAGES = {path.name: path.read_bytes() for path in ART.glob('*.webp')}
POSTS = ''.join(
    f'<article><h2>Travel journal · {index + 1}</h2>'
    '<p>The last train leaves at dusk. From the window the road follows '
    'the river, past the old station and up into the hills.</p></article>'
    for index in range(120)
)
PAGE = '''<!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Aiko travel journal</title>
<style>body{margin:16px;font:18px/1.5 sans-serif}img{width:32%;height:100px;object-fit:cover}
article{border-bottom:1px solid #ccc}h2{font-size:21px}</style>
<a href="article">Open journal</a><h1>Notes from the train</h1>
<img src="/night-train.webp"><img src="/window-seat.webp"><img src="/signal-room.webp">
''' + POSTS + '''<script>
const article = location.pathname.endsWith('/article');
const report = data => fetch(location.pathname, {method: 'POST', body: JSON.stringify(data)});
addEventListener('load', async () => {
    await new Promise(resolve => setTimeout(resolve, 500));
    const paint = performance.getEntriesByName('first-contentful-paint')[0];
    const navigation = performance.getEntriesByType('navigation')[0];
    const loaded = Array.from(document.images).filter(image => image.naturalWidth).length;
    const images = performance.getEntriesByType('resource').filter(entry => entry.initiatorType === 'img');
    const metrics = {
        fcp: paint?.startTime, load: navigation.loadEventEnd, loaded,
        ttfb: navigation.responseStart, imageEnd: Math.max(...images.map(entry => entry.responseEnd))
    };
    if (article) {
        metrics.link = performance.timeOrigin + paint?.startTime - Number(sessionStorage.clickTime);
        addEventListener('touchstart', event => {
            const start = event.timeStamp;
            addEventListener('scroll', () => report({scroll: performance.now() - start, top: scrollY}),
                {once: true, passive: true});
        }, {once: true, passive: true});
    }
    await report(metrics);
    if (!article) {
        sessionStorage.clickTime = performance.timeOrigin + performance.now();
        document.querySelector('a').click();
    }
});
</script>'''


class Journal(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        path = urlsplit(self.path).path
        if path[1:] in IMAGES:
            content, mime = IMAGES[path[1:]], 'image/webp'
        elif re.fullmatch(r'/\d+/(index|article)', path):
            content, mime = PAGE.encode(), 'text/html; charset=utf-8'
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header('Content-Type', mime)
        self.send_header('Content-Length', str(len(content)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(content)

    def do_POST(self):
        if not re.fullmatch(r'/\d+/(index|article)', self.path):
            self.send_error(404)
            return
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        self.server.reports.put((self.path, data))
        self.send_response(204)
        self.end_headers()


def number(output, field):
    match = re.search(r'^\s*' + re.escape(field) + r':\s*(\d+)', output, re.MULTILINE)
    if not match:
        raise ValueError(f'Missing {field} in {output[:600]}')
    return int(match[1])


def measure(shell, reports, run):
    prefix = f'/{run}/'

    def receive(page):
        path, data = reports.get(timeout=15)
        if path != prefix + page:
            raise ValueError(f'Unexpected report from {path}, expected {prefix}{page}')
        return data

    shell('am', 'force-stop', PACKAGE)
    time.sleep(0.7)
    launch = shell('am', 'start', '-W', '-n', PACKAGE + '/.MainActivity',
                   '-a', 'android.intent.action.VIEW', '-d', f'http://10.0.2.2:{PORT}{prefix}index')
    result = {'activity_ms': number(launch, 'TotalTime')}
    for page in ('index', 'article'):
        timing = receive(page)
        if timing['loaded'] != 3 or not all(timing.get(key) for key in ('fcp', 'load', 'ttfb', 'imageEnd')):
            raise ValueError(f'Incomplete {page} timing: {timing}')
        for key in ('ttfb', 'fcp', 'imageEnd', 'load'):
            result[f'{page}_{key}_ms'] = round(timing[key], 2)
    if not timing['link'] or timing['link'] < timing['fcp']:
        raise ValueError(f'Invalid navigation timing: {timing}')
    result['link_fcp_ms'] = round(timing['link'], 2)
    shell('dumpsys', 'gfxinfo', PACKAGE, 'reset')
    for _ in range(4):
        shell('input', 'swipe', '270', '850', '270', '250', '180')
        time.sleep(0.35)
    graphics = shell('dumpsys', 'gfxinfo', PACKAGE)
    gesture = receive('article')
    if gesture['top'] <= 0 or gesture['scroll'] < 0:
        raise ValueError(f'Invalid scroll: {gesture}')
    result['touch_scroll_ms'] = round(gesture['scroll'], 2)
    result['frames'] = number(graphics, 'Total frames rendered')
    result['janky'] = number(graphics, 'Janky frames')
    result['jank_pct'] = round(100 * result['janky'] / result['frames'], 2)
    result['frame_p95_ms'] = number(graphics, '95th percentile')
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--runs', type=int, default=7)
    args = parser.parse_args()
    if args.runs < 1:
        parser.error('Provide a positive run count')

    def shell(*command):
        return subprocess.check_output(
            [args.adb, '-P', '5038', '-s', 'emulator-5568', 'shell', *command],
            text=True, encoding='utf-8', timeout=30)

    if shell('getprop', 'ro.boot.qemu.avd_name').strip() != 'AikoQA':
        raise RuntimeError('Expected isolated AikoQA on emulator-5568, port 5038')
    if '540x1080' not in shell('wm', 'size'):
        raise RuntimeError('Expected a 540x1080 display for the swipe coordinates')
    with ThreadingHTTPServer(('127.0.0.1', PORT), Journal) as server:
        server.reports = Queue()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            samples = []
            for run in range(args.runs + 1):
                result = measure(shell, server.reports, run)
                print(json.dumps({'run': run, **result}), flush=True)
                if run:
                    samples.append(result)
        finally:
            server.shutdown()
    for key in samples[0]:
        values = [sample[key] for sample in samples]
        print(f'{key} median={statistics.median(values)} min={min(values)} max={max(values)}')


if __name__ == '__main__':
    main()
