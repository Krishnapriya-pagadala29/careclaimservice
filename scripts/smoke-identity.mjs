import assert from 'node:assert/strict';

const base = process.env.CARECLAIM_TEST_URL;
const password = process.env.BOOTSTRAP_ADMIN_PASSWORD;
const email = process.env.BOOTSTRAP_ADMIN_EMAIL;
const cookies = new Map();

async function request(path, { method = 'GET', json, token, csrf, expect = 200 } = {}) {
  const headers = {};
  if (cookies.size) headers.cookie = [...cookies].map(([name, value]) => name + '=' + value).join('; ');
  if (json !== undefined) headers['content-type'] = 'application/json';
  if (token) headers.authorization = 'Bearer ' + token;
  if (csrf) headers[csrf.headerName] = csrf.token;
  const response = await fetch(base + path, { method, headers, body: json === undefined ? undefined : JSON.stringify(json) });
  for (const value of response.headers.getSetCookie()) {
    const match = /^([^=]+)=([^;]*)/.exec(value);
    if (match) cookies.set(match[1], match[2]);
  }
  const raw = await response.text();
  assert.equal(response.status, expect, method + ' ' + path + ' ' + (response.ok ? '' : raw));
  return raw ? JSON.parse(raw) : undefined;
}

assert.equal((await request('/actuator/health')).status, 'UP');
await request('/api/users', { expect: 401 });
await request('/api/auth/login', { method: 'POST', json: { email, password }, expect: 403 });
let csrf = await request('/api/auth/csrf');
const admin = await request('/api/auth/login', { method: 'POST', json: { email, password }, csrf });
assert.deepEqual(admin.roles, ['ADMIN']);
const refreshed = await request('/api/auth/refresh', { method: 'POST', csrf });
const token = refreshed.accessToken;
assert.equal((await request('/api/users/me', { token })).email, email);
const memberEmail = 'member-' + crypto.randomUUID() + '@example.invalid';
const memberAccount = await request('/api/users', {
  method: 'POST', token, expect: 201,
  json: { email: memberEmail, displayName: 'Synthetic Member', password, roles: ['MEMBER'] },
});
const member = await request('/api/members', {
  method: 'POST', token, expect: 201,
  json: { userId: memberAccount.id, givenName: 'Casey', familyName: 'Example', birthDate: '1988-01-15' },
});
const matched = await request('/api/members?q=' + member.memberNumber, { token });
assert.equal(matched.items[0].id, member.id);
const suffix = crypto.randomUUID().slice(0, 8);
const policy = await request('/api/policies', {
  method: 'POST', token, expect: 201,
  json: { policyCode: 'DEMO-' + suffix, revision: 1, name: 'Synthetic Plan', startsOn: '2025-01-01',
    endsOn: '2035-12-31', annualDeductible: 100, outOfPocketMax: 1000 },
});
await request('/api/policies/' + policy.id + '/benefits/CC-101', {
  method: 'PUT', token, json: { category: 'Office', covered: true, inNetworkOnly: true,
    authorizationRequired: false, allowedPerUnit: 200, copayment: 20, coinsurance: 0.2 },
});
await request('/api/policies/' + policy.id + '/activate', { method: 'POST', token });
const coverage = await request('/api/policies/' + policy.id + '/enrollments', {
  method: 'POST', token, expect: 201,
  json: { memberId: member.id, startsOn: '2025-01-01', endsOn: '2035-12-31' },
});
csrf = await request('/api/auth/csrf');
await request('/api/auth/logout', { method: 'POST', csrf, expect: 204 });
await request('/api/users/me', { token, expect: 401 });
csrf = await request('/api/auth/csrf');
await request('/api/auth/refresh', { method: 'POST', csrf, expect: 401 });
const memberSession = await request('/api/auth/login', {
  method: 'POST', csrf, json: { email: memberEmail, password },
});
const memberToken = memberSession.accessToken;
await request('/api/users', { token: memberToken, expect: 403 });
assert.equal((await request('/api/members/me', { token: memberToken })).id, member.id);
assert.equal((await request('/api/policies/mine', { token: memberToken }))[0].id, coverage.id);
assert.equal((await request('/api/policies/mine/' + coverage.id + '/benefits', { token: memberToken }))[0].procedureCode, 'CC-101');
await request('/api/policies/mine/' + crypto.randomUUID() + '/benefits', { token: memberToken, expect: 404 });
csrf = await request('/api/auth/csrf');
const newAdmin = await request('/api/auth/login', { method: 'POST', csrf, json: { email, password } });
await request('/api/users/' + memberAccount.id + '/active', {
  method: 'PATCH', token: newAdmin.accessToken, json: { active: false },
});
await request('/api/members/me', { token: memberToken, expect: 401 });
console.log('Identity and coverage smoke checks passed.');
