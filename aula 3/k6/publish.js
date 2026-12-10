// Autores comuns publicando: o fan-out trabalha e a idade da fila aparece.
//   make load SCRIPT=publish VUS=10 DURATION=30s
import http from 'k6/http';
import { check, sleep } from 'k6';

const API = __ENV.API || 'http://api:8080';
export const options = { vus: Number(__ENV.VUS || 10), duration: __ENV.DURATION || '30s' };

export default function () {
  const author = `autor${Math.floor(Math.random() * 500)}`;
  const res = http.post(`${API}/api/posts`, JSON.stringify({ caption: `post de carga ${Date.now()}` }), {
    headers: { 'X-User': author, 'Content-Type': 'application/json' }, tags: { name: 'POST /api/posts' },
  });
  check(res, { 'post 201': (r) => r.status === 201 });
  sleep(0.2);
}
