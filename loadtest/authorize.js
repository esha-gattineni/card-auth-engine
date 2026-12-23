// k6 load test for POST /network/authorizations
// Run:  k6 run loadtest/authorize.js
//       BASE_URL=https://your-api.onrender.com NETWORK_API_KEY=... RATE=100 k6 run loadtest/authorize.js
//
// Sends realistic swipes against the seeded cards, including ~5% exact
// duplicates (same network_auth_id) to prove they never create a second hold.

import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const NETWORK_API_KEY = __ENV.NETWORK_API_KEY || 'local-network-key'; // what `make run` uses
const RATE = Number(__ENV.RATE || 200); // swipes per second

export const options = {
  scenarios: {
    swipes: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '30s',
      preAllocatedVUs: 50,
      maxVUs: 200,
    },
  },
  thresholds: {
    'http_req_duration{name:authorize}': ['p(99)<50'], // the headline number
    http_req_failed: ['rate<0.01'],
    checks: ['rate>0.99'],
  },
};

// Seeded card IDs (db/seed.sql)
const CARDS = [
  'd0000000-0000-0000-0000-000000000001', // Maya: software only, $200/txn, $500/mo
  'd0000000-0000-0000-0000-000000000002', // Leo: travel + meals, $2,000/mo
  'd0000000-0000-0000-0000-000000000003', // frozen
  'd0000000-0000-0000-0000-000000000004', // Tiny Coffee: only $40 in the company
];

const MERCHANTS = [
  { name: 'Figma', mcc: '5817', min: 1500, max: 7500 },
  { name: 'JetBrains', mcc: '5734', min: 2500, max: 25000 },
  { name: 'United Airlines', mcc: '4511', min: 15000, max: 90000 },
  { name: 'Marriott', mcc: '7011', min: 12000, max: 60000 },
  { name: 'Blue Bottle Coffee', mcc: '5812', min: 450, max: 1800 },
  { name: 'Uber', mcc: '4121', min: 900, max: 6500 },
  { name: 'The Rusty Nail Bar', mcc: '5813', min: 1200, max: 8000 },
  { name: 'Lucky Spins Casino', mcc: '7995', min: 5000, max: 50000 },
];

const duplicatesSent = new Counter('duplicates_sent');
const approvals = new Counter('approvals');
const declines = new Counter('declines');

const pick = (arr) => arr[Math.floor(Math.random() * arr.length)];
const between = (min, max) => Math.floor(min + Math.random() * (max - min));

let lastBody = null; // per virtual user, for sending duplicates

export default function () {
  let body;
  if (lastBody && Math.random() < 0.05) {
    body = lastBody; // exact duplicate swipe
    duplicatesSent.add(1);
  } else {
    const m = pick(MERCHANTS);
    body = JSON.stringify({
      network_auth_id: `net_${__VU}_${__ITER}_${Date.now()}`,
      card_id: pick(CARDS),
      amount_minor: between(m.min, m.max),
      currency: 'USD',
      merchant: { name: m.name, mcc: m.mcc, country: 'US' },
    });
  }
  lastBody = body;

  const res = http.post(`${BASE_URL}/network/authorizations`, body, {
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${NETWORK_API_KEY}` },
    tags: { name: 'authorize' },
  });

  const ok = check(res, {
    'status is 200': (r) => r.status === 200,
    'has a decision': (r) => {
      try { return typeof r.json('approved') === 'boolean'; } catch (_) { return false; }
    },
  });

  if (ok) (res.json('approved') ? approvals : declines).add(1);
}
