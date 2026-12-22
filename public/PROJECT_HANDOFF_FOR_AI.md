# KidsGuard 2 — Полное руководство по проекту и миграции для AI-агента

> **Назначение файла:** Передайте этот файл целиком новому AI-разработчику/агенту, чтобы он с лёгкостью изучил весь проект от и до, не начинал с нуля, понял реальный контекст эксплуатации и сразу перешёл к точечному исправлению **6 подтверждённых критических багов** (обнаруженных по полевым логам от `2026-12-22` и аудиту исходного кода).
>
> **Правило безопасности:** Не вставляйте секреты/приватные ключи в документацию или новые коммиты. Публичная клиентская конфигурация Firebase уже находится в репозитории (`firebase-applet-config.json`, `app/src/main/res/values/firebase_applet_config.xml`).

---

## 1. Паспорт проекта и текущее состояние

| Параметр | Значение |
|---|---|
| Название | `KidsGuard: Родительский контроль` (`KidsGuard2`) |
| GitHub-репозиторий | `https://github.com/donmax76/KidsGuard2` (ветка `main`) |
| Android `applicationId` | `com.aistudio.kidsguard.pvrtqx` |
| Android `namespace` | `com.example` |
| Версия в репозитории сейчас | **`v3.3.37 Pro 27`** (`version.properties`: `VERSION_CODE=10227`, `VERSION_MAJOR=3`, `VERSION_MINOR=3`, `VERSION_PATCH=37`, `VERSION_BUILD=27`) |
| Версия на реальном телефоне ребёнка сейчас | **`v3.3.37 Pro 26`** (ребёнок **ещё НЕ обновлён** до Pro 27) |
| Android SDK | `minSdk = 24`, `compileSdk = 36 (minor 1)`, `targetSdk = 36`, Java 11, Gradle `9.3.1` |
| Стек Android | Kotlin, Jetpack Compose, Material 3, Room (KSP), Kotlin Coroutines, OkHttp, Play Services Location, Firebase Firestore |
| Подпись APK | Единый `debug.keystore` (автоматически декодируется из `debug.keystore.base64` в `app/build.gradle.kts` и CI), подпись V1+V2 — обновления ставятся **поверх** старой версии без удаления данных |
| Облачная БД | Firebase Firestore: `project_id = gen-lang-client-0664045019`, `database_id = ai-studio-android-kidsguar-eb6ecfcf-afa9-4665-bff2-f057402e5c1f` |
| Плагин Lampa TV | **`v1.2.1`** (`kidsguard_lampa.js` + `lampa.js` + `lampa_version.json`, зеркало в `public/`) |
| ПК-агент (Windows) | `hosts_blocker.py` → собирается в `hosts_blocker.exe` через GitHub Actions |
| Windows-приложение родителя | `kidsguard_parent.py` → собирается в `KidsGuardParent.exe` через GitHub Actions |
| Главная нерешённая проблема | **Телефон ребёнка (Xiaomi / MIUI / HyperOS) на Pro 26 уходит в длительный офлайн (был обрыв на 41 ч 5 мин и повторный обрыв через 3 минуты после пробуждения).** Все 6 подтверждённых багов с точными строками кода — в **Разделе 7**. |

---

## 2. Реальный контекст эксплуатации и ограничения пользователя (ОБЯЗАТЕЛЬНО УЧЕСТЬ)

1. **Нет физического доступа к телефону ребёнка (USB / ADB сейчас невозможны):**
   - Вся диагностика идёт через удалённый журнал (`REQUEST_DEBUG_LOGS`), все исправления доставляются через APK.
2. **Нельзя просить ребёнка обновлять приложение по 10–20 раз в день:**
   - Приложение работает с правами `Device Admin`, но **НЕ** `Device Owner`, поэтому Android / Google Play Защита всегда требуют ручного подтверждения установки на экране ребёнка (это отвлекает ребёнка от уроков и не всегда выполняется сразу).
   - **Требование пользователя:** не гнать «сырые» сборки наугад. Сначала устранить все реальные первопричины сбоя, покрыть их тестами и выпустить **одну максимально надёжную версию** (например, `Pro 28`), чтобы ребёнок обновился **один раз** и связь больше не отваливалась.
3. **Подтверждённые настройки на телефоне ребёнка (Xiaomi):**
   - «Автозапуск в фоне» — **ВКЛ**.
   - «Контроль активности» — **Нет ограничений**.
   - «Спец. возможности» (`A11y`) — **ВКЛ**.
   - «Поверх других окон», `Usage Stats`, игнорирование оптимизации батареи — **OK** (подтверждено срезом параметров из лога `2026-12-22 17:30:44–52`).
   - **Единственная системная настройка, которую стоит отдельно попросить поставить один раз на Xiaomi:** **«Замок 🔒»** на карточке KidsGuard в меню недавних приложений (Recents), потому что Android по-прежнему возвращает код выхода `exit=10` (`REASON_USER_REQUESTED` — смахивание/очистка из недавних).
4. **Статус логов:**
   - Пользователь ранее очищал журнал на своём телефоне (`CLEAR_DEBUG_LOGS`), но команда ещё не успела исполниться на ребёнке, поэтому старые записи ребёнка за 20–21 декабря сохранились в присланных дампах.

---

## 3. Архитектура всей экосистемы (4 компонента)

