import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { sleep } from 'k6';

export const distinct = __ENV.CLIENT_MODE === 'distinct';
const clients = distinct ? new SharedArray('benchmark principals', () => JSON.parse(open(__ENV.ACTOR_FILE))) : [];
export function principal(offset = 0) {
  if (!distinct) return undefined;
  const id = exec.vu.idInTest;
  if (id > clients.length || clients.length < 2) throw Error('Missing benchmark principal');
  return clients[(id - 1 + offset) % clients.length];
}

// Closed-loop users start at most one business operation per second.
// Open-loop arrival tests retain the configured arrival rate.
let first = true;
export function startIteration() {
  if (first && distinct && __ENV.LOAD_MODEL === 'vus') {
    // Spread the initial cohort over one second. The explicit spike remains synchronized.
    first = false;
    sleep((exec.vu.idInTest - 1) / clients.length);
  }
  return Date.now();
}

export function pace(started) {
  if (!distinct || __ENV.LOAD_MODEL === 'arrival') return;
  const remaining = 1000 - (Date.now() - started);
  if (remaining > 0) sleep(remaining / 1000);
}

const sequence = { commit: 0, reveal: 0 };
export function freshSlot(kind) {
  const vu = exec.vu.idInTest;
  if (!distinct) return vu;
  const slot = vu + clients.length * sequence[kind]++;
  if (slot > Number(__ENV.FIXTURE_VUS)) throw Error('Vickrey fixture pool exhausted');
  return slot;
}
