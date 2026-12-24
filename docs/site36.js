/* Склад PRO — переключатель сценариев (civil/warehouse), экраны смартфона, профили и симулятор склада. */
(function () {
  var AUDIENCE_MODES = {
    civil: {
      titleMain: 'Учёт склада и инструмента на телефоне — ',
      titleAccent: 'без 1С и интернета',
      lead: 'Остатки по единицам, выдача на руки и возврат инструмента, заявки между телефонами по QR и готовые бланки Excel (М-11, МБ-7, МБ-8) за 1 секунду.',
      chips: [
        { strong: 'Офлайн на телефоне', small: 'Без 1С и Google · Android 7+' },
        { strong: 'Excel за 1 сек', small: 'М-11 · МБ-7 · МБ-8' },
        { strong: 'QR за 5 сек', small: 'Заявки и возврат' }
      ],
      screens: [
        { src: 'screens/36-2-dashboard-preview.webp', label: '📦 Склад', alt: 'Склад PRO — главный экран склада, остатки по единицам и быстрые операции' },
        { src: 'screens/40-catalog-preview.webp', label: '🛠️ Каталог (64)', alt: 'Склад PRO — готовый каталог 64 позиций инструмента и расходников' },
        { src: 'screens/36-4-requests-preview.webp', label: '📋 Заявки', alt: 'Склад PRO — заявки между телефонами в реальном времени' },
        { src: 'screens/40-m11-preview.webp', label: '📊 М-11 / МБ-7', alt: 'Склад PRO — выгрузка накладной М-11 и ведомости МБ-7 в Excel' },
        { src: 'screens/36-6-unit-qr-preview.webp', label: '🔗 QR-связь', alt: 'Склад PRO — подключение второго телефона по QR-коду за 5 секунд' }
      ],
      personaIndex: 0,
      ledgerPreset: 'workshop'
    },
    warehouse: {
      titleMain: 'Склад, стройка и производство — ',
      titleAccent: 'порядок с телефона',
      lead: 'Несколько складов, объектов и бригад в одном приложении: перемещения М-11 / ТОРГ-13, выдача СИЗ и инструмента по МБ-7, акты списания МБ-8 и общий доступ по QR.',
      chips: [
        { strong: 'Офлайн SQLite', small: 'Без Google · Huawei · Android 7+' },
        { strong: 'Excel за 1 сек', small: 'М-11 · ТОРГ-13 · МБ-8' },
        { strong: 'Объекты и цеха', small: 'Общий склад по QR' }
      ],
      screens: [
        { src: 'screens/40-military-light-preview.webp', label: '☀️ Светлая', alt: 'Склад PRO — главный экран склада в светлой 3D-теме' },
        { src: 'screens/40-m11-preview.webp', label: '📊 М-11 / МБ-7', alt: 'Склад PRO — накладная М-11 и ведомость МБ-7 в Excel' },
        { src: 'screens/36-4-requests-preview.webp', label: '📋 Заявки', alt: 'Склад PRO — заявки между складами и объектами в реальном времени' },
        { src: 'screens/36-6-unit-qr-preview.webp', label: '🔗 QR-связь', alt: 'Склад PRO — подключение второго телефона по QR-коду' },
        { src: 'screens/36-5-journal-preview.webp', label: '🧾 Журнал', alt: 'Склад PRO — журнал операций выдачи и возврата' }
      ],
      personaIndex: 1,
      ledgerPreset: 'site'
    }
  };

  var currentMode = 'civil';
  var activeScreens = AUDIENCE_MODES.civil.screens;

  var heroImg = document.getElementById('heroPhoneScreen');
  var heroBtns = document.querySelectorAll('[data-hero-screen]');
  var heroTitleMain = document.getElementById('heroTitleMain');
  var heroTitleAccent = document.getElementById('heroTitleAccent');
  var heroLead = document.getElementById('heroLead');
  var telChips = document.querySelectorAll('#heroTelBar .k3d-tel-chip');
  var modeSwitchBtns = document.querySelectorAll('[data-audience-mode]');

  function selectHeroScreen(idx) {
    if (!heroImg) return;
    var item = activeScreens[idx] || activeScreens[0];
    if (!item) return;
    heroImg.src = item.src;
    heroImg.alt = item.alt;
    heroBtns.forEach(function (b) {
      var on = Number(b.getAttribute('data-hero-screen')) === idx;
      b.classList.toggle('active', on);
      b.setAttribute('aria-pressed', on ? 'true' : 'false');
    });
  }

  if (heroImg && heroBtns.length) {
    heroBtns.forEach(function (btn) {
      btn.addEventListener('click', function () {
        selectHeroScreen(Number(btn.getAttribute('data-hero-screen')) || 0);
      });
    });
  }

  var stage = document.getElementById('hero3dStage');
  var phoneShell = document.getElementById('heroPhoneShell');
  var reduceMotion = window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  if (stage && phoneShell && !reduceMotion && window.matchMedia && window.matchMedia('(pointer: fine)').matches) {
    stage.addEventListener('pointermove', function (e) {
      var rect = stage.getBoundingClientRect();
      var x = (e.clientX - rect.left) / rect.width - 0.5;
      var y = (e.clientY - rect.top) / rect.height - 0.5;
      var ry = (-x * 16).toFixed(2);
      var rx = (y * 12).toFixed(2);
      phoneShell.style.transform = 'rotateY(' + ry + 'deg) rotateX(' + rx + 'deg) translateY(-3px)';
    });
    stage.addEventListener('pointerleave', function () {
      phoneShell.style.transform = '';
    });
  }

  /* 2. Starting Profiles Switcher (#profiles / #for-whom) */
  var personas = [
    {
      img: 'screens/40-catalog-preview.webp',
      tag: 'Профиль № 1 • Мастерская / СТО (64 позиции)',
      head: 'Мастерская, СТО, бригада и небольшой склад',
      desc: 'Готовый справочник на 64 позиции в 8 категориях (электроинструмент, ручной инструмент, расходники, крепёж, СИЗ, электрика, ГСМ, оборудование), отдельная кнопка «Возврат» и бланки М-11, МБ-7, МБ-8.',
      list: [
        'Накладная М-11 (ОКУД 0315006) / ТОРГ-13, ведомость выдачи на руки МБ-7 (ОКУД 0320003) и акт списания МБ-8 в Excel',
        'Раздельный баланс без смешивания единиц измерения (шт., л., пары, уп.) и быстрая выдача/возврат инструмента',
        '14 дней полного демо, далее базовый режим офлайн (1 склад, 15 позиций) остаётся бесплатным навсегда'
      ]
    },
    {
      img: 'screens/40-military-light-preview.webp',
      tag: 'Склад, стройка и цех • Светлая и тёмная 3D-темы',
      head: 'Несколько складов, объектов и бригад',
      desc: 'Контрастная дневная тема для яркого света на объекте и складе: быстрый учёт материалов, кабеля, спецодежды и инструмента с контролем остатков.',
      list: [
        'Накладные перемещения М-11 / ТОРГ-13, ведомость выдачи СИЗ МБ-7 и акт списания МБ-8 в формате А4',
        'Мгновенная синхронизация заявок между телефонами по QR: Новая → Сборка → Собрана → Выдана',
        'Работает без интернета и Google-сервисов; при обновлении поверх база на телефоне сохраняется'
      ]
    },
    {
      img: 'screens/40-profiles-preview.webp',
      tag: 'Профиль № 2 • Чистый лист с нуля',
      head: 'Пустой склад — всё на ваше усмотрение',
      desc: 'Один «Основной склад» и 0 навязанных карточек или категорий. Соберите свою структуру за пару минут — ничего лишнего перед глазами.',
      list: [
        'Свои названия складов, цехов, стеллажей, машин и категорий имущества',
        'В любой момент можно дополнить готовым каталогом из 64 позиций',
        'Резервная копия в файл — база Room/SQLite всегда хранится локально на вашем телефоне'
      ]
    },
    {
      img: 'screens/36-6-unit-qr-preview.webp',
      tag: 'Командная работа • QR-подключение за 5 секунд',
      head: 'Несколько телефонов в одном складе',
      desc: 'Наведите камеру на QR-код первого телефона — и напарник, кладовщик или бригада в реальном времени видят общие остатки, выдачи и заявки.',
      list: [
        'Выдача и возврат по фамилии получателя с точным временем и ответственным',
        'Офлайн-работа без сети на объекте; авто-восстановление связи и защита локальных правок',
        'Синхронизацию можно поставить на паузу или удалить облачную копию в 1 клик'
      ]
    },
    {
      img: 'screens/36-8-form8-preview.webp',
      tag: 'Профиль № 3 • Подразделение и службы МТО',
      head: 'Специальный учёт имущества — Формы № 8 и № 18',
      desc: 'Готовая структура по службам (РАВ, БПЛА, Связь, Вещевая, ГСМ, Мед), КЗ и точки, быстрые заявки между телефонами по QR и точные бланки Форма № 8 (ОКУД 6002203) и Форма № 18 (ОКУД 0504042).',
      list: [
        'Автоматическая выгрузка Формы № 8, Формы № 18, акта списания и сводных ведомостей в Excel',
        'Работает без интернета и Google-сервисов; QR-подключение второго телефона за 5 секунд',
        '14 дней полного демо, далее базовый режим офлайн бесплатно или PRO от 290 ₽ без автосписаний'
      ]
    }
  ];

  var tabs = document.querySelectorAll('.lp-persona-tabs button');
  var img = document.getElementById('personaImg');
  var tag = document.getElementById('personaTag');
  var head = document.getElementById('personaHead');
  var desc = document.getElementById('personaDesc');
  var list = document.getElementById('personaList');

  function applyPersona(index) {
    var p = personas[index] || personas[0];
    tabs.forEach(function (t) {
      var active = Number(t.getAttribute('data-persona')) === index;
      t.classList.toggle('on', active);
      t.setAttribute('aria-selected', active ? 'true' : 'false');
    });
    if (img) img.src = p.img;
    if (tag) tag.textContent = p.tag;
    if (head) head.textContent = p.head;
    if (desc) desc.textContent = p.desc;
    if (list) {
      list.replaceChildren.apply(list, p.list.map(function (text) {
        var li = document.createElement('li');
        li.textContent = text;
        return li;
      }));
    }
  }

  tabs.forEach(function (tab) {
    tab.addEventListener('click', function () {
      var idx = Number(tab.getAttribute('data-persona')) || 0;
      applyPersona(idx);
      if (typeof window.trackSiteAction === 'function') {
        try { window.trackSiteAction('persona_' + idx, { persona: idx }); } catch (_) {}
      }
    });
  });

  /* 3. Compact Interactive Warehouse Ledger Simulator */
  var root = document.getElementById('lpLedger');
  var journal = document.getElementById('lpJournal');
  var resetBtn = document.getElementById('lpReset');
  var loadPresetFn = null;

  if (root && journal && resetBtn) {
    var PRESETS = {
      workshop: {
        caption: 'Склад «Мастерская № 1» (пример)',
        items: [
          { name: 'Перфоратор SDS-Plus', unit: 'шт.', qty: 6 },
          { name: 'Диски отрезные 125 мм', unit: 'уп.', qty: 35 },
          { name: 'Краги сварочные', unit: 'пар', qty: 24 }
        ]
      },
      site: {
        caption: 'Объект «Стройка / Цех № 2» (пример)',
        items: [
          { name: 'Кабель ВВГнг 3×2.5', unit: 'м', qty: 120 },
          { name: 'Саморезы по металлу', unit: 'уп.', qty: 18 },
          { name: 'Перчатки рабочие ХБ', unit: 'пар', qty: 60 }
        ]
      }
    };

    var ISSUE_STEP = 3;
    var INCOME_STEP = 5;
    var RETURN_STEP = 1;
    var currentPreset = 'workshop';
    var opsCount = 0;
    var rows = Array.prototype.slice.call(root.querySelectorAll('tr[data-item]'));
    var captionEl = root.querySelector('table caption');
    var qty = rows.map(function (r) { return Number(r.getAttribute('data-qty')); });
    var units = rows.map(function (r) {
      var sm = r.querySelector('.lp-name small');
      return sm ? sm.textContent.trim() : 'шт.';
    });
    var empty = journal.firstElementChild;
    var modeBtns = document.querySelectorAll('[data-ledger-preset]');
    var unitSummaryEl = document.getElementById('simUnitSummary');
    var opsCountEl = document.getElementById('simOpsCount');
    var activePosEl = document.getElementById('simActiveCount');

    function stamp() {
      var d = new Date();
      return ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
    }

    function updateUnitSummary() {
      var byUnit = {};
      var activePos = 0;
      for (var i = 0; i < qty.length; i++) {
        if (qty[i] > 0) activePos++;
        var u = units[i] || 'шт.';
        byUnit[u] = (byUnit[u] || 0) + qty[i];
      }
      var parts = Object.keys(byUnit).map(function (u) { return byUnit[u] + ' ' + u; });
      if (unitSummaryEl) unitSummaryEl.textContent = parts.join(' · ');
      if (opsCountEl) opsCountEl.textContent = String(opsCount);
      if (activePosEl) activePosEl.textContent = String(activePos);
    }

    function paintRow(i, flashClass, skipSummary) {
      var row = rows[i];
      if (!row) return;
      var cell = row.querySelector('.lp-qty');
      var issueBtn = row.querySelector('.lp-issue');
      var incomeBtn = row.querySelector('.lp-income');
      var returnBtn = row.querySelector('.lp-return');
      var name = row.getAttribute('data-item');
      var canIssue = qty[i] >= ISSUE_STEP;
      if (cell) {
        cell.textContent = String(qty[i]);
        if (flashClass) {
          cell.classList.remove('lp-flash', 'lp-flash-in');
          void cell.offsetWidth;
          cell.classList.add(flashClass);
        }
      }
      if (issueBtn) {
        issueBtn.disabled = !canIssue;
        issueBtn.textContent = canIssue ? '−' + ISSUE_STEP + ' Выдать' : 'Нет остатка';
        issueBtn.setAttribute('aria-label', canIssue ? 'Выдать ' + ISSUE_STEP + ': ' + name : 'Остатка недостаточно: ' + name);
      }
      if (incomeBtn) incomeBtn.setAttribute('aria-label', 'Приход +' + INCOME_STEP + ': ' + name);
      if (returnBtn) returnBtn.setAttribute('aria-label', 'Возврат +' + RETURN_STEP + ': ' + name);
      if (!skipSummary) updateUnitSummary();
    }

    function appendLog(kind, deltaText, itemName, newQty) {
      opsCount++;
      if (empty && empty.parentNode) empty.parentNode.removeChild(empty);
      var li = document.createElement('li');
      li.className = kind === 'in' ? 'lp-log-in' : (kind === 'ret' ? 'lp-log-ret' : 'lp-log-out');
      var time = document.createElement('time');
      var text = document.createElement('span');
      time.textContent = stamp();
      text.textContent = deltaText + ' · ' + itemName + ' · остаток ' + newQty;
      li.appendChild(time);
      li.appendChild(text);
      journal.insertBefore(li, journal.firstChild);
      while (journal.children.length > 5) journal.removeChild(journal.lastChild);
      updateUnitSummary();
    }

    function loadPreset(presetKey) {
      var preset = PRESETS[presetKey] || PRESETS.workshop;
      currentPreset = presetKey in PRESETS ? presetKey : 'workshop';
      opsCount = 0;
      modeBtns.forEach(function (btn) {
        var active = btn.getAttribute('data-ledger-preset') === currentPreset;
        btn.classList.toggle('active', active);
        btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      });
      if (captionEl) captionEl.textContent = preset.caption;
      rows.forEach(function (row, i) {
        var item = preset.items[i];
        if (!item) return;
        row.setAttribute('data-item', item.name);
        row.setAttribute('data-qty', String(item.qty));
        var nameCell = row.querySelector('.lp-name');
        if (nameCell) {
          nameCell.textContent = '';
          nameCell.appendChild(document.createTextNode(item.name));
          var small = document.createElement('small');
          small.textContent = item.unit;
          nameCell.appendChild(small);
        }
        qty[i] = item.qty;
        units[i] = item.unit;
        paintRow(i, '', true);
      });
      if (empty) journal.replaceChildren(empty);
      updateUnitSummary();
    }

    loadPresetFn = loadPreset;

    rows.forEach(function (row, i) {
      var issueBtn = row.querySelector('.lp-issue');
      if (issueBtn) {
        issueBtn.addEventListener('click', function () {
          if (qty[i] < ISSUE_STEP) return;
          qty[i] -= ISSUE_STEP;
          paintRow(i, 'lp-flash');
          appendLog('out', 'Выдача −' + ISSUE_STEP, row.getAttribute('data-item'), qty[i]);
        });
      }
      var incomeBtn = row.querySelector('.lp-income');
      if (incomeBtn) {
        incomeBtn.addEventListener('click', function () {
          qty[i] += INCOME_STEP;
          paintRow(i, 'lp-flash-in');
          appendLog('in', 'Приход +' + INCOME_STEP, row.getAttribute('data-item'), qty[i]);
        });
      }
      var returnBtn = row.querySelector('.lp-return');
      if (returnBtn) {
        returnBtn.addEventListener('click', function () {
          qty[i] += RETURN_STEP;
          paintRow(i, 'lp-flash-in');
          appendLog('ret', 'Возврат +' + RETURN_STEP, row.getAttribute('data-item'), qty[i]);
        });
      }
      paintRow(i, '', true);
    });

    modeBtns.forEach(function (btn) {
      btn.addEventListener('click', function () {
        loadPreset(btn.getAttribute('data-ledger-preset'));
      });
    });

    resetBtn.addEventListener('click', function () {
      loadPreset(currentPreset);
    });

    updateUnitSummary();
  }

  /* 4. Hero Scenario Controller (?mode=civil | ?mode=warehouse) */
  function applyAudienceMode(mode, opts) {
    var normalized = mode === 'warehouse' ? 'warehouse' : 'civil';
    var cfg = AUDIENCE_MODES[normalized];
    currentMode = normalized;
    activeScreens = cfg.screens;

    modeSwitchBtns.forEach(function (btn) {
      var on = btn.getAttribute('data-audience-mode') === normalized;
      btn.classList.toggle('active', on);
      btn.setAttribute('aria-pressed', on ? 'true' : 'false');
    });

    if (heroTitleMain) heroTitleMain.textContent = cfg.titleMain;
    if (heroTitleAccent) heroTitleAccent.textContent = cfg.titleAccent;
    if (heroLead) heroLead.textContent = cfg.lead;

    telChips.forEach(function (chip, idx) {
      var data = cfg.chips[idx];
      if (!data) return;
      var st = chip.querySelector('strong');
      var sm = chip.querySelector('small');
      if (st) st.textContent = data.strong;
      if (sm) sm.textContent = data.small;
    });

    heroBtns.forEach(function (btn, idx) {
      var sc = activeScreens[idx];
      if (sc) btn.textContent = sc.label;
    });
    selectHeroScreen(0);

    applyPersona(cfg.personaIndex);
    if (loadPresetFn) loadPresetFn(cfg.ledgerPreset);

    if (opts && opts.updateUrl && window.history && window.history.replaceState) {
      try {
        var url = new URL(window.location.href);
        url.searchParams.set('mode', normalized);
        window.history.replaceState(window.history.state, '', url.toString());
      } catch (_) {}
    }

    if (opts && opts.track && typeof window.trackSiteAction === 'function') {
      try {
        window.trackSiteAction(normalized === 'warehouse' ? 'switch_mode_warehouse' : 'switch_mode_civil', { source: 'hero_toggle' });
      } catch (_) {}
    }
  }

  modeSwitchBtns.forEach(function (btn) {
    btn.addEventListener('click', function () {
      var nextMode = btn.getAttribute('data-audience-mode');
      if (!nextMode) return;
      applyAudienceMode(nextMode, { updateUrl: true, track: true });
    });
  });

  var initialMode = 'civil';
  try {
    var paramMode = (new URLSearchParams(window.location.search).get('mode') || '').toLowerCase();
    if (paramMode === 'warehouse' || paramMode === 'site') initialMode = 'warehouse';
    else if (paramMode === 'civil') initialMode = 'civil';
  } catch (_) {}

  if (initialMode === 'warehouse') {
    applyAudienceMode('warehouse', { updateUrl: false, track: false });
  }
})();