### 3.1. Android-приложение (единый APK для двух ролей: `PARENT` и `CHILD`)
- **Выбор и фиксация роли:** при первом запуске выбирается `PARENT` (телефонов родителей может быть 2, 3 и больше) или `CHILD`. Роль ребёнка жёстко закрепляется в `BootPrefs` (`permanentHardwareRole = "CHILD"`, Device Protected Storage — читается даже до ввода PIN-кода после перезагрузки).
- **Сопряжение:** строго по точному 6-значному **`pairingCode`** (склеивание профилей по имени отключено намеренно).
- **Что должно работать у родителя и ребёнка:**
  - Честный статус связи (`Онлайн` / `Спящий` / `Офлайн`), реальный заряд батареи, статус зарядки, тип сети (`WIFI` / `CELLULAR` / `NONE`), имя текущего открытого приложения.
  - Полная блокировка экрана (`LOCK` / `UNLOCK`) через `LockOverlayService` + `ChildLockScreenActivity` с синхронизацией состояния блокировки между всеми родителями.
  - Блокировка выбранных приложений, лимиты по приложениям и общий дневной лимит, режим «Учёба» (`STUDY_ON` / `STUDY_OFF`).
  - **Автономная офлайн-защита на телефоне ребёнка:** даже без интернета `KidsGuardAccessibilityService` мгновенно блокирует запрещённые приложения (`ПРЕДПУСК_БЛОК_0МС`), прячет уведомления из шторки (`ШТОРКА_УВЕДОМЛЕНИЙ`), вычищает карточки из меню недавних (`ОЧИСТКА_КАРТОЧКИ_В_КАРУСЕЛИ`) и применяет лимиты времени (`ЛИМИТ_ВРЕМЕНИ`). В полевых логах 20–21 декабря всё это исправно работало на Instagram, Telegram и TikTok, пока процесс был жив.
  - **Авторитетные переключатели родителя:** `allowMobileData` (`NET_ALL` / `NET_WIFI_ONLY`), `gpsTrackingEnabled` (`GPS_TRACKING_ON/OFF`), `networkLocationEnabled` (`NETWORK_LOC_ON/OFF`), `studyModeActive`, `dailyScreenLimitMinutes`. Входящая телеметрия ребёнка **не имеет права** откатывать эти настройки назад.
  - **Геолокация и маршрут 24ч:** GPS + Network/Wi-Fi/Cell. В **Pro 27** (`LiveLocationTracker.kt`) добавлен умный событийный фильтр движения (порог **50 м**, `STAY_CLUSTER_RADIUS_METERS = 50.0`, `STATIONARY_SPEED_KMH_THRESHOLD = 2.5f`) и кластеризация стоянок `STAY`, чтобы на одном месте не сыпались дубли координат каждые 3–5 секунд.
  - **Экран и связь:** живой просмотр экрана / скриншоты (`MediaProjection` + `AccessibilityService.takeScreenshot`, с защитой от показа устаревших кадров), семейный чат с плавающим оверлеем (`FloatingChatOverlayService`), громкая сирена (`LOUD_RING`, строго без повторов), удалённый DNS-веб-фильтр (`KidsGuardDnsFilterVpnService`).
  - **Удалённая диагностика:** включение/выключение подробных логов (`SET_REMOTE_LOGGING`), снятие журнала ребёнка (`REQUEST_DEBUG_LOGS`), очистка (`CLEAR_DEBUG_LOGS`), фиксация `ApplicationExitInfo` и среза `RAM + потоки` (`XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()`).
  - **OTA-обновление APK:** `ApkUpdateInstaller` (`PackageInstaller` + помощь `AccessibilityService` на экране подтверждения, без зацикливания при отмене Google Play Защитой).

### 3.2. Три параллельных канала связи (как должны работать)
1. **Основной облачный канал 24/7 — Firebase Firestore (`FirestoreCloudBridge.kt`, 1925 строк):**
   - `/kg_devices/{pairingCode}` — документ присутствия ребёнка: `lastSeenServerAt` (`request.time`), `deviceState` (`ACTIVE | SLEEPING | DOZE`), `screenOn`, `batteryPct`, `isCharging`, `networkType`, `activeAppName`, `standbyText`, `isDeviceLocked`, `activeBroker`, `activeLanIp`, `activeLanPort`, `gpsTrackingEnabled`, `networkLocationEnabled`, `lastLat/lastLng/lastAddress`, поля Xiaomi-диагностики (`lastExitReasonCode`, `lastExitReasonText`, `pulseSource`, `a11yEnabled`, `batteryOptIgnored` и др.).
   - `/kg_devices/{pairingCode}/commands/{cmdId}` — надёжная очередь команд (`PENDING → ACKED | EXPIRED`, `limit <= 30`). Все команды управления, `PING WAKE`, `REQUEST_DEBUG_LOGS` идут через неё, переживая офлайн. При разборе взаимоисключающие переключатели (`LOCK/UNLOCK`, `NET_ALL/NET_WIFI_ONLY`, `STUDY_ON/OFF`, `GPS_*`) схлопываются так, чтобы исполнялась только самая свежая команда.
   - `/kg_devices/{pairingCode}/diagnostics/{eventId}` — история выходов процесса Android/Xiaomi (`limit <= 20`).
   - `/kg_devices/{pairingCode}/locations/{pointId}` — маршрут 24ч (`limit <= 250`), синхронно читаемый всеми родителями и плагином Lampa TV.
   - `/test/connection` — read-only health check.
   - Правила в `firestore.rules`: глобальный default-deny, `allow list: if false` на `/kg_devices` (защита от перебора кодов), строгий белый список полей `hasOnly(...)`, отдельные правила для многородительской синхронизации `isDeviceLocked` и GPS-флагов без подделки `lastSeenServerAt`.
2. **Быстрый real-time канал — MQTT / TLS WSS / VPS Relay (`DirectP2pSocketEngine.kt`, 5624 строки):**
   - Публичные брокеры (`broker.emqx.io`, `broker.hivemq.com` по TCP и TLS WSS 8084/8884) + опциональный пользовательский VPS / Cloudflare WebSocket Relay (`Sec-WebSocket-Protocol: mqtt`).
   - Служит для мгновенных `PING`/`CHILD_PONG`, живого стрима экрана, чата и управления Windows ПК.
   - **Инвариант:** `retain = false` для всех команд, чата, сирены и телеметрии, чтобы старые команды не срабатывали заново при реконнекте.
   - **Broker Rendezvous:** ребёнок записывает `activeBroker` и `activeLanIp:activeLanPort` в Firestore, чтобы все родители подключались туда же.
3. **Локальная сеть — LAN P2P (`DirectP2pSocketEngine.kt`):**
   - Только **ребёнок** поднимает TCP-сервер на порту `49152` и шлёт UDP-маяк в Wi-Fi подсети; **родитель** только слушает UDP-маяки (`49153`) и никогда не открывает сервер `49152` (чтобы два родителя не соединялись друг с другом).
   - Посторонние/неавторизованные хосты в LAN штатно отклоняются (`LAN_ХОСТ_ОТКЛОНЁН`).

