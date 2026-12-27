import assert from 'node:assert/strict';

const base = process.env.CARECLAIM_TEST_URL;
const password = process.env.DEMO_PASSWORD;

async function send(path, options = {}) {
  const { method = 'GET', body, expected = 200, token } = options;
  const headers = { ...options.headers };
  if (token) headers.authorization = 'Bearer ' + token;
  if (body !== undefined) headers['content-type'] = 'application/json';
  const response = await fetch(base + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await response.text();
  assert.equal(response.status, expected, method + ' ' + path + ' ' + (response.ok ? '' : text));
  return { data: text ? JSON.parse(text) : undefined, headers: response.headers };
}

async function login(role, address = role + '@demo.example.invalid') {
  const csrf = await send('/api/auth/csrf');
  const result = await send('/api/auth/login', {
    method: 'POST', body: { email: address, password },
    headers: { [csrf.data.headerName]: csrf.data.token, cookie: csrf.headers.getSetCookie().map((value) => value.split(';')[0]).join('; ') },
  });
  return result.data.accessToken;
}

async function api(token, path, options = {}) {
  return (await send('/api/' + path, { ...options, token })).data;
}

const [provider, reviewer, analyst, member] = await Promise.all([
  login('provider'), login('medical-reviewer'), login('claims-analyst'), login('member'),
]);
const providerId = (await api(provider, 'providers/mine'))[0].id;
const serviceDate = new Date().toISOString().slice(0, 10);
const common = { providerId, memberNumber: 'M-DEMO-001' };
const eligible = await api(provider, 'eligibility', {
  method: 'POST', expected: 201, body: { ...common, serviceDate, procedureCode: 'CC-205' },
});
assert.equal(eligible.eligible, true);
assert.equal(eligible.terms.authorizationRequired, true);
assert.equal((await api(provider, 'eligibility?providerId=' + providerId))[0].id, eligible.id);
await api(member, 'eligibility?providerId=' + providerId, { expected: 403 });

const auth = await api(provider, 'authorizations', {
  method: 'POST', expected: 201, body: { ...common, procedureCode: 'CC-205', diagnosisCode: 'DEMO-R51',
    justification: 'Synthetic imaging review', startsOn: serviceDate, endsOn: serviceDate,
    requestedUnits: 1, priority: 'ROUTINE' },
});
const authorization = 'authorizations/' + auth.id;
await api(provider, authorization + '/submit', { method: 'POST' });
await api(reviewer, authorization + '/review', { method: 'POST', body: { status: 'UNDER_REVIEW' } });
await api(reviewer, authorization + '/review', { method: 'POST', body: { status: 'APPROVED', approvedUnits: 1 } });

async function claim(billed, secondLine = false) {
  const lines = [{ procedureCode: 'CC-205', diagnosisCode: 'DEMO-R51', serviceDate, units: 1, billed, authorizationId: auth.id }];
  if (secondLine) lines.push({ procedureCode: 'CC-101', diagnosisCode: 'DEMO-Z09', serviceDate, units: 1, billed: 100 });
  const draft = await api(provider, 'claims', { method: 'POST', expected: 201, body: { ...common, claimType: 'PROFESSIONAL', lines } });
  const path = 'claims/' + draft.id;
  const submitted = await api(provider, path + '/submit', { method: 'POST' });
  assert.equal(submitted.status, 'SUBMITTED');
  assert.equal((await api(provider, path + '/submit', { method: 'POST' })).version, submitted.version);
  await api(analyst, path + '/review', { method: 'POST' });
  const preview = await api(analyst, path + '/adjudicate', { method: 'POST' });
  assert.equal(preview.adjudication.outcome, 'APPROVED');
  assert.equal(preview.lines.length, secondLine ? 2 : 1);
  return path;
}

const first = await claim(1000, true);
const second = await claim(1100);
assert.equal((await api(provider, authorization)).authorization.consumedUnits, 0);
const results = await Promise.all([first, second].map((path) => api(analyst, path + '/finalize', { method: 'POST' })));
assert.deepEqual(results.map(({ claim }) => claim.status).sort(), ['APPROVED', 'UNDER_REVIEW']);
const winner = results.find(({ claim }) => claim.status === 'APPROVED');
const loser = results.find(({ claim }) => claim.status === 'UNDER_REVIEW');
assert.equal(loser.history.at(-1).reasonCode, 'AUTHORIZATION_BALANCE_CHANGED');
assert.equal((await api(provider, authorization)).authorization.consumedUnits, 1);
const retry = await api(analyst, 'claims/' + winner.claim.id + '/finalize', { method: 'POST' });
assert.equal(retry.claim.version, winner.claim.version);
assert.equal((await api(provider, authorization)).authorization.consumedUnits, 1);
assert.equal((await api(member, 'claims/' + winner.claim.id)).claim.status, 'APPROVED');
console.log('Core workflow passed, including concurrent approval and idempotent retry.');


const [payer, admin, auditor] = await Promise.all([login('payment-analyst'), login('admin'), login('auditor')]);
const paymentRoot = 'payments/' + winner.claim.id;
await api(member, paymentRoot + '/process', { method: 'POST', expected: 403 });
const paid = await Promise.all([1, 2].map(() => api(payer, paymentRoot + '/process', { method: 'POST' })));
assert.ok(paid[0].paymentId);
assert.equal(paid[0].paymentId, paid[1].paymentId);
assert.equal((await api(member, 'claims/' + winner.claim.id)).claim.status, 'PAID');
assert.equal((await api(member, paymentRoot + '/eob')).paymentId, paid[0].paymentId);
assert.equal((await api(payer, 'payments?history=true')).filter((item) => item.id === winner.claim.id).length, 1);

const denied = await api(provider, 'claims', {
  method: 'POST', expected: 201, body: { ...common, claimType: 'PROFESSIONAL', lines: [
    { procedureCode: 'CC-205', diagnosisCode: 'DEMO-M25', serviceDate, units: 1, billed: 180 },
  ] },
});
const deniedPath = 'claims/' + denied.id;
await api(provider, deniedPath + '/submit', { method: 'POST' });
await api(analyst, deniedPath + '/review', { method: 'POST' });
assert.equal((await api(analyst, deniedPath + '/adjudicate', { method: 'POST' })).adjudication.outcome, 'DENIED');
assert.equal((await api(analyst, deniedPath + '/finalize', { method: 'POST' })).claim.status, 'DENIED');

const appeal = await api(member, 'appeals', {
  method: 'POST', expected: 201, body: { claimId: denied.id, reason: 'Synthetic request for an independent review.' },
});
const form = new FormData();
form.set('kind', 'APPEAL');
form.set('resourceId', appeal.id);
form.set('category', 'CORRESPONDENCE');
form.set('file', new Blob(['%PDF-1.4\n% Synthetic document'], { type: 'application/pdf' }), 'demo.pdf');
const upload = await fetch(base + '/api/documents', { method: 'POST', body: form, headers: { authorization: 'Bearer ' + member } });
assert.equal(upload.status, 201, await upload.clone().text());
const metadata = await upload.json();
const file = await fetch(base + '/api/documents/' + metadata.id + '/download', { headers: { authorization: 'Bearer ' + member } });
assert.equal(file.status, 200);
assert.equal(await file.text(), '%PDF-1.4\n% Synthetic document');
const foreign = await fetch(base + '/api/documents/' + metadata.id + '/download', { headers: { authorization: 'Bearer ' + auditor } });
assert.equal(foreign.status, 403);

await api(member, 'appeals/' + appeal.id + '/submit', { method: 'POST' });
await api(analyst, 'appeals/' + appeal.id + '/review', { method: 'POST', expected: 409 });
const reviewerAddress = 'appeal-reviewer@example.invalid';
await api(admin, 'users', { method: 'POST', expected: 201, body: {
  email: reviewerAddress, displayName: 'Independent Analyst', password, roles: ['CLAIMS_ANALYST'],
} });
const appealReviewer = await login('appeal-reviewer', reviewerAddress);
await api(appealReviewer, 'appeals/' + appeal.id + '/review', { method: 'POST' });
const decided = await api(appealReviewer, 'appeals/' + appeal.id + '/decision', {
  method: 'POST', body: { outcome: 'APPROVED', note: 'Create an independent re-adjudication case.' },
});
assert.equal(decided.status, 'APPROVED');
assert.ok(decided.correctedClaimId);
assert.equal((await api(analyst, deniedPath)).adjudication.outcome, 'DENIED');
assert.equal((await api(analyst, 'claims/' + decided.correctedClaimId)).claim.status, 'SUBMITTED');
const inbox = await api(member, 'notifications');
assert.ok(inbox.messages.some((item) => item.category === 'PAYMENT'));
await api(member, 'notifications/' + inbox.messages[0].id + '/read', { method: 'PUT', expected: 204 });
assert.ok((await api(auditor, 'audit?resourceType=PAYMENT')).some((row) => row.resourceReference === paid[0].paymentId));
console.log('Payment, appeal, document, notification, and audit smoke checks passed.');

const memberOverview = await api(member, 'overview');
assert.ok(memberOverview.metrics['Claims in period'] >= 2);
assert.equal(Number(memberOverview.simulatedPayments), Number(paid[0].insurancePayable));
assert.deepEqual(await api(analyst, 'assistant'), { enabled: false });
await api(member, 'assistant', { expected: 403 });
await api(analyst, 'assistant', { method: 'POST', expected: 503, body: {
  mode: 'SUMMARIZE', question: 'Summarize the synthetic note.', sourceText: 'Synthetic note.', syntheticOnly: true,
} });
console.log('Dashboard and disabled-assistant checks passed.');


const filtered = await api(provider, 'claims?' + new URLSearchParams({
  q: common.memberNumber, providerId, from: serviceDate, to: serviceDate, sort: 'HIGHEST_BILLED',
}));
assert.ok(filtered.some((row) => row.id === winner.claim.id));
assert.ok(filtered.every((row, index) => index === 0 || filtered[index - 1].billed >= row.billed));
assert.equal((await api(provider, 'authorizations?' + new URLSearchParams({
  q: 'CC-205', providerId, from: serviceDate, to: serviceDate,
}))).find((row) => row.id === auth.id).status, 'APPROVED');
const csv = await fetch(base + '/api/claims/export?status=PAID', { headers: { authorization: 'Bearer ' + provider } });
assert.equal(csv.status, 200);
assert.ok((await csv.text()).includes(winner.claim.id));

const duplicate = await api(provider, 'claims', {
  method: 'POST', expected: 201, body: { ...common, claimType: 'PROFESSIONAL', lines: [
    { procedureCode: 'CC-205', diagnosisCode: 'DEMO-R51', serviceDate, units: 1, billed: 1100, authorizationId: auth.id },
  ] },
});
assert.equal((await api(provider, 'claims/' + duplicate.id + '/submit', { method: 'POST' })).status, 'VALIDATION_FAILED');

await api(admin, 'providers/' + providerId + '/status', { method: 'PATCH', body: { active: true, inNetwork: false } });
const outsideNetwork = await api(provider, 'eligibility', {
  method: 'POST', expected: 201, body: { ...common, serviceDate, procedureCode: 'CC-205' },
});
assert.equal(outsideNetwork.reason, 'OUT_OF_NETWORK');
const outsideCoverage = await api(provider, 'eligibility', {
  method: 'POST', expected: 201, body: { ...common, serviceDate: '2036-01-01', procedureCode: 'CC-205' },
});
assert.equal(outsideCoverage.reason, 'NO_ACTIVE_COVERAGE');
console.log('Workflow search, export, duplicate claim, and eligibility edge checks passed.');
