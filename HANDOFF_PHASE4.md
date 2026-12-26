# Quell Browser — Handoff-инструкция для Codex (Фаза 4 → Фаза 5)

Полное состояние проекта **Quell** (`org.quell.browser`) и пошаговый план завершения **Фазы 4** и перехода к **Фазе 5** в OpenAI Codex.

---

## 1. Где лежит проект

- **Экспорт в Download (Android):** `/storage/emulated/0/Download/quell-browser` (755 МБ: `.git`, `MASTER_PLAN.md`, `design-demos/`, `rust/`, `android/`, `android/deps/`, готовый `android/build/Quell.apk`).
- **Исходная рабочая папка на телефоне (если Codex работает локально на Android):** `/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/rust-browser`.
  - Если работаешь локально на Android (Termux / Linux shell), перенеси проект во внутреннюю ФС (`~/quell-browser`), т.к. `/storage/emulated/0` (FUSE/sdcardfs) не поддерживает `chmod +x` и сильно замедляет `cargo`.
  - Если работаешь на ПК (Linux/macOS/Windows), скопируй папку `quell-browser` с телефона (`adb pull /storage/emulated/0/Download/quell-browser .`) и замени вызовы `rish -c "..."` на `adb shell "..."` и `adb install -r android/build/Quell.apk`.
- **Мастер-план:** `MASTER_PLAN.md`
- **Статус APK на устройстве:** `org.quell.browser` v0.1.0 с кодом Фазы 4 **уже собран (`android/build/Quell.apk`) и установлен на телефон**.

---

## 2. Текущий статус (Git HEAD = `72d2ab0` + незакоммиченная Фаза 4)

- **Фазы 0, 1, 2, 3 — ЗАВЕРШЕНЫ, ПРОАУДИРОВАНЫ И ЗАКОММИЧЕНЫ на `main`:**
  - Замеры после Фазы 3: `adblock-tester.com` `78/100`, `adblock.turtlecute.org` `88%` (`115/130`), `habr.com` 0 верхней/нижней рекламы, 0 крашей, холодный старт 1 процесс `~64–135 МБ`.
- **Фаза 4 — КОД НАПИСАН, RUST ТЕСТЫ 28/28 ПРОЙДЕНЫ (`cargo clippy --workspace --all-targets -- -D warnings` = 0 warnings), APK СОБРАН И УСТАНОВЛЕН. Живые тесты на устройстве и аудиты ещё НЕ запускались.**

### Изменённые/добавленные файлы Фазы 4 (в working tree, не закоммичены)
- `rust/Cargo.toml`, `rust/Cargo.lock` — добавлен pure-Rust крейт `ext-converter` (`sha2`, `rsa`, `p256`, `zip`).
- `rust/crates/ext-converter/` *(новый)*:
  - `parse_store_input`: Firefox AMO URL / slug / `amo:<slug>` / прямой `.xpi`, Chrome Web Store URL или 32-символьный `[a-p]` ID.
  - `inspect_xpi`: лимит 35 МБ, защита от Zip Slip и Zip Bomb, резолв `__MSG_*__`, проверка SHA-256.
  - `verify_and_convert_crx`: разбор CRX3 protobuf (`Cr24`), реальная криптопроверка RSASSA-PKCS1-v1_5 SHA-256 и ECDSA P-256 SHA-256, проверка author key `SHA256(pub_der)[..16] == crx_id`, статический анализ Chrome-only API (`sidePanel`, `offscreen`, `tabGroups`, `debugger` и др.), адаптация MV3 `service_worker` → `background.scripts`, `browser_specific_settings.gecko.id`, инъекция `__quell_chrome_shim.js`, атомарная запись `.tmp` → `.xpi`.
  - `unpack_xpi_safely`: безопасная распаковка для fallback `installBuiltIn`.