### 3.3. Плагин для телевизора Lampa TV (`v1.2.1`)
- Файлы в корне (и **обязательные идентичные копии в `public/`**):
  - `lampa.js` — постоянный автообновляемый загрузчик (добавляется на ТВ 1 раз). Читает `lampa_version.json` с GitHub Pages (fallback — GitHub API) и грузит `kidsguard_lampa.js` по иммутабельному URL коммита jsDelivr (`@<SHA>`), обходя 7-дневный кэш.
  - `kidsguard_lampa.js` — сам плагин (**строгий ES5**: только `var` и `function`, никаких `const/let/=>/async/await`, для совместимости с Android TV, Tizen, WebOS). Работает напрямую с Firebase Firestore REST v1: показывает статус, батарею, диагностику Xiaomi, управляет GPS/4G/Учёбой/блокировкой с Master-PIN, рисует карту с кластеризацией стоянок 50 м.
  - Карта в Lampa переведена с OpenStreetMap (выдавал `403 Access blocked` на Smart TV) на тайлы Google Maps (`hl=ru`) с автоматическим fallback на CARTO Voyager и ArcGIS.
  - `lampa_version.json` — версия `1.2.1` и `sha` (автоматически обновляется workflow `.github/workflows/deploy-lampa-plugin.yml`).
  - Подробное описание механизма доставки: `/LAMPA_PLUGIN_DEPLOY_GUIDE.md`.

### 3.4. Контроль ПК и Windows-приложение родителя
- **`hosts_blocker.py`** → собирается в **`hosts_blocker.exe`** (Windows PC-агент): контроль Windows-пользователей, лимиты по программам и окнам (`usage.json → users`), блокировка сайтов/приложений, живой стрим экрана и HD-скриншот/запись AVI, связь с Android-родителем через LAN + MQTT/VPS (`PcBlockerClient.kt`).
  - *Важно:* в репозитории есть копии `hosts_blocker.py` в корне, в `app/src/main/assets/hosts_blocker.py` (612 КБ) и в `public/hosts_blocker.py` (574 КБ — рассинхронизирована по размеру, учесть при будущих правках ПК-агента!).
- **`kidsguard_parent.py`** → собирается в **`KidsGuardParent.exe`** (десктопный клиент родителя на `pywebview`).

---

## 4. Как устроены Android-службы, ресиверы и выживание в фоне на телефоне ребёнка

| Компонент | Файл | Назначение и особенности |
|---|---|---|
| `KidsGuardApplication` | `KidsGuardApplication.kt` | Ранний старт при любом холодном запуске: `DeviceControlDebugger`, глобальный перехватчик крашей, `BootPrefs`, запуск `DirectP2pSocketEngine`, постановка `Watchdog` + `JobScheduler`. Специально **НЕ** вызывает `startForegroundService()` из `onCreate()` (защита от `ForegroundServiceStartNotAllowedException` на Android 12–16). Обрабатывает `onTrimMemory`/`onLowMemory`. |
| `KidsGuardBackgroundService` | `service/KidsGuardBackgroundService.kt` (2747 строк) | Главный Foreground Service (`specialUse|mediaProjection|location`, `directBootAware=true`, `stopWithTask=false`). Держит постоянное уведомление, `WifiLock`, ресиверы `SCREEN_ON/OFF`, `USER_PRESENT`, питания, фоновый GPS, `onTaskRemoved()`, цикл пульсов `startProtectionLoops()`, `runDozeKeepalivePulse()`, `observeRemoteCommands`. **Здесь найдены Баг #4, Баг #5 и Баг #6!** |
| `KidsGuardAccessibilityService` | `service/KidsGuardAccessibilityService.kt` (4975 строк) | Автономная офлайн-блокировка приложений/шторки/недавних, контроль лимитов, скриншоты (`takeScreenshot`), помощь при OTA, резервный запуск FGS (`startBackgroundServiceFromAccessibility`). Использует `SupervisorJob() + CoroutineExceptionHandler` (правильный паттерн!). |
| `KidsGuardBootJobService` | `service/KidsGuardBootJobService.kt` (313 строк) | Персистентный `JobScheduler` (переживает разряд до 0% и перезагрузку). 4 задачи: `JOB_ID_PERIODIC=44083` (15 мин, persisted), `JOB_ID_NETWORK_WAKE=44084` (persisted, 4–90 с), `JOB_ID_NET_RETURN=44085` (бесконечное ожидание возврата сети, `NETWORK_TYPE_ANY`, persisted), `JOB_ID_EXPEDITED_WAKE=44086` (Android 12+ expedited). **Здесь найден Баг #1!** |
| `KidsGuardWatchdogReceiver` | `receiver/KidsGuardWatchdogReceiver.kt` (292 строки) | `AlarmManager` Doze-сторож (`180 с` при включённом экране, `540 с` при выключенном). Если FGS запущен (`isRunning && instance != null`), делегирует ему `triggerKeepalivePulse(...)`; если нет — пытается поднять FGS и делает `goAsync()` с `WakeLock(8.5 с)` и `publishConfirmedChildPulse(..., fastWatchdogMode=true)`. |
| `BootCompletedReceiver` | `receiver/BootCompletedReceiver.kt` (457 строк) | Перехватывает `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED` (Direct Boot), `QUICKBOOT_POWERON`, `MY_PACKAGE_REPLACED`, `USER_UNLOCKED`, `USER_PRESENT`, события зарядки/батареи/`POWER_SAVE_MODE_CHANGED` и коллбэк OTA `ACTION_OTA_INSTALL_STATUS`. Соблюдает Direct Boot барьер (до разблокировки не трогает Firestore/Room). |
| `AppBlockGuardReceiver` | `receiver/AppBlockGuardReceiver.kt` | `priority=1000`, перехватывает `USER_PRESENT` и установку/обновление пакетов для защиты блокировок. |
| `LockOverlayService` / `FloatingChatOverlayService` | `service/` | Системные оверлеи полной блокировки и плавающего чата. |
| `KidsGuardDnsFilterVpnService` | `service/KidsGuardDnsFilterVpnService.kt` | Локальный VPN-фильтр DNS (`VpnService`). |
| `KidsGuardDeviceAdminReceiver` | `admin/KidsGuardDeviceAdminReceiver.kt` | Защита от удаления (`Device Admin`, не `Device Owner`). |

---

## 5. Карта ключевых файлов репозитория

