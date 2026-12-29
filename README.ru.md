<div align="center">

# Quell Browser

**Быстрый и лёгкий Android-браузер на кастомном ThinLTO GeckoView Lite 162 + Rust.**

[![English](https://img.shields.io/badge/lang-English-444?style=for-the-badge)](README.md)
[![Русский](https://img.shields.io/badge/lang-%D0%A0%D1%83%D1%81%D1%81%D0%BA%D0%B8%D0%B9-1f6feb?style=for-the-badge)](README.ru.md)
[![Релиз](https://img.shields.io/github/v/release/Meowt3/quell-browser?style=for-the-badge&color=2ea043)](https://github.com/Meowt3/quell-browser/releases)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=for-the-badge)](https://github.com/Meowt3/quell-browser/releases)

</div>

---

## Скриншоты

<p align="center">
  <img src="docs/screenshots/01_onboarding_welcome.png" width="18%" alt="Приветствие и выбор языка" />
  <img src="docs/screenshots/02_onboarding_theme.png" width="18%" alt="Тема и акцент" />
  <img src="docs/screenshots/03_onboarding_toolbar.png" width="18%" alt="Расположение панели" />
  <img src="docs/screenshots/04_home.png" width="18%" alt="Стартовая страница" />
  <img src="docs/screenshots/05_settings.png" width="18%" alt="Настройки" />
</p>

---

## Главные возможности

- **Кастомное ядро GeckoView Lite 162 (`ThinLTO + -Os + Safe ICF`)** — собрано из исходников без телеметрии, CrashReporter, PDF.js и лишнего балласта (`libxul.so` уменьшен до **133.58 МиБ**, итоговый APK — **160.9 МиБ**).
- **Нативное Rust-ядро (`libquell_core.so`)** — хранилище SQLite, безопасность омнибокса, менеджер памяти, движок Adblock, конвертер CRX3 и переводчик в одной 16 KB-выровненной библиотеке.
- **Расширения Chrome и Firefox + UserScripts** — прямая установка из Chrome Web Store (локальная конвертация CRX3 → XPI + прослойка MV3), Firefox AMO и скриптов `.user.js`.
- **Quell Shield v2** — блокировщик рекламы, трекеров, попандеров и редиректов в стиле uBlock Origin / Brave: **39 000+ автообновляемых правил**, `$popup` / `$document` / `:has()` косметические фильтры и защита от невидимых оверлеев.
- **Встроенный Rust-переводчик страниц** — перевод прямо в DOM с сохранением ссылок и вёрстки, возврат оригинала в 1 клик и **0 Б RAM** в простое.
- **Встроенный Quell Dark Reader** — лёгкий тёмный режим для сайтов (движки Dynamic и Filter+, автоопределение уже тёмных сайтов, палитры Стандарт / AMOLED / Тёплый, исключения по сайтам и **0 Б RAM** в простое — без тяжёлого расширения).
- **Нативный интерфейс Plume UI** — Тёмная / AMOLED / Светлая темы, выбор акцента и обоев, панель сверху или снизу, пошаговая настройка при первом запуске и **13 языков интерфейса** (автоопределение по языку Android).

---

## Замеры (Android ARM64)

| Показатель | Quell v1.0.0 (`arm64-v8a`) |
| :--- | :--- |
| **Размер APK** | **160.9 МиБ** (`classes.dex` 4.1 МиБ после R8, очищенный `omni.ja` 7.5 МиБ) |
| **Холодный старт** | **~230–300 мс** |
| **Потребление RAM (PSS)** | **~177 МиБ** (Main 102 МиБ + GPU 46 МиБ + Tab 29 МиБ) |
| **База Quell Shield** | **39 200+** правил (5 автообновляемых списков, `10k` проверок за `66 мс`) |

---

## Скачать

Выберите APK под архитектуру вашего устройства в разделе [**GitHub Releases**](https://github.com/Meowt3/quell-browser/releases):

| Файл APK | Архитектура | Для кого подходит |
| :--- | :--- | :--- |
| `Quell-v1.0.0-arm64-v8a.apk` | 64-bit ARM (`arm64-v8a`) | Большинство современных Android-смартфонов *(кастомный ThinLTO GeckoView Lite)* |
| `Quell-v1.0.0-armeabi-v7a.apk` | 32-bit ARM (`armeabi-v7a`) | Старые 32-битные Android-устройства |
| `Quell-v1.0.0-x86_64.apk` | 64-bit x86 (`x86_64`) | Эмуляторы, Chromebook и планшеты x86_64 |
| `Quell-v1.0.0-universal.apk` | Мульти-ABI (`arm64-v8a` + `armeabi-v7a` + `x86_64`) | Универсальная сборка для любого Android 8.0+ |

---

## Сборка из исходников

```bash
# 1. Тесты Rust-ядра
cd rust && cargo test --workspace

# 2. (Опционально) Подключить кастомный ThinLTO GeckoView Lite AAR
./android/use_custom_geckoview.sh /path/to/geckoview-quell-arm64-v8a-162.0.2.aar

# 3. Сборка подписанного APK с 16 KB выравниванием
./android/build.sh
```

---

## Заимствования и используемые проекты

В разработке Quell использованы следующие открытые проекты и списки фильтров:

| Компонент | Репозиторий / источник | Назначение |
| :--- | :--- | :--- |
| **GeckoView 162** | [mozilla-firefox/firefox](https://github.com/mozilla-firefox/firefox) | Веб-движок и среда исполнения WebExtensions |
| **Сборщик Quell GeckoView Lite** | [Meowt3/quell-geckoview](https://github.com/Meowt3/quell-geckoview) | Сборка облегчённого ядра GeckoView с ThinLTO + `-Os` + Safe ICF |
| **Списки фильтров AdGuard** | [AdguardTeam/FiltersRegistry](https://github.com/AdguardTeam/FiltersRegistry) | Фильтры AdGuard Russian и AdGuard Mobile Ads |
| **Списки uBlock Origin (uAssets)** | [uBlockOrigin/uAssets](https://github.com/uBlockOrigin/uAssets) | Списки uBlock Filters и uBlock Badware Risks |
| **Список Peter Lowe** | [pgl.yoyo.org/adservers](https://pgl.yoyo.org/adservers/) | Список рекламных и трекинговых доменов |
| **Dark Reader** | [darkreader/darkreader](https://github.com/darkreader/darkreader) | Вдохновение и алгоритмы встроенного тёмного режима (Dynamic HSL tone-mapping, детектор тёмных сайтов, Filter+ сохранение медиа) |
| **AndroidX и Media3** | [androidx/androidx](https://github.com/androidx/androidx) | Системная совместимость Android и медиаплеер |
| **Google R8** | [r8.googlesource.com/r8](https://r8.googlesource.com/r8) | Оптимизация, минификация байткода и сборка DEX |
| **Крейты Rust** | [rusqlite](https://github.com/rusqlite/rusqlite), [serde](https://github.com/serde-rs/serde), [url](https://github.com/servo/rust-url), [zip](https://github.com/zip-rs/zip2), [RustCrypto](https://github.com/RustCrypto) | Нативное хранилище, JSON, парсинг URL, ZIP/CRX3 и проверка подписей |
