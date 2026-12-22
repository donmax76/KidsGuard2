# Инструкция по созданию и автообновлению плагина для Lampa TV (GitHub Pages + jsDelivr + GitHub Actions)

> **Назначение:** Отправьте этот файл в другой проект (AI-разработчику или программисту), чтобы настроить точно такую же систему доставки и автообновления плагина для Lampa TV без VPS-сервера — с одной постоянной ссылкой, которая добавляется на телевизор один раз.

---

## Архитектура (без VPS)

В корне GitHub-репозитория создаются **3 файла** + **1 GitHub Actions workflow**:

1. `lampa.js` — постоянный автообновляемый загрузчик (его ссылку добавляют в Lampa 1 раз и больше никогда не меняют).
2. `<plugin_name>_lampa.js` — основной код плагина (строгий ES5, без внешних библиотек).
3. `lampa_version.json` — манифест текущей версии и commit `sha`.
4. `.github/workflows/deploy-lampa-plugin.yml` — автоматическая публикация на GitHub Pages и сброс кэша jsDelivr при каждом `push` в `main`.

> Если в проекте есть папка `public/` (Vite / React / веб-сборка), держите идентичные копии этих трёх файлов также в `public/` (`public/lampa.js`, `public/<plugin_name>_lampa.js`, `public/lampa_version.json`).

---

## Техническое задание для реализации

### 1. Основной плагин: `<plugin_name>_lampa.js`

- **Строгий ES5**: только `var` и `function`, никаких `const`, `let`, стрелочных функций `=>`, шаблонных строк `` ` ``, деструктуризации, `async/await` и внешних зависимостей. Это обязательно для стабильной работы на Android TV, Samsung Tizen 4+ и LG WebOS 4+.
- **Версионирование**: в начале IIFE объявить:
  ```javascript
  var PLUGIN_VERSION = '1.0.0';
  var PLUGIN_ID = '<plugin_name>_lampa';
  ```
  При каждом обновлении плагина увеличивать `PLUGIN_VERSION` (например, `1.0.1`, `1.1.0`).
- **Перехват старой кэшированной версии**:
  - При запуске проверять `window.__<PREFIX>_ACTIVE_VERSION__` (или `window.<GlobalExport>.VERSION`).
  - Если загружена более новая версия (сравнение SemVer), вызвать `window.__<PREFIX>_DESTROY__()` (убрать старую кнопку из `.head__actions`, закрыть старые оверлеи, очистить таймеры/сокеты) и зарегистрировать новую версию + новый `__<PREFIX>_DESTROY__` + счётчик `window.__<PREFIX>_BOOT_SEQ__ = (window.__<PREFIX>_BOOT_SEQ__ || 0) + 1`.
- **Интеграция с Lampa TV**:
  - Кнопка в шапке Lampa (`.head__actions`), дожидаясь события `Lampa.Listener.follow('app', ...)` (если `window.appready` ещё `false`) с fallback через `setTimeout(..., 1200)`.
  - Управление с пульта (D-Pad: `up`, `down`, `left`, `right`, `enter`, `back`) через `Lampa.Controller.add(...)` и `Lampa.Controller.toggle(...)`, с возвратом предыдущего контроллера Lampa при закрытии.
  - Хранение настроек через `Lampa.Storage.get` / `Lampa.Storage.set` с резервным fallback на `window.localStorage`.
  - Уведомления через `Lampa.Noty.show(...)`.
  - Если плагин рисует карту — не использовать `tile.openstreetmap.org` (блокирует Smart TV WebView ошибкой `403 Access blocked`). Использовать тайлы `https://mt{0..3}.google.com/vt/lyrs=m&hl=ru&x=...` (Схема) и `lyrs=y&hl=ru` (Спутник) с `referrerpolicy="no-referrer"` и автоматическим `onerror` fallback на CARTO Voyager (`basemaps.cartocdn.com`) и ArcGIS (`server.arcgisonline.com`).

---

### 2. Манифест версии: `lampa_version.json`