```text
/
├── version.properties                          # Версия APK (сейчас 3.3.37 Pro 27, code=10227)
├── app/build.gradle.kts                        # Сборка Android, подпись debug.keystore.base64
├── debug.keystore.base64                       # Единый ключ подписи APK
├── firestore.rules                             # Правила безопасности Firestore
├── firebase-applet-config.json                 # Конфиг Firestore (не редактировать вручную)
├── HANDOFF.md                                  # Исторический журнал сборок run #30–#60
├── LAMPA_PLUGIN_DEPLOY_GUIDE.md                # Инструкция по деплою Lampa-плагина
├── PROJECT_HANDOFF_FOR_AI.md                   # ★ ЭТОТ ФАЙЛ (актуальное ТЗ для миграции)
├── lampa.js / kidsguard_lampa.js / lampa_version.json  # Плагин Lampa TV v1.2.1 (+ копии в public/)
├── hosts_blocker.py / kidsguard_parent.py      # Windows ПК-агент и Windows-клиент родителя
├── .github/workflows/build-apk.yml             # CI: APK + hosts_blocker.exe + KidsGuardParent.exe
├── .github/workflows/deploy-lampa-plugin.yml   # CI: GitHub Pages + jsDelivr purge для Lampa
└── app/src/
    ├── main/
    │   ├── AndroidManifest.xml
    │   ├── res/values/firebase_applet_config.xml
    │   └── java/com/example/
    │       ├── KidsGuardApplication.kt
    │       ├── MainActivity.kt
    │       ├── data/cloud/
    │       │   ├── FirestoreCloudBridge.kt         # ★ БАГ #2 (строки 778, 814–835)
    │       │   ├── DirectP2pSocketEngine.kt        # ★ БАГ #3 (потоки, OkHttp, forceReset)
    │       │   ├── RealtimeCloudRelay.kt
    │       │   ├── CloudSyncManager.kt / FirebaseSyncService.kt
    │       │   └── OfflineStoreAndForwardManager.kt / ChildPowerStats.kt
    │       ├── location/LiveLocationTracker.kt     # Pro 27: фильтр движения 50 м + стоянки
    │       ├── receiver/
    │       │   ├── BootCompletedReceiver.kt
    │       │   ├── KidsGuardWatchdogReceiver.kt    # ★ участвует в БАГ #4 и #5
    │       │   └── AppBlockGuardReceiver.kt
    │       ├── service/
    │       │   ├── KidsGuardBootJobService.kt      # ★ БАГ #1 (строки 47, 71, 189)
    │       │   ├── KidsGuardBackgroundService.kt   # ★ БАГ #4, БАГ #5 (стр. 42), БАГ #6 (стр. 2581)
    │       │   ├── KidsGuardAccessibilityService.kt
    │       │   ├── KidsGuardDnsFilterVpnService.kt
    │       │   └── LockOverlayService.kt / FloatingChatOverlayService.kt
    │       └── util/
    │           ├── BootPrefs.kt
    │           ├── DeviceControlDebugger.kt
    │           ├── XiaomiDiagnosticsHelper.kt      # ApplicationExitInfo + RAM/потоки (стр. 577)
    │           └── ... (ApkUpdateInstaller, DeviceTotalLockManager, ScreenShotManager и др.)
    └── test/java/com/example/
        └── XiaomiStabilityPro19Test.kt             # Unit-тесты стабильности Xiaomi + Pro 27
```

---

## 6. Сравнение двух полевых логов от `2026-12-22` (Pro 26 на ребёнке)

Пользователь прислал два диагностических дампа сразу после того, как ребёнок наконец вышел в онлайн:
- **Лог 1:** 140 записей, заканчивается `2026-12-22 17:30:52.963`.
- **Лог 2:** 125 записей, заканчивается `2026-12-22 17:58:00.605`.

### 6.1. Что одинаково в обоих логах
- **Полный обрыв связи на 41 ч 5 мин (`2465 мин 18 с`):** последний пакет ребёнка перед обрывом — `2026-12-21 00:17:25.519` (`PING` из Firebase, батарея **`9%`**, IP `192.168.0.199`, `SLEEPING`). Следующая запись — только `2026-12-22 17:30:17.897` (`51%`, IP `192.168.0.187`). За весь 41 час — **ноль** записей от ребёнка.
- **Код завершения ОС:** в обоих логах `exit=10` (`REASON_USER_REQUESTED` — смахивание/очистка приложения из недавних, а не краш/ANR/OOM).
- **Старые логи за 20–21 декабря сохранились** (`CLEAR_DEBUG_LOGS` ещё не успела стереть журнал ребёнка). До обрыва автономные блокировки (`ПРЕДПУСК_БЛОК_0МС` Instagram, `ШТОРКА_УВЕДОМЛЕНИЙ` Instagram/Telegram, `ОЧИСТКА_КАРТОЧКИ_В_КАРУСЕЛИ`, `ЛИМИТ_ВРЕМЕНИ` TikTok 99/60) работали исправно.
- **Причина пробуждения в `17:30:17`:** это был **свежий холодный запуск процесса** (`потоки=27`, новый IP `.0.187`), который снял остановленное состояние (`exit=10`). В Firebase первым успел записаться `источник=JOB_PERIODIC` (`17:30:25.892`), а не метка ручного запуска — либо просроченный `JobScheduler` выиграл гонку записи сразу после старта процесса, либо ОС разбудила его в ту же секунду.

### 6.2. Что пропало во втором логе
- Самые ранние записи за `2026-12-20 23:17–23:59` вытеснились лимитом буфера на 125 записей.

### 6.3. Что НОВОГО во втором логе (самое важное доказательство!)
1. **Каскад сбоев прямо при пробуждении (`17:30:17–34`):**
   - `17:30:17.897`: холодный старт `СЕТЬ_ВОССТАНОВЛЕНА [net_avail]`, `IP=192.168.0.187`, `unhealthy=true`, `RAM=9/256МБ`, **`потоки=27`**.
   - `17:30:20.022`: `СТАТУС_ОНЛАЙН`, `17:30:21.285`: `FIREBASE_ПОДКЛЮЧЕН`.
   - `17:30:21.424`: **`JOB_PERIODIC` сорвался: `JobCancellationException: StandaloneCoroutine was cancelled, сбоев=1`** (`RAM=28/256МБ`, **`потоки=76`** — скачок +49 потоков за 4 секунды!).
   - `17:30:30.732`: **Второй срыв `JOB_PERIODIC`: `JobCancellationException: StandaloneCoroutine was cancelled, сбоев=1`** (`RAM=9/256МБ`, **`потоки=74`**).
   - `17:30:31.786`: `FIREBASE_ОШИБКА: Failed to get documents from server` (`kg_devices/122394/commands`).
   - `17:30:32.160`: **`FIREBASE_СБРОС_КАНАЛА [PULSE_FAIL_2] (сбоев подряд=2)`** — принудительный сброс живого gRPC-канала!
   - `17:30:34.537`: сразу после сброса `CHILD_PONG` ушёл в **таймаут `3800 мс`** (`сбоев=3`, `диаг=офлайн/сеть недоступна`, **`потоки=77`**).
