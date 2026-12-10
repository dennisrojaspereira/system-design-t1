// Leitores abrindo o feed e rolando três páginas pelo cursor.
//   make load SCRIPT=feed VUS=50 DURATION=1m            mistura: Rafa e fãs
//   make load SCRIPT=feed VUS=50 DURATION=1m READER=rafa  só o Rafa (segue 500 autores)
//   MODE=pull|push|hybrid força o modo de leitura, para comparar sem trocar de lab
import http from 'k6/http';
import { check, sleep } from 'k6';

const API = __ENV.API || 'http://api:8080';
const LIMIT = __ENV.LIMIT || 20;
const MODE = __ENV.MODE ? `&mode=${__ENV.MODE}` : '';

export const options = {
  vus: Number(__ENV.VUS || 20),
  duration: __ENV.DURATION || '1m',
  thresholds: { 'http_req_duration{page:1}': ['p(95)<300'] },   // a meta do slide 02
};

export default function () {
  const user = __ENV.READER || (Math.random() < 0.5 ? 'rafa' : `fa${Math.floor(Math.random() * 300000)}`);
  let cursor = '';
  for (let page = 1; page <= 3; page++) {
    const res = http.get(`${API}/api/feed?limit=${LIMIT}${MODE}${cursor ? '&cursor=' + cursor : ''}`, {
      headers: { 'X-User': user }, tags: { page: String(page), name: 'GET /api/feed' },
    });
    check(res, { 'feed 200': (r) => r.status === 200 });
    if (res.status !== 200) break;
    cursor = res.json('next_cursor');
    if (!cursor) break;
    sleep(0.3);
  }
  sleep(0.5);
}