Создать в корне репозитория (и копию в `public/lampa_version.json`, если есть `public/`):

```json
{
  "version": "1.0.0",
  "sha": "",
  "pluginFile": "<plugin_name>_lampa.js",
  "loaderFile": "lampa.js",
  "updatedAt": "2026-01-01T00:00:00Z"
}
```

---

### 3. Вечный автообновляемый загрузчик: `lampa.js`

Создать в корне репозитория на **строгом ES5**:

- Заменить `<GITHUB_USER>`, `<REPO>` и `<plugin_name>_lampa.js` на данные проекта.
- Защита от повторного запуска флагом `window.__<PREFIX>_LOADER_STARTED__`.
- **Алгоритм получения свежей версии (обход 7-дневного кэша jsDelivr `@main` и ТВ-браузера)**:
  1. Делает `XMLHttpRequest` `GET` на `https://<GITHUB_USER>.github.io/<REPO>/lampa_version.json?t=<Date.now()>` (таймаут ~3.2 сек).
  2. Если GitHub Pages ещё не отвечает — fallback на GitHub REST API: `https://api.github.com/repos/<GITHUB_USER>/<REPO>/commits/main?t=<Date.now()>`.
  3. Если нет сети или сработал rate-limit — берёт последний сохранённый `sha` из `Lampa.Storage` / `localStorage`.
- **Последовательная загрузка `<script>` по списку приоритетных URL**:
  1. Если загружен локально (`http://127.0.0.1` / `http://localhost`) — грузит локальный `<plugin_name>_lampa.js?t=<ts>`.
  2. `https://cdn.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@<SHA>/<plugin_name>_lampa.js` (иммутабельный URL конкретного коммита — гарантированно свежая версия без кэша!).
  3. `https://<GITHUB_USER>.github.io/<REPO>/<plugin_name>_lampa.js?v=<shortSha>` (резерв через GitHub Pages).
  4. `https://cdn.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@<CACHED_SHA>/<plugin_name>_lampa.js` (последний рабочий коммит).
  5. `https://cdn.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@main/<plugin_name>_lampa.js` (финальный резерв).
- После успешной загрузки сохраняет `last_sha` и `last_ver` в `Lampa.Storage`. Если версия или коммит изменились — показывает тост `Плагин обновлён до v...`.
- Экспортирует глобальный API (`window.<Prefix>LampaLoader`) с методами `checkForUpdate(cb)` и `applyUpdateAndReload(latestSha)`, чтобы внутри настроек плагина можно было нажать кнопку «Проверить обновление».

---

### 4. Автосборка и автодеплой: `.github/workflows/deploy-lampa-plugin.yml`

Создать workflow (заменить `<GITHUB_USER>`, `<REPO>` и `<plugin_name>_lampa.js`):