2. **Короткая жизнь (3 минуты) и ПОВТОРНЫЙ уход в офлайн:**
   - `17:31:38`, `17:32:38`, `17:33:38`: ребёнок честно отвечал на минутные `PING` родителя (`CHILD_PONG`, батарея `51%`).
   - `17:34:07.989`: родитель прекратил слать `PING`.
   - **`17:55:19.007`:** **`СТАТУС_ОФЛАЙН: Ребёнок #2 перешёл в ОФЛАЙН (последний пакет 1292с назад) | Firebase=1293с назад (ACTIVE, сеть=WIFI, exit=10) | Каналы=НЕТ | LAN=НЕТ`!**
   - То есть **через ~3 минуты после пробуждения (с ~`17:33:46`) ребёнок снова полностью замолчал на 21,5+ минуты** — за всё это время не пришёл ни один самостоятельный пульс в Firebase (ни от `KidsGuardBackgroundService`, ни от `Watchdog`, ни от 15-минутного `JobScheduler`).
   - В `17:58:00.605` команды `PING WAKE` и `REQUEST_DEBUG_LOGS` остались висеть в `PENDING`.

---

## 7. СПИСОК БАГОВ К ИСПРАВЛЕНИЮ (ОТДЕЛЬНО ПОМЕЧЕНО: ЧТО / ЗАЧЕМ / ДЛЯ ЧЕГО БЫЛО / КАК ЧИНИТЬ)

> Все 6 пунктов ниже **подтверждены прямым чтением исходного кода и логами**. Исправлять нужно **все 6** до выпуска новой версии для ребёнка.

---

### 🔴 БАГ #1 — Самоотмена фоновых задач при пробуждении (`KidsGuardBootJobService`)
- **Где в коде:** `app/src/main/java/com/example/service/KidsGuardBootJobService.kt`
  - **строка 47:** `activeWork?.cancel()`
  - **строка 71:** `FirestoreCloudBridge.startChildCommandListener(..., forceRestart = true)`
  - **строка 189:** `onStopJob` вызывает `activeWork?.cancel()` без проверки `params?.jobId`
- **Для чего это делали изначально:** хотели гарантировать, что в `JobService` не выполняются две задачи параллельно.
- **Что происходит на самом деле:** в одном классе `KidsGuardBootJobService` крутятся **4 разные системные задачи** (`JOB_ID_PERIODIC=44083`, `JOB_ID_NETWORK_WAKE=44084`, `JOB_ID_NET_RETURN=44085`, `JOB_ID_EXPEDITED_WAKE=44086`). При пробуждении / появлении сети Android запускает их почти в одну секунду. Новый `onStartJob(...)` вызывает `activeWork?.cancel()` и **убивает уже идущую запись пульса в Firebase прямо на полуслове** (`JobCancellationException: StandaloneCoroutine was cancelled` в `17:30:21` и `17:30:30`). Плюс строка 71 каждый раз рвёт и переподписывает `SnapshotListener` команд (`forceRestart = true`).
- **Зачем исправить:** убрать самосрыв пульсов при пробуждении и лишние переподключения слушателя.
- **Как должно работать / как исправить:**
  1. Убрать `activeWork?.cancel()` в `onStartJob`. Вести учёт активных задач по `jobId` (`ConcurrentHashMap<Int, Job>`) + единый флаг/мьютекс выполняющегося облачного пульса: если свежий пульс уже идёт (или прошёл < 15 с назад), дублирующая задача не убивает первую, а либо дожидается её результата, либо спокойно завершается через `jobFinished(params, false)`.
  2. В `onStopJob(params)` отменять **только** корутину конкретного `params?.jobId`.
  3. На строке 71 заменить `forceRestart = true` на `forceRestart = false` (перезапускать только если слушатель мёртв или сменился код пары).

---

### 🔴 БАГ #2 — Отмена корутины (`CancellationException`) засчитывается как сетевой сбой и сносит рабочий gRPC-канал Firebase
- **Где в коде:** `app/src/main/java/com/example/data/cloud/FirestoreCloudBridge.kt`
  - **строки 778–781:** `catch (e: Exception)` в `publishConfirmedChildPulse(...)`
  - **строки 814–835:** `consecutivePulseFailures += 1` и вызов `resetNetworkChannelIfNeeded(appCtx, "PULSE_FAIL_$consecutivePulseFailures", force = true)`
  - **строки 288–298:** `shouldResetFirestoreNetworkChannel(...)`
  - **строки 466–505:** `resetNetworkChannelIfNeeded(...)` (`disableNetwork()` → `enableNetwork()`)
- **Для чего это делали изначально:** если сокет HTTP/2 завис после смены Wi-Fi роутера и 2 реальных сетевых пульса подряд не дошли, пересоздать gRPC-канал Firestore.
- **Что происходит на самом деле:**
  - В `logStructuredFirestoreError` (строки 600–606) уже есть фильтр `shouldIgnoreFirestoreLogError` для `CancellationException`.
  - **НО** в `publishConfirmedChildPulse` (строка 778) `catch (e: Exception)` **проглатывает `CancellationException`**, возвращает `writeOk = false`, затем строка 814 **накручивает `consecutivePulseFailures`**, строка 817 пишет ложную ошибку `FIREBASE_ПУЛЬС_ОШИБКА`, а при `сбоев=2` (строка 831) **сносит рабочий gRPC-канал** (`FIREBASE_СБРОС_КАНАЛА [PULSE_FAIL_2]` в `17:30:32`).
  - В итоге ровно через 0.4 с после сброса падает чтение `commands` (`Failed to get documents from server`), а `CHILD_PONG` в `17:30:34` уходит в таймаут `3800 мс`.
- **Зачем исправить:** чтобы отмена корутины **никогда** не считалась обрывом сети и не разрушала живое соединение Firebase.
- **Как должно работать / как исправить:**
  1. В `publishConfirmedChildPulse` (перед `catch (e: Exception)` на строке 778) добавить `catch (e: kotlinx.coroutines.CancellationException) { throw e }` — чтобы отмена корректно прерывала корутину без инкремента `consecutivePulseFailures`, без записи `FIREBASE_ПУЛЬС_ОШИБКА` и без сброса gRPC!
  2. Сделать `shouldResetFirestoreNetworkChannel` строже: сбрасывать gRPC только на **реальных** сетевых ошибках/таймаутах (и не сносить канал, если свежий пульс или `SnapshotListener` только что успешно отвечали).
  3. Добавить юнит-тест в `XiaomiStabilityPro19Test.kt`, проверяющий, что `CancellationException` не инкрементирует счётчик сбоев и не вызывает сброс канала.

---

