# Master Plan: Quell — Мобильный браузер на Rust + GeckoView (Android) — V1

**Название:** `Quell` (`Quell Browser`) · **Package ID:** `org.quell.browser`  
**Утверждённый логотип:** `Orbit Plume` (крыло-перо внутри разомкнутой дуги сети/глобуса, чистый векторный SVG).

Единый план-спецификация со всеми архитектурными решениями, результатами анализа открытых браузеров (Axiom, Firefox Fenix/Focus/Iceraven/IronFox, Chromium/Cromite/Brave, EinkBro), бюджетами ОЗУ, утверждённой дизайн-системой, картой подключения кода к экранам и пошаговым списком задач.

---

## 1. Цель и ключевые требования

Собрать быстрый, минималистичный и кастомизируемый мобильный браузер для **Android (`arm64-v8a`)**:
1. **Минимум ОЗУ** — реальная экономия против Firefox (Fenix) и Chrome без блокировщика, без провалов на Android 14+.
2. **Высокая скорость** — тонкий нативный UI, ядро логики на Rust (без GC-пауз JVM), встроенная фильтрация рекламы до рендера.
3. **Поддержка расширений обеих экосистем** — нативные расширения **Firefox (`.xpi`, MV2 + MV3)** + импорт **Chrome (`.crx`, CRX3)** через Rust-конвертер по «зеркальной» схеме Axiom.
4. **Чистый, прозрачный, кастомизируемый дизайн** — утверждён на базе [demo-5-vivaldi-modular.html](design-demos/demo-5-vivaldi-modular.html) (только визуальная система, **ноль демо-данных**).

> **Жёсткое правило изоляции демо-данных:**  
> Папка `design-demos/` является **исключительно визуальным референсом** и никогда не включается в сборку приложения. Все списки (подсказки, вкладки, закладки, история, расширения, загрузки) на старте приложения **пустые** и наполняются только из реального `core-storage` (SQLite) и `GeckoView`.

---

## 2. Архитектура и выбор стека

### 2.1. Почему GeckoView + Rust (UniFFI) + плоские Android View
- **Рендеринг и WebExtensions:** `Mozilla GeckoView` (AAR) — единственный встраиваемый движок на Android, дающий полноценные расширения Firefox из коробки (без форка 30+ ГБ Chromium и без потери расширений, как в Android System WebView / Servo).
- **Ядро логики (`rust-core`, ~65–70% нашего собственного кода):** Cargo Workspace, кросс-компиляция под `aarch64-linux-android` через `cargo-ndk` + **UniFFI** (автогенерация типобезопасных Kotlin-биндингов без ручного JNI).
- **Android-оболочка (`android-app`, ~25–30% кода):** тонкий Kotlin-слой на **плоских Android `View` + `ViewBinding`** — **без** `mozilla/android-components`, **без** Jetpack Compose, **без** `OkHttp`/`Retrofit`/`Gson`, **без** Glean/Sentry/Nimbus/телеметрии.
- **Граница ответственности (что НЕ переносим в Rust):** нативные Android `View`/анимации/клавиатура/`RenderEffect`-блюр, тонкий `GeckoHost` (Java/Kotlin API Mozilla) и системные Android Intent (выбор файла из галереи, шаринг, `DownloadManager`).

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ Android UI Layer (Kotlin + плоские Android View / ViewBinding)          │
│ Экраны: WallpaperHome · WebViewport · SearchOverlay · TabsOverlay       │
│         PanelSheet · AppearanceSheet · BrowserMenu                      │
└───────────────┬─────────────────────────────────────────┬───────────────┘
                │ UniFFI (Kotlin <-> Rust FFI)            │ GeckoView API
