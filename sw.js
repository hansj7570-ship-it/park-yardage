/* 니어4050 파크 야디지북 — Service Worker
 *
 * 구장에서 인터넷이 약해도 앱이 바로 열리고 그대로 동작하도록 앱 껍데기 전체를
 * 미리 받아 둔다. 페이지 자체는 인터넷이 되면 새 판을 먼저 보여 주고(업데이트),
 * 안 되면 저장해 둔 판을 연다. 나머지 파일은 저장본을 먼저 쓴다.
 *
 * 파일을 고쳐 다시 올릴 때는 아래 CACHE 이름의 판 번호를 하나 올린다.
 * (예: yardage-v1 → yardage-v2)
 */
'use strict';

var CACHE = 'yardage-v24';
var SHELL = [
  './',
  './index.html',
  './manifest.webmanifest',
  './icon-192.png',
  './icon-512.png',
  './seed_miryang.json',
  './seed_daejeo2.json'
];

self.addEventListener('install', function (event) {
  event.waitUntil(
    caches.open(CACHE).then(function (cache) {
      return Promise.all(SHELL.map(function (url) {
        /* 캐시 이름이 같아도 새 파일을 받도록 cache: 'reload' */
        return cache.add(new Request(url, { cache: 'reload' })).catch(function () {
          /* 한 파일이 없어도 설치는 계속한다 (나머지는 오프라인에서도 열린다) */
        });
      }));
    }).then(function () {
      return self.skipWaiting();
    })
  );
});

self.addEventListener('activate', function (event) {
  event.waitUntil(
    caches.keys().then(function (keys) {
      return Promise.all(keys.map(function (key) {
        if (key !== CACHE) return caches.delete(key);
        return null;
      }));
    }).then(function () {
      return self.clients.claim();
    })
  );
});

self.addEventListener('fetch', function (event) {
  var req = event.request;
  if (req.method !== 'GET') return;

  var url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  /* 화면 이동(주소를 열 때): 인터넷이 되면 새 판, 안 되면 저장한 index.html */
  if (req.mode === 'navigate') {
    event.respondWith(
      fetch(req).then(function (res) {
        var copy = res.clone();
        caches.open(CACHE).then(function (cache) {
          cache.put('./index.html', copy).catch(function () {});
        }).catch(function () {});
        return res;
      }).catch(function () {
        return caches.match('./index.html').then(function (hit) {
          return hit || caches.match('./');
        });
      })
    );
    return;
  }

  /* 그 밖의 파일: 저장본 먼저, 없으면 인터넷에서 받아 저장 */
  event.respondWith(
    caches.match(req).then(function (hit) {
      if (hit) return hit;
      return fetch(req).then(function (res) {
        if (res && res.ok && res.type === 'basic') {
          var copy = res.clone();
          caches.open(CACHE).then(function (cache) {
            cache.put(req, copy).catch(function () {});
          }).catch(function () {});
        }
        return res;
      });
    })
  );
});