### 🔴 БАГ #3 — Всплеск потоков JVM (`27 → 74–77 → 124–125`) и регулярные `onLowMemory` на телефоне ребёнка
- **Где в коде:**
  - `app/src/main/java/com/example/util/XiaomiDiagnosticsHelper.kt` (**строки 577–587**): `collectRuntimeResourceSummary()` (`RAM=${usedMb}/${maxMb}МБ, потоки=$threads`). *Важно: `RAM=9/256МБ` — это **занятая** память Java Heap из 256 МБ, то есть утечки кучи нет!*
  - `app/src/main/java/com/example/data/cloud/DirectP2pSocketEngine.kt`:
    - **строка 166:** `private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())` (неограниченный `Dispatchers.IO` плодит до 64 потоков + `57` запусков в файле).
    - **строки 244–285:** создаётся несколько отдельных `OkHttpClient` (`vpsHttpClient`, `publicWssDefaultClient`, `cachedNetworkBoundClient`), каждый со своим `Dispatcher` и пулом потоков (`maxRequests = 24`).
    - **строки 1021–1070 и 1841–2025:** `forceResetAllTransports(...)` вызывается каскадом при `net_avail`, `validated_transition`, `link_ip_changed`, `default_net_validated` и др. (защита от дребезга на строке 1023 проверяет **только** `reason == "validated_transition"`!).
    - **строки 2075–2090, 3291–3300, 3540–3547:** параллельный запуск всех `TCP_RELAY_HOSTS`, всех `PUBLIC_WSS_RELAYS`, TCP-сервера LAN и UDP-маяка.
  - Ad-hoc неуправляемые `CoroutineScope(Dispatchers.IO).launch`: `KidsGuardWatchdogReceiver.kt:108`, `BootCompletedReceiver.kt:193,252,314`, `KidsGuardAccessibilityService.kt:691`, `RealtimeCloudRelay.kt:1098`.
- **Для чего это делали изначально:** хотели максимальную избыточность (много параллельных брокеров и мгновенные переподключения при любой смене сети).
- **Что происходит на самом деле:** на холодном старте (`17:30:17`) было **`27`** потоков, за 4 секунды их стало **`74–77`**, а ночью 21 декабря доходило до **`124–125`** (у родителя — всего `20–36`). Это совпадает с серией сигналов **`onLowMemory`** (`23:18`, `23:26`, `00:03`, `00:13`), после чего Xiaomi PowerKeeper/LMK резко агрессивнее душит и выгружает процесс.
- **Зачем исправить:** удерживать процесс ребёнка лёгким (**25–40 потоков**), чтобы Xiaomi не получал `onLowMemory` и не выгружал фоновые службы.
- **Как должно работать / как исправить:**
  1. В `DirectP2pSocketEngine.kt` ограничить параллелизм рабочих задач ребёнка (например, выделенный `Dispatchers.IO.limitedParallelism(8)` вместо голого `Dispatchers.IO`).
  2. Использовать один общий `okhttp3.Dispatcher` (с небольшим лимитом, например `maxRequests = 12, maxRequestsPerHost = 4` для ребёнка) и общую `ConnectionPool` вместо отдельных диспетчеров в `vpsHttpClient`, `publicWssDefaultClient`, `cachedNetworkBoundClient`.
  3. Расширить debounce/cooldown на `forceResetAllTransports(...)` (строка 1023) не только на `validated_transition`, но и на каскад `net_avail` / `default_net_validated` / `link_ip_changed` в пределах `3–4 с`, если сокеты уже переподключаются.
  4. Заменить разовые `CoroutineScope(Dispatchers.IO).launch` в ресиверах на единый переиспользуемый `SupervisorJob`-scope.

---

### 🔴 БАГ #4 — Повторный уход ребёнка в офлайн через 3 минуты без пингов родителя (`1293 с` молчания в Firebase)
- **Где в коде:**
  - `app/src/main/java/com/example/service/KidsGuardBackgroundService.kt` (**строки 1397–1480** — цикл `FGS_LOOP_ACTIVE` / `FGS_LOOP_SLEEP`, **строки 436–527** — `runDozeKeepalivePulse`)
  - `app/src/main/java/com/example/receiver/KidsGuardWatchdogReceiver.kt` (**строки 51–105, 233–245**)
  - `app/src/main/java/com/example/service/KidsGuardBootJobService.kt` (**строки 39–186**)
- **Для чего это делали изначально:** ребёнок должен самостоятельно подтверждать онлайн в Firebase каждые 3 мин при включённом экране и каждые 9 мин в спящем режиме — даже если приложение родителя полностью закрыто.
- **Что происходит на самом деле (доказано Логом 2):**
  - В `17:30:20` ребёнок вышел на связь и отвечал на минутные `PING` родителя (`17:31:38`, `17:32:38`, `17:33:38`).
  - После `17:34:07` родитель перестал слать `PING`.
  - В `17:55:19` родитель зафиксировал **ОФЛАЙН**: последний пакет и последний пульс Firebase были **`1293 с` назад (~`17:33:46`)**, каналы `НЕТ`, `LAN=НЕТ`. За **21,5 минуты** не прошёл **ни один** самостоятельный пульс ребёнка (при `battery=51%`, `WIFI`, `exit=10`)!
  - Плюс в логе за `17:30` вообще не появилась строка `ПРИЧИНА_ОСТАНОВКИ_ФОНА` (хотя в Firebase пришло `exit=10`), то есть диагностика причины остановки при старте через `JOB_PERIODIC` / `WATCHDOG` не записалась в локальный лог.