- `rust/crates/core-storage/src/lib.rs` — таблица `extensions` в SQLite + CRUD + `count_enabled_extensions`.
- `rust/crates/memory-governor/src/lib.rs` — `xpinstall.signatures.required: false` в `geckoview-config.yaml`, `dom.ipc.keepProcessesAlive.extension` = `0` при 0 пользовательских расширений и `1` при `>= 1`.
- `rust/crates/ffi-bridge/Cargo.toml`, `rust/crates/ffi-bridge/src/lib.rs` — 8 FFI-команд для расширений + защита путей `validate_ext_file_path` / `validate_ext_dir_path`.
- `android/src/org/quell/browser/core/NativeCore.kt` — биндинги 8 новых Rust-команд.
- `android/src/org/quell/browser/net/ExtensionInstaller.kt` *(новый)* — HTTPS-only загрузчик с allowlist хостов для AMO API v5 (`addons.mozilla.org`, `addons.cdn.mozilla.net`), Chrome Web Store CRX3 (`clients2.google.com`, `clients2.googleusercontent.com`, `edge.gvt1.com`) и локальных `.xpi`/`.crx` (определение магии `Cr24` vs `PK`, лимит 35 МБ).
- `android/src/org/quell/browser/gecko/GeckoHost.kt` — интеграция `WebExtensionController` (`PromptDelegate`, `AddonManagerDelegate`, `ActionDelegate`, `TabDelegate`, `setTabActive` при смене вкладок, `installExtensionFromFile` с fallback на `installBuiltIn` при `ERROR_SIGNEDSTATE_REQUIRED`, `rehydrateBuiltInFallbacks`, `setExtensionEnabled`, `uninstallExtension`, `triggerExtensionAction`, `openExtensionOptions`, `openExtensionPopupSession`).
- `android/src/org/quell/browser/ui/QuellOverlays.kt` — обновлённый раздел `Panel → Расш.` (поле установки по URL/slug/ID, кнопка выбора `.xpi`/`.crx`, список установленных расширений с бейджами источника и совместимости, кнопки `Popup`, `Настр.`, `ВКЛ/ВЫКЛ`, `×`).
- `android/src/org/quell/browser/MainActivity.kt` — `REQ_PICK_EXTENSION`, фоновая подготовка `ExtensionInstaller`, честный диалог подтверждения установки с отображением криптопроверки/SHA-256 и неподдерживаемых Chrome API, BottomSheet для Extension Popup со встроенным `GeckoView`, корректная обработка `moz-extension://` страниц настроек.

### Известные мелкие предупреждения компиляции Kotlin (почистить на первом круге аудита)
- `android/src/org/quell/browser/gecko/GeckoHost.kt:140,191,226` — лишние `?.` / `?:` на non-null `meta.version`
- `android/src/org/quell/browser/ui/QuellOverlays.kt:710` — лишний `!!` на `saved`

---

## 3. Обязательные правила пользователя

1. **Язык ответов:** краткий **русский**.
2. **Циклические аудиты до идеала (обязательно):**
   - Прогоняй кругами: **Code Review** + **Security Audit** + **живое тестирование на устройстве с реальными скриншотами**.
   - Повторяй цикл (исправление → пересборка → повторный прогон), пока **оба** вердикта не будут `CLEAN` (код и безопасность) и `PASS` (живой и визуальный QA).
3. **Не портить юзабилити и утверждённый дизайн:**
   - Никаких демо-данных, никакого брендинга Vivaldi, белый акцент `#FFFFFF` по умолчанию, крестик `×` в поиске только стирает текст (не закрывает оверлей).
   - Не читерить с тестами адблока или расширений.
4. **Сборка (без Gradle):**
   - Проверка Rust: `cd rust && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace`
   - Сборка APK: `cd android && bash build.sh` (на Android/Termux: `CC=clang CFLAGS_aarch64_linux_android="--target=aarch64-linux-android26 -march=armv8.1-a"`; при кросс-компиляции с ПК проверь пути к NDK/clang/JDK/aapt2/d8 в `android/build.sh`).
   - Установка на устройство: через `adb install -r android/build/Quell.apk` (с ПК) или `cat android/build/Quell.apk | rish -c "cat > /data/local/tmp/Quell.apk && pm install -r /data/local/tmp/Quell.apk && rm -f /data/local/tmp/Quell.apk"` (с телефона).
   - Если тестируешь с телефона, в конце каждого прогона возвращай фокус в приложение пользователя (Termux / Codex / AGY) через `trap EXIT`.