```yaml
name: Deploy Lampa Plugin (GitHub Pages + jsDelivr Purge)

on:
  workflow_dispatch:
  push:
    branches: [ main, master ]
    paths:
      - 'lampa.js'
      - '<plugin_name>_lampa.js'
      - 'lampa_version.json'
      - '.github/workflows/deploy-lampa-plugin.yml'

permissions:
  contents: read
  pages: write
  id-token: write

concurrency:
  group: pages-lampa-plugin
  cancel-in-progress: false

jobs:
  deploy-pages:
    name: Publish to GitHub Pages
    runs-on: ubuntu-latest
    environment:
      name: github-pages
      url: ${{ steps.deployment.outputs.page_url }}
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Prepare GitHub Pages bundle & live version manifest
        run: |
          mkdir -p _lampa_pages
          cp -f lampa.js _lampa_pages/lampa.js
          cp -f <plugin_name>_lampa.js _lampa_pages/<plugin_name>_lampa.js
          touch _lampa_pages/.nojekyll

          PLUGIN_VER=$(grep -m1 "var PLUGIN_VERSION" <plugin_name>_lampa.js | sed -E "s/.*'([^']+)'.*/\1/")
          if [ -z "$PLUGIN_VER" ]; then PLUGIN_VER="1.0.0"; fi
          NOW_UTC=$(date -u +"%Y-%m-%dT%H:%M:%SZ")

          cat > _lampa_pages/lampa_version.json <<EOF
          {
            "version": "${PLUGIN_VER}",
            "sha": "${GITHUB_SHA}",
            "pluginFile": "<plugin_name>_lampa.js",
            "loaderFile": "lampa.js",
            "updatedAt": "${NOW_UTC}"
          }
          EOF

          cat > _lampa_pages/index.html <<EOF
          <!doctype html>
          <html lang="ru"><head><meta charset="utf-8"><title>Lampa Plugin</title></head>
          <body style="font-family:sans-serif;background:#0F172A;color:#F8FAFC;padding:24px;">
          <h2>Lampa TV Plugin (v${PLUGIN_VER})</h2>
          <p>GitHub Pages: <code>https://<GITHUB_USER>.github.io/<REPO>/lampa.js</code></p>
          <p>jsDelivr CDN: <code>https://cdn.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@main/lampa.js</code></p>
          </body></html>
          EOF

      - name: Configure GitHub Pages
        uses: actions/configure-pages@v5
        with:
          enablement: true

      - name: Upload Pages artifact
        uses: actions/upload-pages-artifact@v3
        with:
          path: _lampa_pages

      - name: Deploy to GitHub Pages
        id: deployment
        uses: actions/deploy-pages@v4

  purge-jsdelivr:
    name: Auto-purge jsDelivr CDN cache
    runs-on: ubuntu-latest
    steps:
      - name: Purge jsDelivr @main cache
        run: |
          curl -fsSL "https://purge.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@main/lampa.js" || true
          curl -fsSL "https://purge.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@main/<plugin_name>_lampa.js" || true
          curl -fsSL "https://purge.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@main/lampa_version.json" || true
```

*(Опционально: если в проекте есть основной build/release workflow, можно добавить `lampa.js`, `<plugin_name>_lampa.js` и `lampa_version.json` в список файлов GitHub Release, а также убрать фильтр `paths:` в `deploy-lampa-plugin.yml`, чтобы плагин перевыкладывался при вообще любом билде.)*

---

## Что включить 1 раз в GitHub и на телевизоре

1. Сделать GitHub-репозиторий **Public** (иначе GitHub Pages и jsDelivr CDN не отдадут плагин на телевизор).
2. Открыть в репозитории **Settings → Pages → Build and deployment → Source** и выбрать **GitHub Actions**.
3. После первого `push` в `main` дождаться зелёной галочки у workflow `Deploy Lampa Plugin`.
4. На телевизоре в **Lampa → Настройки → Расширения → Добавить плагин** вставить один раз одну из ссылок:
   - `https://<GITHUB_USER>.github.io/<REPO>/lampa.js`
   - или `https://cdn.jsdelivr.net/gh/<GITHUB_USER>/<REPO>@main/lampa.js`
5. Перезапустить Lampa. Дальше все обновления будут приходить на телевизор автоматически после каждого `push` в GitHub.

---

## Альтернатива: если нужно раздавать со своего VPS

Если всё-таки нужен собственный VPS вместо GitHub:
1. Положить те же 3 файла (`lampa.js`, `<plugin_name>_lampa.js`, `lampa_version.json`) в директорию Nginx (например, `/var/www/lampa-plugin/`).
2. Настроить HTTPS и добавить в конфиг Nginx заголовки:
   ```nginx
   add_header Access-Control-Allow-Origin *;
   add_header Cache-Control "no-cache, must-revalidate";
   ```
3. В `lampa.js` указать адрес вашего домена вместо `PAGES_BASE` / `CDN_BASE`.
4. В GitHub Actions добавить шаг деплоя через `scp` / `rsync` по SSH-ключу (секреты `VPS_HOST`, `VPS_USER`, `VPS_SSH_KEY`), чтобы каждый билд сам обновлял файлы на VPS.