┌───────────────▼───────────────────────┐   ┌─────────────▼───────────────┐
│ Rust Core (Cargo Workspace, ~65-70%)  │   │ GeckoHost (Kotlin wrapper)  │
│  ├─ core-storage (SQLite WAL + FTS5)  │   │  ├─ GeckoRuntime + YAML     │
│  ├─ memory-governor (+ YAML gen)      │   │  ├─ GeckoSession pool       │
│  ├─ adblock-net (adblock-rust)        │   │  ├─ WebExtensionController  │
│  ├─ net-fetch (ureq + rustls)         │   │  └─ Media/Download/Prompts  │
│  ├─ omnibox-sec (URL + anti-tracking) │   └─────────────────────────────┘
│  ├─ media-assets (WebP + disk LRU)    │
│  ├─ ext-converter (CRX3 -> XPI)       │
│  └─ theme-store (Настройки дизайна)   │
└───────────────────────────────────────┘
```

### 2.2. Карта модулей (Capability Map)

| Module ID | Слой | Ответственность | Зависит от |
|---|---|---|---|
| `core-storage` | Rust (`rusqlite` + FTS5) | Профиль, вкладки + `SessionState`, история, закладки, загрузки, настройки темы, белый список сна | — |
| `theme-store` | Rust (`serde`) | Типизированная модель кастомизации (обои, прозрачность, тема, акцент, позиция бара, вид вкладок/экспресс-панели) | `core-storage` |
| `omnibox-sec` | Rust (`url`) | URL-резолвер (URL vs поиск), очистка трекинг-меток (`utm_*`, `fbclid`, `yclid`), блокировка опасных URI-схем, ранжирование подсказок | `core-storage` |
| `net-fetch` | Rust (`ureq` + `rustls`) | Все фоновые HTTP-запросы без `OkHttp`/`Retrofit`: подсказки поиска, обновление списков EasyList/RuAdList, API AMO и скачивание `.xpi`/`.crx` | — |
| `media-assets` | Rust (`image` + WebP/JPEG) | Ресайз и сжатие кастомных обоев (без пика +40–60 МБ в JVM) и миниатюр вкладок, дисковый LRU-кэш фавиконок и превью | `core-storage` |
| `memory-governor` | Rust | Лимит живых `GeckoSession`, LRU-выгрузка, защита вкладок со звуком/текстом (`DRAFT_TRACKER`), генератор `geckoview-config.yaml` под пресет ОЗУ | `core-storage` |
| `adblock-net` | Rust (`adblock-rust`, `miniz_oxide`) | Сжатые списки EasyList + RuAdList, быстрый матчинг URL (< 0.1 мс), точечные косметические селекторы | `core-storage`, `net-fetch` |
| `ext-converter` | Rust (`prost`, `ring`, `spki`, `sha2`, `zip`, `serde_json`) | Реестр расширений, проверка SHA-256 AMO `.xpi`, криптопроверка CRX3 и конвертер Chrome `.crx` → `.xpi` + `chrome_shim.js` | `core-storage`, `net-fetch` |
| `ffi-bridge` | Rust (`uniffi`) | Единый публичный контракт для Kotlin (`BrowserCore` + модели + эффекты) | все Rust-модули |
| `gecko-host` | Kotlin + GeckoView | Инициализация `GeckoRuntime` по сгенерированному Rust YAML, пул `GeckoSession`, `WebExtensionController`, системное adblock-расширение | `ffi-bridge` |
| `android-ui` | Kotlin (Android View) | Реализация всех 6 экранов по дизайн-системе, биндинг к `BrowserCore` и `GeckoHost` | `ffi-bridge`, `gecko-host` |

**Порядок сборки:** `core-storage`, `net-fetch` → `theme-store`, `omnibox-sec`, `media-assets`, `memory-governor`, `adblock-net`, `ext-converter` → `ffi-bridge` → `gecko-host` → `android-ui`.

---

## 3. Оптимизация ОЗУ и целевые бюджеты (Constraints)

На основе разбора реального кода открытых Android-браузеров (`mozilla-firefox/firefox`, Focus, Iceraven, IronFox, Cromite, Brave, EinkBro, Axiom):

### 3.1. 7 обязательных механизмов экономии ОЗУ
1. **Проактивный `MemoryGovernor` в Rust (обход сломанного `onTrimMemory` на Android 14+):**
   - В Fenix `TrimMemoryMiddleware.kt` ждёт `TRIM_MEMORY_RUNNING_CRITICAL`, который Android 14+ перестал присылать (Bug 1909473).
   - Наш `MemoryGovernor` сам контролирует пул:
     - при уходе вкладки в фон **мгновенно** вызывает `geckoSession.setActive(false)` (сброс GPU-поверхности и понижение приоритета процесса для `lmkd`);
     - держит жёсткий лимит живых `GeckoSession`: **1 активная + 1 тёплая** (пресет *«Минимум ОЗУ»*) или **1 активная + 2 тёплые** (пресет *«Баланс»*);
     - всё сверх лимита — сохраняет `SessionState` + `scrollY` в SQLite и вызывает **`geckoSession.close()`**;
     - **не усыпляет** вкладку, если в ней играет звук, пользователь начал печатать текст (`DRAFT_TRACKER` как в Axiom) или сайт в белом списке.
2. **Тюнинг Gecko через `geckoview-config.yaml` (`GeckoRuntimeSettings.configFilePath`):**
   - `dom.ipc.keepProcessesAlive.extension: 0` — если у пользователя **0 включённых расширений**, отдельный процесс расширений не держится живым (-25…45 МБ).
   - Пресет «Минимум ОЗУ»: `dom.ipc.keepProcessesAlive.web: 0`, `dom.ipc.processPrelaunch.enabled: false`, ограничение `dom.ipc.processCount.webIsolated`.
   - Урезание кэшей: `browser.cache.memory.capacity` (ограниченный потолок), `browser.sessionhistory.max_total_viewers: 1` (вместо 6-минутного bfcache).
   - Отключение фоновой предзагрузки и телеметрии: `network.prefetch-next: false`, `network.http.speculative-parallel-limit: 0`, отключённый crash/telemetry репортинг.
3. **Встроенный `adblock-rust` по умолчанию:**
   - Движок Brave (`adblock` crate) с EasyList + RuAdList, сжатыми `miniz_oxide` в `build.rs`.
   - Занимает ~5–12 МБ в Rust вместо ~60–110 МБ на uBlock Origin как расширение, режет рекламные скрипты/фреймы до создания DOM (-30–45% ОЗУ на тяжёлых сайтах).
   - Косметика применяется точечно через `adoptedStyleSheets` только для классов/ID, найденных на странице (как в Axiom).
4. **Отказ от тяжёлого JVM-слоя:** никаких `android-components`, Compose, `OkHttp`/`Retrofit`/`Gson`, кэшей лент и синхронизации (-10…20 МБ постоянной памяти и быстрее холодный старт).
5. **Контроль обоев, фавиконок и миниатюр вкладок в Rust (`media-assets`):**
   - Кастомные 12МП обои из галереи ресайзятся и сжимаются в WebP **внутри Rust**, убирая пики +40–60 МБ в Android ART.
   - В режиме **«Список (0 МБ превью)»** скриншоты вкладок вообще не снимаются и не хранятся.
   - В режиме **«Карточки 2×2»** превью сжимаются в мелкий WebP/JPEG через Rust с дисковым LRU-кэшем и жёстким RAM-кэшем ≤ 3 МБ.
6. **Ленивое восстановление сессии:** при старте поднимается ровно **1 активная вкладка** (или стартовый экран с обоями — тогда вообще 0 живых content-процессов до первого перехода!).
7. **Релизная оптимизация сборки:** Rust `opt-level = "z"`, `lto = true`, `codegen-units = 1`, `strip = true`, `panic = "abort"`, R8/ProGuard для Kotlin, ABI split только под `arm64-v8a`.

### 3.2. Измеримые целевые бюджеты (Total PSS всех процессов по `dumpsys meminfo`)

| Метрика / Сценарий | Целевой потолок (V1) | Проверка |
|---|---|---|
| Холодный старт до интерактивной адресной строки | **< 550 мс** | `am start -W` / Macrobenchmark |
| Пустой старт (стартовые обои, 0 расширений) | **75–115 МБ PSS** | `dumpsys meminfo` (все процессы пакета) |
| 1 обычная вкладка (без расширений) | **130–185 МБ PSS** | `dumpsys meminfo` |
| 1 тяжёлый сайт с рекламой (с `adblock-rust`) | **165–235 МБ PSS** | `dumpsys meminfo` |
| Активная сессия: 15 вкладок (Android 14+, 0 расширений, режим «Список 0 МБ») | **190–265 МБ PSS** | Стресс-тест переключений + `dumpsys meminfo` |
| 2–3 включённых расширения сверх базы | **+40–75 МБ PSS** | Сравнительный замер до/после |

*(Первая реальная проверка выполняется сразу на **Checkpoint 1**, до написания остальных фич.)*

---

## 4. Поддержка расширений (Зеркальная схема Axiom)

### 4.1. Firefox WebExtensions (`.xpi`, MV2 + MV3) — нативно (~90–95%)
- Установка через `GeckoRuntime.webExtensionController`:
  - напрямую по ссылке со страницы `addons.mozilla.org` (Kotlin получает метаданные API v5, Rust сверяет SHA-256 файла);
  - из локального `.xpi` файла.
- UI управления: список в шторке «Панель → Расширения», включение/выключение, удаление, открытие `action` / `browser_action` popup в отдельном лёгком `GeckoSession` внутри BottomSheet, открытие `options_ui` во вкладке.

### 4.2. Chrome Web Store (`.crx`, CRX3) — через Rust-конвертер (~50–70%)
По проверенному принципу `crx.rs` + зеркального `firefox.rs` из Axiom:
1. **Проверка подписи CRX3 в Rust** (`ext-converter/src/lib.rs`). Ограниченный разбор Protobuf, проверка RSA PKCS#1 v1.5 и ECDSA P-256 через `rsa`, `p256` и `sha2`. Для CWS обязательны совпадение запрошенного ID, подпись автора и подпись магазина по [производственному ключу Chromium](https://chromium.googlesource.com/chromium/src/+/main/components/crx_file/crx_verifier.cc). Для локального CRX3 проверяется автор.
2. **Анализ совместимости до установки:** сканирование `permissions` и манифеста; если расширение требует Chrome-only API (`sidePanel`, `offscreen`, `nativeMessaging`, `chrome.identity` и др.), показываем пользователю честный список ограничений **до** подтверждения установки.
3. **Адаптация `manifest.json` → Gecko `.xpi`:**
   - генерация детерминированного `browser_specific_settings.gecko.id` из ID расширения (настройки сохраняются при обновлениях);
   - удаление несовместимых Chrome-only ключей (`key`, `update_url`, `minimum_chrome_version`);
   - адаптация `background.service_worker` → event page (`background.scripts`) при необходимости для мобильного GeckoView;
   - подкладывание лёгкой JS-прослойки `chrome_shim.js` (выравнивание мелких отличий `chrome.*` / `browser.*`);
   - упаковка в локальный `.xpi` и передача в `WebExtensionController.install(...)`.

---

## 5. Утверждённая дизайн-система (только токены и геометрия, без демо-данных)

Извлечено исключительно из утверждённой финальной версии [demo-5-vivaldi-modular.html](design-demos/demo-5-vivaldi-modular.html). **Никаких зашитых сайтов, текстов или логотипов сторонних браузеров.**

### 5.1. Цветовые токены

| Токен | Dark (по умолчанию) | OLED | Light |
|---|---|---|---|
| `chromeBase` | `#1B1C20` | `#0C0D10` | `#F2F3F7` |
| `sheetBase` | `#141518` | `#09090C` | `#FAFBFD` |
| `cardBase` | `#22242A` | `#111216` | `#E7E9F0` |
| `cardInner` | `#131418` | `#050507` | `#FFFFFF` |
| `textPrimary` | `#EEF0F4` | `#EEF0F4` | `#14161C` |
| `textMuted` | `#9397A3` | `#9397A3` | `#5D6270` |
| `divider` | `rgba(255,255,255, 0.09)` | `rgba(255,255,255, 0.11)` | `rgba(20,22,28, 0.11)` |
| `dividerStrong` | `rgba(255,255,255, 0.14)` | `rgba(255,255,255, 0.16)` | `rgba(20,22,28, 0.16)` |
| `accent` *(по умолчанию)* | **`#FFFFFF`** | **`#FFFFFF`** | **`#14161C`** |
| `accentOn` *(текст на акценте)* | **`#0C0D10`** | **`#0C0D10`** | **`#FFFFFF`** |

