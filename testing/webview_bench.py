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
    await new Promise(resolve => setTimeout(resolve, WAIT_MS));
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
            content, mime = self.server.page, 'text/html; charset=utf-8'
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


def frame_metrics(graphics):
    frames = number(graphics, 'Total frames rendered')
    janky = number(graphics, 'Janky frames')
    if not frames:
        raise ValueError('No frames rendered during scroll')
    metrics = {'frames': frames, 'janky': janky, 'jank_pct': round(100 * janky / frames, 2),
               'frame_p95_ms': number(graphics, '95th percentile')}
    for key, field in (('slow_ui', 'Number Slow UI thread'), ('slow_draw', 'Number Slow issue draw commands'),
                       ('missed_vsync', 'Number Missed Vsync')):
        if field in graphics:
            metrics[key] = number(graphics, field)
    return metrics


def measure(shell, reports, run, origin, wait_ms):
    prefix = f'/{time.time_ns()}/'

    def receive(page):
        path, data = reports.get(timeout=15 + wait_ms / 1000)
        if path != prefix + page:
            raise ValueError(f'Run {run}: unexpected report from {path}, expected {prefix}{page}. '
                             'Check the 64-tab limit on AikoQA before retrying.')
        return data

    shell('am', 'force-stop', PACKAGE)
    time.sleep(0.7)
    launch = shell('am', 'start', '-W', '-n', PACKAGE + '/.MainActivity',
                   '-a', 'android.intent.action.VIEW', '-d', f'{origin}{prefix}index')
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
    result.update(frame_metrics(graphics))
    return result


def measure_reverse(shell, adb, run, screenshots):
    def capture(phase):
        png = subprocess.check_output([*adb, 'exec-out', 'screencap', '-p'], timeout=30)
        (screenshots / f'{run}-{phase}.png').write_bytes(png)

    time.sleep(1)
    if screenshots:
        capture('before')
    shell('dumpsys', 'gfxinfo', PACKAGE, 'reset')
    shell('input', 'swipe', '270', '250', '270', '850', '180')
    time.sleep(0.45)
    metrics = frame_metrics(shell('dumpsys', 'gfxinfo', PACKAGE))
    if screenshots:
        capture('after')
        time.sleep(3)
        capture('settled')
    return {f'reverse_{key}': value for key, value in metrics.items()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--runs', type=int, default=7)
    parser.add_argument('--reverse', action='store_true', help='Use adb reverse to reach 127.0.0.1:18769')
    parser.add_argument('--wait-ms', type=int, default=500, help='Delay after each page load (default 500 ms)')
    parser.add_argument('--scenario', choices=('forward', 'reverse'), default='forward',
                        help='Optionally measure a separate reverse swipe after the four forward swipes')
    parser.add_argument('--screenshots', type=Path, help='Save before, after and settled reverse swipe screenshots')
    args = parser.parse_args()
    if args.runs < 1:
        parser.error('Provide a positive run count')
    if args.wait_ms < 0:
        parser.error('Provide a non-negative wait time')
    if args.screenshots and args.scenario != 'reverse':
        parser.error('--screenshots requires --scenario reverse')

    adb = [args.adb, '-P', '5038', '-s', 'emulator-5568']

    def shell(*command):
        return subprocess.check_output([*adb, 'shell', *command], text=True, encoding='utf-8', timeout=30)

    if shell('getprop', 'ro.boot.qemu.avd_name').strip() != 'AikoQA':
        raise RuntimeError('Expected isolated AikoQA on emulator-5568, port 5038')
    if '540x1080' not in shell('wm', 'size'):
        raise RuntimeError('Expected a 540x1080 display for the swipe coordinates')
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    host = '127.0.0.1' if args.reverse else '10.0.2.2'
    origin = f'http://{host}:{PORT}'
    settings = {'channel': 'adb-reverse' if args.reverse else 'emulator', 'origin': origin,
                'wait_ms': args.wait_ms, 'scenario': args.scenario}
    endpoint = f'tcp:{PORT}'
    created = False
    with ThreadingHTTPServer(('127.0.0.1', PORT), Journal) as server:
        server.page = PAGE.replace('WAIT_MS', str(args.wait_ms)).encode()
        server.reports = Queue()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            if args.reverse:
                mappings = subprocess.check_output([*adb, 'reverse', '--list'], text=True, timeout=30)
                if not any(line.split()[-2:] == [endpoint, endpoint] for line in mappings.splitlines()):
                    subprocess.check_output([*adb, 'reverse', '--no-rebind', endpoint, endpoint], timeout=30)
                    created = True
            samples = []
            for run in range(args.runs + 1):
                result = measure(shell, server.reports, run, origin, args.wait_ms)
                if args.scenario == 'reverse':
                    result.update(measure_reverse(shell, adb, run, args.screenshots))
                print(json.dumps({'run': run, **settings, **result}), flush=True)
                if run:
                    samples.append(result)
        finally:
            server.shutdown()
            if created:
                subprocess.check_call([*adb, 'reverse', '--remove', endpoint], timeout=30)
    for key in samples[0]:
        values = [sample[key] for sample in samples]
        print(f'{key} median={statistics.median(values)} min={min(values)} max={max(values)}')


if __name__ == '__main__':
    main()
