import http from 'k6/http';
import { check } from 'k6';

const fixture = JSON.parse(open('/qa/fixture.json'));
const width = fixture.users[0].length;
const mode = __ENV.MODE;
const warmup = __ENV.WARMUP === 'yes';
export const options = {
  vus: 1, iterations: warmup ? 4 : fixture.days.length * (fixture.users.length - 1),
  batch: width, batchPerHost: width, thresholds: { checks: ['rate==1'] },
};

export default function () {
  const day = fixture.days[__ITER % fixture.days.length];
  const group = warmup ? fixture.users.length - 1 : Math.floor(__ITER / fixture.days.length);
  const requests = fixture.users[group].map((token, i) => {
    const slot = mode === 'same_room' ? i : 0;
    const start = 540 + slot * 30;
    const time = m => String(Math.floor(m / 60)).padStart(2, '0') + ':' + String(m % 60).padStart(2, '0');
    const room = fixture.rooms[mode][group] + (mode === 'spread' ? i : 0);
    return {method: 'POST', url: 'http://127.0.0.1:' + (8081 + i % 2) + '/api/bookings',
      body: {room, date: day, start: time(start), end: time(start + 30), attendees: 1},
      params: {headers: {Authorization: 'Bearer ' + token}}};
  });
  const responses = http.batch(requests);
  const wins = responses.filter(r => r.status === 201).length;
  check(wins, {'expected bookings in each wave': n => n === (mode === 'hot' ? 1 : width)});
  for (const r of responses) {
    check(r, {'valid booking or business conflict': res =>
      (res.status === 201 && !!res.json('data.id')) ||
      (mode === 'hot' && res.status === 409 && res.json('code') === 'SLOT_CONFLICT')});
  }
}