- **Опциональные акценты в настройках:** `#FFFFFF` (Белый — дефолт), `#8AB4F8` (Голубой), `#E0434B` (Красный), `#34D399` (Изумруд), `#F59E0B` (Янтарь).
- **Прозрачность UI (`uiAlpha`):** диапазон `0.25..1.0`, по умолчанию `0.70`.
  - На Android 12+ (API 31+): `RenderEffect.createBlurEffect(18dp)` + полупрозрачная заливка `chromeBase` с альфой `uiAlpha`.
  - На Android 10–11 (fallback без тяжёлого RenderScript): чистая полупрозрачная заливка с чуть повышенной плотностью (`max(uiAlpha, 0.82)`).

### 5.2. Обои по умолчанию и утверждённый логотип (`Quell · Orbit Plume`)
- **Фон по умолчанию:** спокойный тёмно-серый матовый градиент (`#2A2C30` в центре → `#212226` → `#1A1B1F` к краям).
- **Центральный логотип (`Orbit Plume`):** полупрозрачный монохромный знак (`rgba(255,255,255,0.34)`) + опциональная подпись `QUELL` (`letter-spacing: 0.26em`) ровно по центру экрана.
- **Канонический вектор логотипа (для `ic_quell_mark.xml` и `ic_launcher_foreground.xml`, `viewBox="0 0 64 64"`):**
  ```xml
  <svg viewBox="0 0 64 64" fill="none" xmlns="http://www.w3.org/2000/svg">
    <path d="M47.5 41.5A20 20 0 1 1 38 12.8" stroke="currentColor" stroke-width="3.6" stroke-linecap="round"/>
    <path d="M53 13C42 14 31 20 25 31L31 32L24 38C30 40 38 38 44 33L42 28L47 29C51 24 53 18 53 13Z" fill="currentColor"/>
  </svg>
  ```
