/* global document, localStorage, matchMedia, setTimeout, addEventListener, location */
/* тема до первой отрисовки, чтобы светлая не мигала тёмной (настройка из @qubite/ui) */
try {
  var s = JSON.parse(localStorage.getItem('qubite.look.v1') || '{}');
  var t =
    s.theme === 'auto'
      ? matchMedia('(prefers-color-scheme: light)').matches
        ? 'light'
        : 'dark'
      : s.theme || 'dark';
  document.documentElement.dataset.theme = t;
  if (s.round != null) document.documentElement.style.setProperty('--q-round', s.round / 100);
} catch {
  /* настройка недоступна — остаётся тёмная тема по умолчанию */
}

/* Заставка (APP-006): долго — сказать словами, совсем долго — дать повторить. Нарисовалась
   страница — заставки в ней уже нет, и сказать некому. */
(function () {
  function say(text, again) {
    var words = document.querySelector('.boot-say');
    if (!words) return;
    words.textContent = text;
    var button = document.querySelector('.boot-again');
    if (!again || !button) return;
    button.hidden = false;
    button.onclick = function () {
      location.reload();
    };
  }
  setTimeout(say, 3000, 'Загружаю…');
  setTimeout(say, 12000, 'Сеть медленная, ещё немного…');
  setTimeout(say, 25000, 'Всё ещё загружаю. Можно подождать или попробовать заново.', true);
  // Скрипт или стили сборки не пришли: сама страница уже не появится.
  addEventListener(
    'error',
    function (event) {
      var tag = event.target && event.target.tagName;
      if (tag === 'SCRIPT' || tag === 'LINK') say('Не загрузилось: проверьте сеть.', true);
    },
    true,
  );
})();
