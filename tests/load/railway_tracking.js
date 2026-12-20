// STAGING ONLY. Use unique, pre-created ON_THE_WAY bookings, worker and customer
// JWTs, coordinates well outside the arrival geofence. Never use production fixtures.
// Do not commit fixtures or credentials. This test sends no Google Routes requests.
import http from 'k6/http';
import ws from 'k6/ws';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Rate, Trend } from 'k6/metrics';
import exec from 'k6/execution';

if (__ENV.CONFIRM_ISOLATED_STAGING !== 'YES') throw new Error('Explicit isolated staging confirmation required');
const count = Number(__ENV.WORKERS || 100);
if (![100, 500, 1000, 2500, 5000].includes(count)) throw new Error('Use an approved workload tier');
const tracking = (__ENV.TRACKING_BASE || '').replace(/\/$/, '');
const socket = __ENV.CORE_WS || '';
if (!/^https:\/\//.test(tracking) || !tracking.endsWith('/api/v1') || !/^wss:\/\//.test(socket)) {
  throw new Error('Explicit staging HTTPS tracking /api/v1 and Core WSS URLs required');
}
const fixtures = new SharedArray('staging booking fixtures', () => JSON.parse(open(__ENV.FIXTURES_FILE || './fixtures.local.json')));
if (fixtures.length < count) throw new Error('Need one distinct authorized booking and token pair per worker');
const ids = new Set();
for (const f of fixtures.slice(0, count)) {
  if (!/^[0-9a-f-]{36}$/i.test(f.bookingId) || ids.has(f.bookingId) || !f.workerToken || !f.customerToken ||
      !Number.isFinite(f.lat) || !Number.isFinite(f.lng)) throw new Error('Invalid or duplicate fixture');
  ids.add(f.bookingId);
}
const received = new Rate('tracking_ws_received');
const latency = new Trend('tracking_ws_delivery_ms', true);
const errors = new Rate('tracking_ingest_errors');
export const options = {
  scenarios: {
    subscribers: { executor: 'per-vu-iterations', vus: count, iterations: 1, maxDuration: '5m', exec: 'subscribe' },
    workers: { executor: 'constant-vus', vus: count, duration: '3m', startTime: '15s', exec: 'publish' },
  },
  thresholds: {
    'http_req_duration{scenario:workers}': ['p(95)<200'],
    tracking_ingest_errors: ['rate<0.001'],
    tracking_ws_received: ['rate>0.999'],
    tracking_ws_delivery_ms: ['p(95)<1000'],
  },
};
export function publish() {
  // idInTest spans both scenarios, therefore use modulo within a contiguous cohort.
  const f = fixtures[(exec.vu.idInTest - 1) % count];
  const start = Date.now();
  const res = http.post(tracking + '/tracking/' + f.bookingId + '/location', JSON.stringify({
    bookingId: f.bookingId, lat: f.lat, lng: f.lng, timestamp: start, bearing: 0, speed: 0, accuracy: 5,
  }), { headers: { Authorization: 'Bearer ' + f.workerToken, 'Content-Type': 'application/json' }, timeout: '6s' });
  errors.add(!check(res, {'authenticated GPS accepted': r => r.status === 200}));
  sleep(Math.max(0, 10 - (Date.now() - start) / 1000));
}
export function subscribe() {
  const f = fixtures[(exec.vu.idInTest - 1) % count];
  let messages = 0;
  const response = ws.connect(socket, {}, s => {
    s.on('open', () => s.send('CONNECT\naccept-version:1.2\nheart-beat:0,0\nAuthorization:Bearer ' + f.customerToken + '\n\n\0'));
    s.on('message', raw => {
      if (raw.startsWith('CONNECTED')) {
        s.send('SUBSCRIBE\nid:loc\ndestination:/topic/tracking/' + f.bookingId + '\n\n\0');
      } else if (raw.startsWith('MESSAGE')) {
        const split = raw.indexOf('\n\n');
        try {
          const data = JSON.parse(raw.slice(split + 2).replace(/\0+$/, ''));
          if (String(data.bookingId) === f.bookingId) {
            messages++;
            // Only a server-provided ingestion timestamp qualifies for delivery measurement.
            const stamp = Number(data.serverTimestamp);
            if (stamp > 0) latency.add(Date.now() - stamp);
          }
        } catch (_) { /* do not log auth or GPS payloads */ }
      }
    });
    s.setTimeout(() => s.close(), 210000);
  });
  received.add(response && response.status === 101 && messages > 0);
}