- **Иконка приложения (Adaptive Icon):** тёмный фон `#141519` → `#25272D` + белый знак `#FFFFFF` (плюс монохромный слой `monochrome` для Android 13+ themed icons).
- **Кастомные обои:** загружаются пользователем из галереи (сохраняются локально в `filesDir/wallpaper.webp` под разрешение экрана, чтобы не держать в памяти 12-мегапиксельный оригинал!). При наличии кастомных обоев логотип по центру **автоматически скрывается**; при сбросе — возвращается.
- Поверх обоев — слой затемнения `wpDim` (`0.0..0.7`, по умолчанию `0.0`).

### 5.3. Геометрия, панели и фирменная иконография (VectorDrawable `1.75–1.9dp`)
- **Верхняя панель (прозрачная поверх обоев):**
  - Капсула ввода (`height: 46dp`, `radius: 999dp`, `paddingStart: 14dp`, `paddingEnd: 18dp`, `gap: 12dp`): слева иконка выбранного поисковика + стрелка `▾`, текст «Введите запрос или адрес».
  - Справа 2 круглые полупрозрачные кнопки (`42dp`, `radius: 999dp`): **Модули/Расширения** (4 геометрических блока с плюсом) и **Меню** (`⋮` — **без логотипов сторонних браузеров**).
- **Нижняя панель (парящая прозрачная капсула):**
  - `height: 54dp`, `radius: 999dp`, отступы `12dp` по краям и снизу (+ `navigationBars` inset).
  - Ровно **5 равномерных кнопок без фоновой подсветки на поиске**:
    1. Панель-шторка (иконка слоёв);
    2. Назад (стрелка со стеблем);
    3. Поиск (лупа — **без пузырька/подсветки**);
    4. Вперёд (стрелка со стеблем, `alpha 0.34` если недоступно);
    5. Счётчик вкладок (скруглённый бейдж `7dp` с числом).
- **Оверлей поиска (сегментированный «распил» блоков):**
  - Капсула ввода (`height: 52dp`, `radius: 999dp`, отступы по бокам `12dp`). Кнопка **`×`** внутри капсулы **стирает весь введённый текст** (и НЕ закрывает оверлей поиска; закрытие — системным «Назад» или тапом по пустому фону ниже списка).
  - Ниже — зазор `6dp` и список подсказок, где **каждая строка — отдельный блок строго той же ширины и высоты `52dp`** с видимым зазором `3dp`:
    - первая строка: `18dp, 18dp, 4dp, 4dp`;
    - средние строки: `4dp`;
    - последняя строка: `4dp, 4dp, 18dp, 18dp`;
    - единственная строка: `18dp`.
- **Позиция строки ввода:** переключается между **«Сверху»** (по умолчанию) и **«Снизу»** (над нижней капсульной панелью).

---

## 6. Карта подключения кода к экранам (Screen-to-Code Wiring)

Чтобы при разработке UI был **тонкой проекцией реального состояния Rust и GeckoView** (и ничего не дублировалось), фиксируем жёсткий Z-order и контракты для каждого экрана.

### 6.1. Иерархия слоёв в `MainActivity` (одна Activity, плоский `FrameLayout`)

```text
Layer 0 (задний фон): WallpaperView (ImageView + ScrimView + DefaultLogoView)
Layer 1 (контент):    GeckoViewContainer (visibility = GONE на Новой вкладке, VISIBLE на веб-странице)
Layer 2 (хром):       BrowserChromeOverlay (TopCapsuleBar + OptionalSpeedDial + BottomCapsuleDock)
Layer 3 (шторки):     PanelBottomSheet / AppearanceBottomSheet / ExtensionPopupSheet
Layer 4 (оверлеи):    SearchOverlay / TabsOverlay / BrowserMenuPopup
```