---

## 4. План действий (пошагово)

### Шаг 1. Живое тестирование Фазы 4 на устройстве (APK уже установлен!)
1. **Базовый замер ОЗУ БЕЗ пользовательских расширений:**
   - `force-stop org.quell.browser`, запуск на пустой вкладке, открыть `https://example.com`, замерить `dumpsys meminfo org.quell.browser` (Total PSS и список процессов — убедиться, что `:extension` = 0).
2. **Установка реального Firefox AMO расширения (например `darkreader`):**
   - Открыть `Панель → Расш.`, ввести `darkreader` → `Найти` → проверить диалог подтверждения (SHA-256 проверен) → `Установить`.
   - Проверить работу на реальном сайте (`example.com` / `habr.com` — тёмная тема реально применилась).
   - Проверить кнопку `Popup` (открывается BottomSheet с интерфейсом Dark Reader и работает).
   - Проверить `ВЫКЛ` → `ВКЛ`, сохранение после `force-stop` + повторный запуск.
   - Проверить `Настр.` (открывается `moz-extension://` без падения и без записи в историю).
   - Снять скриншоты: `Панель → Расш.`, диалог подтверждения, `Popup BottomSheet`, сайт с работающим расширением.
3. **Установка реального Chrome Web Store `.crx` расширения:**
   - Проверить реальный CRX3 ID из Chrome Web Store (например `eimadpbcbfnmbkopoojfekhnkhdbieeh` или `bcjindcccaagfpapjjmafapmmgkkhgoa`).
   - Убедиться, что Rust-конвертер `ext-converter` проверяет криптоподпись CRX3, честно показывает совместимость (`full`/`partial`/`limited`) и неподдерживаемые Chrome API в диалоге подтверждения, конвертирует в `.xpi` и устанавливает в GeckoView (нативно или через `installBuiltIn` fallback).
   - Проверить работу, сохранение после `force-stop` и удаление (`×`).
   - Снять скриншот диалога подтверждения CRX3 и карточки `Chrome → XPI`.
4. **Замер ОЗУ С активными расширениями (1–2 шт.) vs 0 расширений:**
   - Снять `dumpsys meminfo` по всем процессам `org.quell.browser`, сравнить Total PSS и убедиться, что нет регрессий адблока (`adblock-tester.com`, `habr.com`).

### Шаг 2. Циклические аудиты (код + безопасность + визуальный QA)
1. **Визуальный QA:** проверить все снятые скриншоты (верстка, контраст, отступы, отсутствие наложений, работа расширений на реальных страницах).
2. **Code Review + Security Audit** по всему `git diff` Фазы 4:
   - `ext-converter/src/lib.rs`: CRX3 protobuf parser, Zip Slip, Zip Bomb, RSA/ECDSA verification, JS shim, `manifest.json` edge cases.
   - `ExtensionInstaller.kt`: HTTPS-only, redirect host checks, очистка временных файлов.
   - `GeckoHost.kt`: защита `PromptDelegate` pre-approval от спуфинга, валидация схем в `onNewTab`, `setTabActive`, `installBuiltIn` fallback cleanup & rehydration, отсутствие утечек popup-сессий.
   - `MainActivity.kt`: `FLAG_SECURE` на диалогах/попапах в приватном режиме, потокобезопасность, очистка в `onDestroy`.
   - `QuellOverlays.kt`: убрать предупреждения компилятора.
3. Исправлять все найденные проблемы, пересобирать APK, повторять тесты и переаудировать, пока **код = CLEAN, безопасность = CLEAN, устройство + скриншоты = PASS**.

### Шаг 3. Финализация Фазы 4 и переход к Фазе 5
1. Удалить временные файлы на устройстве.
2. Обновить `MASTER_PLAN.md` (отметить Фазу 4 и вписать реальные замеры ОЗУ с/без расширений).
3. Сделать чистый коммит Фазы 4 на ветке `main`.
4. Отчитаться пользователю и спросить о переходе к **Фазе 5** (адаптивная иконка `Orbit Plume`, release-профилирование, `network_security_config.xml`, финальный чеклист).