- **Зачем исправить:** связь ребёнка не должна зависеть от того, шлёт ли родитель `PING`.
- **Как должно работать / как исправить:**
  1. Убедиться (вместе с фиксами Бага #5 и Бага #6!), что `FGS_LOOP_ACTIVE` (`180 с`), `FGS_LOOP_SLEEP` (`540 с`), `WatchdogReceiver` и `JobScheduler` гарантированно доходят до `publishConfirmedChildPulse` без зависимости от `PING` родителя.
  2. Проверить `KidsGuardBackgroundService.kt:686`: `FGS_BOOT_START` сейчас вызывается **до** ожидания `while (isActive && !isDeviceStorageUnlocked())` (строка 701) — после разблокировки в Direct Boot сделать явный повторный `FGS_UNLOCKED_START` пульс.
  3. Вызывать `XiaomiDiagnosticsHelper.logLastExitReasonIfNew(...)` (запись `ПРИЧИНА_ОСТАНОВКИ_ФОНА`) не только из `MainActivity`, но и при холодном старте в `KidsGuardBackgroundService` / `KidsGuardBootJobService` / `WatchdogReceiver`.
  4. Логировать срабатывания `Watchdog` и `JOB_PERIODIC` (хотя бы при пропуске, ошибке или раз в 15–30 мин), чтобы по удалённому логу было точно видно: просыпались ли системные таймеры или Xiaomi полностью заморозил процесс.

---

### 🔴 БАГ #5 (ОБНАРУЖЕН ПРИ ГЛУБОКОЙ ПЕРЕПРОВЕРКЕ!) — `KidsGuardBackgroundService` использует обычный `Job()` вместо `SupervisorJob()`
- **Где в коде:** `app/src/main/java/com/example/service/KidsGuardBackgroundService.kt`, **строка 42**:
  ```kotlin
  private val serviceScope = CoroutineScope(Dispatchers.Default + Job())
  ```
  *(Для сравнения: в `KidsGuardAccessibilityService.kt:862` сделано правильно — `SupervisorJob() + serviceExceptionHandler`!)*
- **Для чего это делали изначально:** нужен был scope для всех фоновых циклов Foreground-службы.
- **Что происходит на самом деле (КРИТИЧНО!):**
  - При использовании обычного **`Job()` без `SupervisorJob()` и без `CoroutineExceptionHandler`** любое **одно** неперехваченное исключение в **любой** дочерней корутине (`startProtectionLoops`, `observeRemoteCommands`, `wakeSocketAndSendHeartbeatNow`, `runDozeKeepalivePulse`, `ScreenShotManager` callback и т. д.) **навсегда отменяет весь `serviceScope`**!
  - При этом сам Android-сервис остаётся «живым»: **`KidsGuardBackgroundService.isRunning == true`** и **`instance != null`**!
  - Далее, когда срабатывает `KidsGuardWatchdogReceiver` (**строка 86**: `if (bgServiceRunning && KidsGuardBackgroundService.instance != null)`), он вызывает `triggerKeepalivePulse` → `runDozeKeepalivePulse` → `serviceScope.launch(Dispatchers.IO)` — корутина **молча не запускается на мёртвом `serviceScope`** и возвращает управление!
  - Получается **«зомби-служба»**: внешне FGS вроде работает, уведомление висит, Watchdog считает что всё передано в FGS и выходит (`return` на строке 88), а **ни один пульс в Firebase и ни одна команда больше не выполняются!**
- **Зачем исправить:** одна из самых вероятных причин «молчащей» фоновой службы на ребёнке.
- **Как должно работать / как исправить:**
  1. Заменить строку 42 на:
     ```kotlin
     private val serviceExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
       Log.e(TAG, "Recovered uncaught KidsGuardBackgroundService coroutine error: ${throwable.message}", throwable)
     }
     private val serviceScope = CoroutineScope(Dispatchers.Default + kotlinx.coroutines.SupervisorJob() + serviceExceptionHandler)
     ```
  2. В `KidsGuardWatchdogReceiver` (строка 86) дополнительно проверять, что `KidsGuardBackgroundService.isScopeActive()` (`serviceScope.isActive`), прежде чем доверять ему пульс и делать ранний `return`.

---

### 🔴 БАГ #6 (ОБНАРУЖЕН ПРИ ГЛУБОКОЙ ПЕРЕПРОВЕРКЕ!) — Утечка всех циклов `KidsGuardBackgroundService` в `onDestroy()` (нет `serviceScope.cancel()`)
- **Где в коде:** `app/src/main/java/com/example/service/KidsGuardBackgroundService.kt`, **строки 2581–2617** (`override fun onDestroy()`).
- **Для чего это делали изначально:** при остановке FGS системой (MIUI/LMK) сервис очищает ресиверы, отпускает `WifiLock` и планирует перезапуск через `Watchdog (15 с)` + `JobScheduler (5 с)`.
- **Что происходит на самом деле (КРИТИЧНО!):**
  - В `onDestroy()` **нигде не вызывается `serviceScope.cancel()`**!
  - Каждый раз, когда Android/MIUI пересоздаёт `KidsGuardBackgroundService` (например, после `onTaskRemoved`, смены прав или рестарта службы в рамках одного процесса), **все старые бесконечные циклы `while (isActive)`** из `startProtectionLoops()` (цикл активных приложений, цикл usage, цикл батареи и Firebase-пульса, Room Flow-коллектор `observeRemoteCommands`) **НЕ останавливаются и продолжают жить в фоне параллельно с новым экземпляром сервиса!**
  - После 2–3 пересозданий службы процесс получает **дублированные бесконечные циклы, дублированные Room-коллекторы и лавинообразный рост потоков (`74 → 125`) + `onLowMemory`!**
- **Зачем исправить:** гарантированно остановить утечку корутин, потоков и памяти при каждом перезапуске фоновой службы.
- **Как должно работать / как исправить:**
  1. В `KidsGuardBackgroundService.onDestroy()` обязательно вызывать `serviceScope.cancel()` (и останавливать локацию `stopGpsTracking()`).
  2. Добавить юнит-тест / проверку жизненного цикла, что повторный старт/пересоздание службы не оставляет живыми старые корутины.

---

### 🟡 Сопутствующие замечания (не главная причина офлайна, но важно знать)

1. **`exit=10` (`REASON_USER_REQUESTED`) на Xiaomi:**
   - Кроме программных фиксов #1–#6, после обновления APK пользователю нужно один раз поставить **«Замок 🔒»** на карточке KidsGuard в списке недавних приложений на Xiaomi ребёнка — иначе при ручном смахивании MIUI может перевести приложение в остановленное состояние (stopped-state).
2. **Дубли `GPS_ПОЛУЧЕН` каждые 3–5 секунд (`40.38860, 49.96431`) при `GPS=ВЫКЛ`:**
   - В логах видны потому, что ребёнок ещё на **Pro 26**. В репозитории уже реализован **Pro 27** с 50м-фильтром движения и кластеризацией стоянок (`LiveLocationTracker.kt`) — он попадёт ребёнку вместе со следующей сборкой.
3. **Небезопасный TLS trust-all в `DirectP2pSocketEngine.kt` (строки 265–277):**
   - Используется trust-all `X509TrustManager` и `hostnameVerifier { _, _ -> true }`. Стоит проверить и по возможности сузить обход только до пользовательских self-signed VPS/LAN, не отключая проверку сертификатов для публичных брокеров.
4. **Безобидные строки в логах (не считать ошибкой):**
   - `LAN_ХОСТ_ОТКЛОНЁН: 192.168.1.70:49152` — нормальное отклонение второго телефона родителя / чужого хоста.
5. **Рассинхрон копий `hosts_blocker.py`:**
   - `app/src/main/assets/hosts_blocker.py` (612 КБ) и `public/hosts_blocker.py` (574 КБ) отличаются по размеру; если будете трогать ПК-агент — синхронизируйте все копии с корневым `hosts_blocker.py`.

---

## 8. Инварианты — что НЕЛЬЗЯ сломать при правках

1. **Direct Boot barrier (Pro 24):** никаких обращений к Firebase Firestore и Room до `isUserUnlockedNow(appContext) == true` (иначе краш `SQLiteCantOpenDatabaseException code 14`).
2. **Единая подпись APK (`debug.keystore.base64`) и `applicationId`:** не менять `com.aistudio.kidsguard.pvrtqx` и логику `debug.keystore`. При новом релизе увеличивать `VERSION_CODE` и `VERSION_BUILD` в `/version.properties` (следующая версия: `VERSION_CODE=10228`, `VERSION_BUILD=28` → `3.3.37 Pro 28`).
3. **Синхронизация с `firestore.rules`:** любые новые поля в `/kg_devices/{code}` (или подколлекциях) сломают запись `PERMISSION_DENIED`, если не добавить их в `hasOnly(...)` в `firestore.rules` и не задеплоить правила.
4. **Авторитетность переключателей родителя:** телеметрия ребёнка никогда не перетирает `allowMobileData`, `gpsTrackingEnabled`, `networkLocationEnabled`, `studyModeActive`, `dailyScreenLimitMinutes`.
5. **MQTT `retain = false`** для команд, чата, сирены и телеметрии.
6. **Точное сопряжение только по 6-значному `pairingCode`** (никакого склеивания по имени ребёнка).
7. **Не ломать Pro 27 50м-фильтр геолокации** и не нарушать строгий ES5 + синхронизацию `public/` для Lampa TV (`lampa.js`, `kidsguard_lampa.js`, `lampa_version.json`).
8. **Не добавлять `startForegroundService()` в `KidsGuardApplication.onCreate()`** (Android 12–16 запрещает ранний FGS-старт из `Application.onCreate`).

---

## 9. Сборка, тестирование и доставка

### Автосборка через GitHub Actions (при каждом `push` в `main`)
1. **`.github/workflows/build-apk.yml`:**
   - JDK 21 + Gradle `9.3.1` (`gradle/actions/setup-gradle@v4`).
   - Декодирует `debug.keystore.base64` → `debug.keystore`.
   - Запускает `gradle :app:assembleDebug --no-daemon --stacktrace`.
   - Публикует `KidsGuard-latest.apk` в GitHub Release `latest`:
     `https://github.com/donmax76/KidsGuard2/releases/latest/download/KidsGuard-latest.apk`
   - Также собирает `hosts_blocker.exe` (`KidsGuard-PC-Agent`) и `KidsGuardParent.exe` (`KidsGuard-Parent-Windows`).
2. **`.github/workflows/deploy-lampa-plugin.yml`:**
   - Публикует плагин Lampa на GitHub Pages и сбрасывает кэш jsDelivr.
   - Постоянные ссылки для телевизора:
     - `https://cdn.jsdelivr.net/gh/donmax76/KidsGuard2@main/lampa.js`
     - `https://donmax76.github.io/KidsGuard2/lampa.js`

### Проверки перед пушем
- Android unit-тесты (включая `XiaomiStabilityPro19Test.kt`): `gradle :app:testDebugUnitTest` (при наличии SDK/Gradle).
- Если менялись файлы Lampa: проверка ES5 + совпадение копий в корне и `public/`.
- Если менялся `hosts_blocker.py`: `python -m py_compile hosts_blocker.py` + синхронизация всех копий.

---

## 10. Пошаговый план работы для нового AI-агента (с чего начать сразу)

1. **Прочитать 5 ключевых файлов** (в указанных местах):
   - `app/src/main/java/com/example/service/KidsGuardBackgroundService.kt` (стр. `40–55`, `192–253`, `427–527`, `670–710`, `1396–1482`, `2580–2620`, `2653–2720`)
   - `app/src/main/java/com/example/service/KidsGuardBootJobService.kt` (весь файл — 313 строк)
   - `app/src/main/java/com/example/data/cloud/FirestoreCloudBridge.kt` (стр. `284–315`, `462–520`, `600–640`, `649–840`, `980–1050`)
   - `app/src/main/java/com/example/receiver/KidsGuardWatchdogReceiver.kt` (весь файл — 292 строки)
   - `app/src/main/java/com/example/data/cloud/DirectP2pSocketEngine.kt` (стр. `160–295`, `1015–1100`, `1840–2140`, `3290–3565`)
2. **Исправить Баг #5 и Баг #6** (`KidsGuardBackgroundService.kt`: `SupervisorJob() + CoroutineExceptionHandler` на стр. 42, `serviceScope.cancel()` в `onDestroy()` на стр. 2581, проверка `isScopeActive()` в `KidsGuardWatchdogReceiver`).
3. **Исправить Баг #1** (`KidsGuardBootJobService.kt`: убрать слепой `activeWork?.cancel()`, разделить учёт по `jobId` + дедупликация пульса, `forceRestart = false` на стр. 71).
4. **Исправить Баг #2** (`FirestoreCloudBridge.kt`: корректно пробрасывать `CancellationException` в `publishConfirmedChildPulse`, не накручивать `consecutivePulseFailures` и не сносить живой gRPC-канал).
5. **Исправить Баг #3** (`DirectP2pSocketEngine.kt` и ресиверы: ограничить пул потоков через `limitedParallelism`, объединить `OkHttpClient` Dispatcher, расширить debounce на `forceResetAllTransports`, убрать разовые `CoroutineScope(Dispatchers.IO)`).
6. **Исправить Баг #4** (гарантировать самостоятельный регулярный Firebase-пульс ребёнка без зависимости от `PING` родителя + запись `ПРИЧИНА_ОСТАНОВКИ_ФОНА` и диагностика срабатываний `Watchdog`/`JobScheduler` при холодном старте + повторный пульс после Direct Boot unlock).
7. **Добавить unit-тесты** на все 6 исправлений в `app/src/test/java/com/example/XiaomiStabilityPro19Test.kt`.
8. **Обновить `/version.properties`** (`VERSION_CODE=10228`, `VERSION_BUILD=28`), проверить сборку и выдать пользователю **краткий понятный отчёт на русском языке** (+ напомнить про установку **«Замка 🔒»** в недавних на Xiaomi ребёнка после разового обновления).