> **Ключевой момент для ОЗУ и прозрачности:**
> - Когда открыта **Новая вкладка** (`tab.url == null`), `GeckoView` откреплён (`visibility = GONE`), поверх обоев видны прозрачные капсулы и логотип/экспресс-панель — движок **не тратит GPU-поверхность**.
> - Как только пользователь открывает сайт (`tab.url != null`), `GeckoView` становится `VISIBLE` под хромом; при прокрутке страницы вниз `TopCapsuleBar` и `BottomCapsuleDock` плавно уезжают (auto-hide toolbar), отдавая 100% экрана сайту.

### 6.2. Таблица связывания: Экран → Android View → Rust UniFFI → GeckoView

| Экран / Элемент | Android компонент (`android-ui`) | Методы Rust `BrowserCore` (`ffi-bridge`) | Вызовы `GeckoHost` (`gecko-host`) |
|---|---|---|---|
| **Главный экран (Обои + Лого + опц. Экспресс-панель)** | `HomeOverlayController` (`WallpaperView`, `DefaultLogoView`, `SpeedDialRecyclerView`) | `getThemeConfig()`, `listSpeedDial()` *(из реальных закладок)*, `processWallpaper(srcPath, w, h)` (`media-assets`) | Нет (пока не выбран сайт — `GeckoSession` не создаётся) |
| **Веб-страница + Адресная капсула** | `ChromeController` (`TopCapsuleBar`, `BottomCapsuleDock`, `ProgressBar`) | `resolveInput(raw)` + `stripTracking(url)` (`omnibox-sec`), `onNavigationCommitted(tabId, url, title)`, `adblockMatch(url, source, type)`, `getSiteBlockedCount(tabId)` | `session.loadUri(url)`, `session.goBack()`, `session.goForward()`, `session.reload()`, `NavigationDelegate`, `ContentDelegate`, `ProgressDelegate` |
| **Оверлей поиска (распил блоков `52dp`)** | `SearchOverlayView` (`EditText`, `RecyclerView` с `SegmentedItemDecoration` — `18/4dp` + `3dp` gap) | `querySuggestions(prefix, limit)` → объединяет **только реальную** историю (`core-storage` FTS5) + закладки + (опционально) онлайн-подсказки через `net-fetch` | При выборе строки: `openUrlInActiveTab(url)` → `geckoHost.ensureSession(tabId)` |
| **Экран вкладок (`Карточки 2×2` / `Список 0 МБ`)** | `TabsOverlayView` (`RecyclerView`, `FAB +`, `CategoryCapsuleDock`: Обычные / Приватные / Стеки / Закрытые) | `listTabs(filter)`, `createTab(private)`, `selectTab(id)`, `closeTab(id)`, `restoreClosedTab()`, `groupTabsToStack(ids)` | `memoryGovernor.planTransitions()` → `geckoHost.activate(id)`, `setActive(false)`, `close(evictedId)` + захват `SessionState` |
| **Шторка «Панель» (5 разделов)** | `PanelBottomSheet` (`RecyclerView` + капсульный `TabBar` внизу) | **Закладки:** `listBookmarks()` / `toggleBookmark()`<br>**История:** `searchHistory(q)`<br>**Расширения:** `listExtensions()`, `toggleAdblock()`<br>**Загрузки:** `listDownloads()` | **Расширения:** `webExtController.setEnabled(id, on)`, `uninstall(id)`, `openPopup(id)`<br>**Перевод:** запуск перевода активной `GeckoSession`<br>**Загрузки:** `ContentDelegate.onExternalResponse` |
| **Установка расширений (AMO `.xpi` + CWS `.crx`)** | `InstallExtensionDialog` (подтверждение + предупреждения о несовместимых API) | `detectStoreUrl(url)` → `prepareAmoAddon(slug)` / `prepareCrxAddon(id)` (проверка подписей + конвертация → путь к `.xpi`) | `webExtController.install(fileUri)` + `onExtensionInstalled` |
| **Шторка «Внешний вид»** | `AppearanceBottomSheet` (обои, слайдеры `wpDim` / `uiAlpha`, тема, акцент, позиция бара, экспресс-панель, вид вкладок) | `getThemeConfig()`, `updateThemeConfig(patch)` → персистентно в SQLite, эмит `ThemeChanged` | Обновление `GeckoRuntimeSettings.preferredColorScheme` (`DARK` / `LIGHT`) при смене темы |
| **Меню `⋮`** | `BrowserMenuPopup` | `getActiveTabMeta()` | Поделиться, Найти на странице, Версия для ПК (`USER_AGENT_MODE_DESKTOP`), Инкогнито, Настройки |

### 6.3. Поток данных (Single Source of Truth)
1. **UI никогда не хранит истину о вкладках, настройках и расширениях:** при старте `MainActivity` читает начальный снимок из `BrowserCore` (Rust SQLite).
2. Любое действие пользователя в UI вызывает команду `BrowserCore` → Rust обновляет SQLite и возвращает **список эффектов (`Vec<EngineEffect>`)**:
   - например, `SelectTab(tabId)` возвращает `[DeactivateSession(oldId), EvictSession(oldestId), ActivateOrRestoreSession(tabId, savedState)]`.
3. `GeckoHost` исполняет эти эффекты на `GeckoSession`, а `android-ui` перерисовывает затронутый контрол (счётчик вкладок, URL в капсуле, состояние кнопок назад/вперёд).
4. Это гарантирует: **простая логика в Kotlin, 100% тестируемость политики ОЗУ и конвертера в `cargo test` без эмулятора Android**.

---

## 7. Пошаговый план разработки (вертикальные срезы + Checkpoints)

### Фаза 0: Проверка окружения и инициализация репозитория
- [ ] **Задача 0.1:** Проверить тулчейн (Rust `aarch64-linux-android`, `cargo-ndk`, Android SDK/NDK, JDK/Gradle — локально на устройстве или через GitHub Actions CI).
  - *Приёмка:* определена и проверена команда сборки APK.
  - *Проверка:* тестовый прогон `rustc --version`, `cargo --version`, `java -version` (или настройка `.github/workflows/android.yml`).
- [ ] **Задача 0.2:** Инициализировать структуру монорепозитория: `rust/` (Cargo workspace) + `android/` (Gradle Kotlin Android app) + `docs/DESIGN.md` (только токены).
  - *Приёмка:* структура создана, `design-demos/` исключён из всех Gradle/Cargo конфигов.
  - *Проверка:* `cargo check --workspace`.

---

### Фаза 1: Скелет `GeckoView + Rust (UniFFI)` + Первый замер ОЗУ *(Fail Fast)*
- [ ] **Задача 1.1:** Создать крейты `core-storage` (SQLite WAL), `omnibox-sec` (URL-резолвер, чистка трекинга, фильтр опасных схем), `net-fetch` (`ureq` + `rustls`) и `ffi-bridge` (`uniffi`), настроить сборку `.so` под `arm64-v8a` и генерацию Kotlin-биндингов.
  - *Приёмка:* `cargo test` проходит, `.so` и `.kt` биндинги собираются одной командой.
  - *Проверка:* `cargo test --workspace` + скрипт сборки FFI.
- [ ] **Задача 1.2:** Подключить `GeckoView` и генерацию `geckoview-config.yaml` из Rust в `android/`, связать `MainActivity` с `BrowserCore` (UniFFI).
  - *Приёмка:* APK ставится и запускается на Android; Kotlin читает состояние из Rust.
  - *Проверка:* `./gradlew assembleDebug` + запуск на устройстве.
- [ ] **Задача 1.3:** Вертикальный срез «Главный экран с обоями + Капсульная адресная строка + Открытие сайта в `GeckoView` + Нижняя капсульная панель (назад/вперёд/поиск/счётчик)».
  - *Приёмка:* на старте видны тёмно-серые обои и заглушка логотипа; ввод URL открывает реальный сайт в `GeckoView`, навигация работает, URL пишется в `core-storage`.
  - *Проверка:* ручной прогон 3 реальных сайтов + проверка записи в SQLite.

#### Checkpoint 1 *(Критический гейт по ОЗУ!)*
- [ ] Снять реальный `dumpsys meminfo` по всем процессам (пустой старт, 1 лёгкая вкладка, 1 тяжёлая вкладка) и сравнить с Firefox/Chrome на этом же устройстве.
- [ ] Убедиться, что укладываемся в бюджеты раздела 3.2 (или скорректировать `geckoview-config.yaml` до перехода к Фазе 2).

---

### Фаза 2: Контроль ОЗУ и скорость (`memory-governor` + `adblock-net`)
- [ ] **Задача 2.1:** Реализовать `memory-governor` в Rust (`EngineEffect`: `setActive(false)`, лимит живых `GeckoSession`, сохранение/восстановление `SessionState` + `scrollY`, защита звука и `DRAFT_TRACKER`, реакция на `onTrimMemory`, пресеты *«Минимум ОЗУ»* и *«Баланс»*).
  - *Приёмка:* при открытии 15 вкладок в памяти остаётся не больше лимита; возврат на выгруженную вкладку восстанавливает URL и скролл.
  - *Проверка:* unit-тесты переходов состояний в `cargo test -p memory-governor` + замер `dumpsys meminfo` на 15 вкладках.
- [ ] **Задача 2.2:** Реализовать `adblock-net` на `adblock-rust` со сжатыми списками EasyList + RuAdList (`miniz_oxide` в `build.rs`) и подключить перехват запросов + точечную косметику (`adoptedStyleSheets`) к `gecko-host`.
  - *Приёмка:* рекламные запросы и баннеры блокируются до загрузки, счётчик заблокированного виден в UI, есть отключение на конкретный сайт.
  - *Проверка:* бенчмарк скорости матчинга (< 0.1 мс) + сравнительный замер ОЗУ и скорости загрузки тяжёлого новостного сайта до/после.

#### Checkpoint 2
- [ ] Стресс-тест 15 вкладок держит Total PSS ≤ 265 МБ без вылетов и фризов; `adblock-rust` реально снижает ОЗУ и ускоряет загрузку.

---

### Фаза 3: Утверждённый UI и кастомизация (полное подключение экранов)
- [x] **Задача 3.1:** Реализовать `theme-store` + ресайз/WebP-сжатие обоев (`ThemePalette.kt` с `inSampleSize` и кэшем по `(path, mtime)`) + `AppearanceSheet` (обои из галереи без JVM-пиков, сброс на серый фон + `Orbit Plume`, слайдеры затемнения и `uiAlpha`, темы `Dark / OLED / Light`, белый акцент по умолчанию + палитра, позиция строки `Сверху / Снизу`, экспресс-панель `Чистые обои / Ряд / Сетка`, вид вкладок `Карточки 2×2 / Список 0 МБ`).
  - *Приёмка:* все настройки применяются мгновенно и переживают перезапуск; на Android 12+ работает `RenderEffect` blur, ниже — чистый альфа-fallback.
  - *Проверка:* переключение всех режимов + перезапуск приложения.
- [x] **Задача 3.2:** Реализовать `SearchOverlayView` (капсула `52dp` + распил блоков подсказок ровно `52dp` с зазором `3dp` и радиусами `18/4dp`, привязка к FTS5-истории и закладкам в Rust; крестик `×` **стирает весь текст в строке ввода, не закрывая оверлей**, закрытие — кнопкой/жестом «Назад» или тапом по фону) и `TabsOverlayView` (`Карточки 2×2` / `Список 0 МБ`, `+ Новая` / `+ Приват.` / `Вернуть`, категории: Обычные / Приватные / Закрытые).
  - *Приёмка:* никаких хардкодных данных — пустое состояние на чистом профиле, мгновенный поиск по реальной истории; тап на `×` очищает текст и оставляет фокус/клавиатуру в строке ввода.
  - *Проверка:* открытие, очистка крестиком `×`, поиск, переключение, закрытие и восстановление вкладок.
- [x] **Задача 3.3:** Реализовать `PanelBottomSheet` с капсульным переключателем 5 разделов (Закладки, История, Расширения, Перевод, Загрузки) и `BrowserMenuPopup` (`⋮`), подключив реальные данные `core-storage` и `DownloadManager`.
  - *Приёмка:* все 5 разделов работают с реальными данными; нет иконок/упоминаний сторонних браузеров.
  - *Проверка:* добавление закладки, скачивание файла, поиск по истории, очистка.
- [x] **Задача 3.4:** Проработка приватных вкладок и усиления защиты (Privacy & Security):
  - **Приватные вкладки строго в RAM:** не записывать приватные вкладки, их URL и `SessionState` в SQLite (ни в `tabs`, ни в `history`); автоудаление при закрытии последней приватной вкладки или выходе из приложения + кнопка «Закрыть все приватные».
  - **Защита ввода и экрана в приватном режиме:** `FLAG_SECURE` на активной приватной вкладке (запрет скриншотов и скрытие превью в меню недавних Android), `IME_FLAG_NO_PERSONALIZED_LEARNING` в `searchInput` (клавиатура не запоминает запросы), визуальный индикатор приватного режима на капсуле и отключение подсказок из обычной истории при желании пользователя.
  - **Разрешения сайтов:** подключить `GeckoSession.PermissionDelegate` (камера, микрофон, геолокация, уведомления — явный запрос разрешения на сайт с возможностью отозвать).
  - **HTTPS-Only режим:** принудительное обновление `http://` → `https://` с предупреждением при откате (исключения: `localhost` / локальные IPv4).
  - **Опциональный `resistFingerprinting`:** тумблер в настройках защиты (по умолчанию выключен, чтобы не ломать часовые пояса и сайты).
  - **Полная очистка данных:** кнопка «Очистить данные браузера» (куки, кэш, локальные хранилища сайтов, история) через `GeckoRuntime.storageController.clearData(...)` + `core-storage`.
  - **Автообновляемые подписки фильтров (`net-fetch` + `adblock-net`):** загрузка и кэширование полных списков `EasyList` + `EasyPrivacy` + `RuAdList` + `AdGuard` с периодическим обновлением (цель — честные ~90–95% без вреда для сайтов).
  - *Приёмка:* приватные вкладки не оставляют следов в `quell.db` после закрытия/выхода; `FLAG_SECURE` скрывает превью в Recents; `PermissionDelegate`, HTTPS-Only и очистка данных работают на реальных сайтах.
  - *Проверка:* тест закрытия приватных вкладок + проверка SQLite-таблиц + тест `FLAG_SECURE` + тест HTTP-сайта и `adblock.turtlecute.org` / `adblock-tester.com`.

#### Checkpoint 3
- [x] Полный визуальный проход всех экранов на реальном устройстве (проверены дефолтные серые обои, Speed Dial, поиск с `×`, 5-секционная панель, Внешний вид, вкладки 2×2, приватный режим с `FLAG_SECURE`, `habr.com`, `adblock-tester.com` `78/100`, `adblock.turtlecute.org` `88%` / `115/130`, `canyoublockit.com`; 0 крашей, 0 `:extension`).

---

### Фаза 4. Расширения Firefox и Chrome — завершена 27.12.2026

- [x] **4.1. Firefox WebExtensions.** Подключены `WebExtensionController` и реестр SQLite в `core-storage`. Установка из AMO по ссылке или slug со сверкой SHA-256 через API v5, прямой XPI и локальные файлы. Проверены установка и удаление Dark Reader 4.9.138 и JSONView 3.2.0. На IANA проверены светлая и тёмная страницы после отключения, включения и перезапуска. JSONView отформатировал реальный ответ JSON.
- [x] **4.2. Chrome Web Store.** Rust проверяет CRX3 до конвертации, адаптирует MV3 и выдаёт статический отчёт. На телефоне установлены и удалены Dark Reader 4.9.138, JSONVue 0.2.3 и GoFullPage 8.13. Dark Reader получил оценку «частичная» с предупреждением о `chrome.fontSettings`. JSONVue отобразил JSON после перезапуска. Для GoFullPage проверялась установка, без проверки создания снимка страницы.
- [x] **Управление и безопасность.** Проверены интерактивный popup в BottomSheet, Options, отсутствие `moz-extension://` в истории, восстановление после force-stop и отказ при повторной установке того же ID. Установка стороннего кода идёт только через обычный `install`. Привилегированный `installBuiltIn` оставлен для ресурсов APK. Для конвертированных XPI отключено требование подписи Mozilla. Quell принимает только собственную ожидающую установку и сверяет URI файла, идентификатор и права. Локальный XPI без эталонной суммы явно помечается как непроверенный. CRX с изоляцией sandbox отклоняется. Фоновые запросы `tabs.create(active=false)` пока отклоняются.
- [x] **Проверки.** Code Review и Security Audit — CLEAN по итогам повторной проверки кода. Устройство и визуальный QA — PASS для сценариев Фазы 4. Clippy с `-D warnings` и 35 тестов workspace прошли. Отдельно запущен интеграционный тест `store` на четырёх реальных CRX3, включая Stylus. `cargo audit` проверил 140 зависимостей без замечаний. Подпись APK v2/v3 и выравнивание на 16 КиБ проверены.

#### Checkpoint 4

- [x] Установка из обоих магазинов, управление, проверка работы и замер PSS выполнены. Adblock Tester — 78/100, Turtlecute — 115/130 (88%). На просмотренных экранах ленты Хабра верхних и нижних рекламных блоков не обнаружено. В буфере сбоев Android нет записей Quell за прогон.

**Память на телефоне.** После force-stop восстановлена активная страница `https://example.com`. Через 8 секунд после запуска начаты три последовательных замера с интервалом 2 секунды. В каждой точке суммировался TOTAL PSS из `dumpsys meminfo` по всем PID Quell, включая GPU, crashhelper и дочерние процессы Gecko. В профиле оставались сохранённые вкладки, 21–22 с учётом тестовых. В отдельном запуске на пустой вкладке без расширений основной процесс занимал 62 819 КиБ.

| Активные расширения | Процессы | Три суммы PSS, КиБ | Медиана, МиБ | Разница, МиБ |
|---|---:|---|---:|---:|
| Нет | 4 | 415 477 / 407 287 / 406 589 | 397,7 | — |
| Dark Reader AMO | 5 | 486 417 / 488 079 / 486 896 | 475,5 | +77,7 |
| Dark Reader AMO и CWS | 5 | 521 133 / 505 767 / 505 461 | 493,9 | +96,2 |

Без пользовательских расширений отдельного процесса расширений нет. При следующем старте Gecko использует значение `dom.ipc.keepProcessesAlive.extension` 0 или 1 по числу включённых расширений. При включённых расширениях наблюдался второй процесс `sandboxed_tab`. **Бюджет V1 из §3.2 пока превышен** — две версии Dark Reader добавили 96,2 МиБ при ориентире до 75 МиБ. В Фазе 5 проверить вклад GPU, изоляции процессов и кэшей на релизной сборке. Сохранить изоляцию и повторить измерение на чистом профиле.

---

### Фаза 5: Полировка и релизная сборка
- [ ] **Задача 5.1:** Сгенерировать финальные Android Adaptive Icon (`ic_launcher_foreground.xml`, `ic_launcher_background.xml`, `ic_launcher_monochrome.xml`) из утверждённого вектора `Orbit Plume` (раздел 5.2) и проверить отображение в лаунчере Android 13+.
- [ ] **Задача 5.2:** Профилирование (`dumpsys meminfo`, `perfetto`, холодный старт `am start -W`), финальный аудит релизной сборки (`assembleRelease`, R8, ABI split `arm64-v8a`, `strip = true`, `lto = true`).
- [ ] **Задача 5.3:** Прогон чеклиста безопасности (очистка трекинг-меток `utm_*`/`fbclid`/`yclid`, блокировка опасных URI-схем, приватный режим `usePrivateMode = true` строго в RAM без записи в SQLite + `FLAG_SECURE` + `IME_FLAG_NO_PERSONALIZED_LEARNING`, HTTPS-Only, `PermissionDelegate`, полная очистка данных).

---

## 8. Риски и митигация

| Риск | Влияние | Митигация |
|---|---|---|
| Базовый footprint GeckoView окажется выше ожидаемого | Среднее | Замеряем реальный `dumpsys meminfo` уже в **Checkpoint 1** (fail fast), до реализации UI и расширений. |
| Часть Chrome MV3 расширений использует Chrome-only API (`sidePanel`, `offscreen`) | Среднее | Честно предупреждаем в диалоге установки до инсталляции, не обещаем 100% совместимость для `.crx`. |
| Проблемы со сборкой Android SDK/NDK/Gradle прямо на телефоне | Высокое | Проверим окружение в **Задаче 0.1**; если локальная сборка на ARM64 Android упрётся в нехватку бинарей NDK/Gradle — сразу подключим бесплатную сборку через GitHub Actions CI (или ПК). |
| Тяжёлые кастомные обои в 4K/12MP раздувают JVM-кучу | Среднее | При выборе обоев сразу ресайзим и сохраняем под размер экрана в WebP (≤ 1–2 МБ в памяти). |
| `RenderEffect` blur доступен только с Android 12 (API 31) | Низкое | На Android 12+ включаем нативный `RenderEffect`, на Android 10–11 используем чистую полупрозрачную заливку без тяжёлых софт-блюров. |

---

## 9. Вне рамок V1 (Отложено на V2)
- Синхронизация аккаунтов / облака вкладок (V2, чтобы не тащить серверную инфраструктуру и фоновые сервисы в V1).
- Встроенный WARP / ByeDPI SOCKS5-релей (V2 — по архитектуре `net/` из Axiom).
- Встроенный менеджер паролей с AES-256-GCM + Argon2id (V2 — в V1 можно использовать системный Android Autofill).
- Поддержка iOS (ограничения WebKit в App Store).
