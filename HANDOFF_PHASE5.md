# Quell Browser · передача Фазы 5 · 27.12.2026

## Откуда продолжать

- Актуальный репозиторий с историей Git и веткой `main` находится в `/storage/emulated/0/Download/quell-browser`. Начни с `git status -sb`, `git log -1 --oneline` и раздела «Фаза 5» в `MASTER_PLAN.md`.
- Готовый установочный файл в проекте — `android/build/Quell.apk`. Сверка из этой папки — `sha256sum -c Quell.apk.sha256`. SHA-256 финальной сборки — `7fb8967c961505ee5e80824c150bc95ca48530b959ad032f9376ec0b4c2ee1a1`. На телефоне установлен `org.quell.browser` с этим же ключом (`quell-debug.jks`, SHA-256 `12a5ca5dcb...`). APK, служебная подпись и ключ сборки не включаются в Git.
- На этом устройстве сборка в Codex выполнялась в `$HOME/q5/current`. Здесь `android/sdk` и `rust/target` ссылаются на внутренние кэши. Не включай ссылки в коммит. Работай с внутренней ФС, не запускай Cargo на эмулируемом накопителе. При смене среды скопируй репозиторий из Download вместе с `.git` и проверь HEAD. Для обновления установленного пакета нужен тот же ключ подписи. Не удаляй приложение и не очищай профиль.
- Архивный рабочий каталог `/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/rust-browser` содержит более раннюю версию. Актуальные исходники, Git и APK бери из Download. Старые `p5_v6_shots` и скрипты v6 отражают предыдущую версию.
- Тестовые приложения `org.quell.browser.p5check` и `org.quell.browser.qa` удалены для пользователя 0. Для прежнего QA запрошено сохранение данных через `-k`. Данные тестового приложения автоматически не переносятся в основной профиль.

## Автозаполнение

- Начни с `android/assets/extensions/quell_shield/autofill.js` и `background.js`, затем `android/src/org/quell/browser/MainActivity.kt` и `passwords/PasswordActivity.kt`. Встроенное расширение 1.0.13.
- Капсула «Логин и пароль» использует палитру браузера. После системного подтверждения единственная запись подставляется сразу. Список из нескольких записей появляется с коротким подъёмом и плавным затемнением страницы. Во время чтения хранилища окно загрузки не появляется.
- В двухшаговом входе Quell заполняет логин и проверяет, можно ли однозначно определить «Далее». Обычная форма отправляется через `requestSubmit` с проверкой полей. Для многошагового интерфейса без стандартной отправки Quell передаёт Enter активному GeckoView. На следующем шаге заполняется пароль той же записи. Окончательный вход подтверждает пользователь.
- Разрешение на второй шаг действует до 15 секунд в той же вкладке, профиле и точном origin. Смена аккаунта, переход на другой сайт или отмена сбрасывают продолжение. При неоднозначном шаге можно перейти вручную и выбрать «Заполнить пароль».
- Капсула над клавиатурой и локальный двухшаговый вход проверялись на устройстве на предыдущем APK. В версии 1.0.13 переход между формами проверен тестами DOM. Доставку Enter в Android и полную цепочку Google следует проверить на обновлённом APK.

- Регрессии проверяются командой `node --test android/tests/autofill.cjs` с jsdom 26.1.0. В Codex доступна команда `NODE_PATH="$HOME/q5/autotest/node_modules" "$HOME/runtime/bin/node" --test android/tests/autofill.cjs`. Зависимость нужна только тестам. Не включай подмены или тестовые логины в обычный APK.

## Что сделано

1. В `android/src/org/quell/browser/MainActivity.kt` панель следует за жестом и доводится до края при отпускании. Геометрия GeckoView фиксирована, движутся и обрезаются панель и поверхность. Обновление ждёт решения Gecko о вложенной прокрутке. Для HTTPS gemini.google.com разрешена оттяжка у верхней границы, даже если сайт подавляет overscroll. Спиннер останавливается по завершении загрузки или через 7,5 с.
2. Системный Back и стрелка браузера используют общий обработчик. Приоритет у открытых окон, затем возврат со стартовой к сайту, история Gecko и исходная вкладка того же режима. Без истории системный Back сворачивает задачу. Дочерние диалоги возвращают родительский экран при системной отмене. Связи исходных вкладок существуют только в памяти.
3. Только расширения в верхней кнопке, их управление и три источника установки через «＋». Смена доступа учитывает выданные Gecko разрешения, широкие шаблоны требуют подтверждения. На домашней странице скрытый сайт деактивирован. См. `ui/QuellOverlays.kt`, `ui/PlumeSheet.kt` и `gecko/GeckoHost.kt`.
4. AMO и CWS поддерживают установку прямо с карточки в 1 касание без промежуточного диалога подтверждения (по явному требованию пользователя; SHA-256 / CRX3 подписи проверяются в Rust до установки; ручная/локальная установка всегда показывает отчёт и подтверждение). Внутренняя кнопка заменяет оригинальную без дублирующей плавающей пилюли (`replacedPairs = new Map()` + `ownedButtons = new WeakSet()`, `effectiveStoreUrl` с проверкой `m.origin === s.origin` и `m.origin + m.pathname`, `activeStoreTabId` + `tabs.onActivated`, `sender.tab.active === true`, `ev.persisted` + `stateSeq` для bfcache, `obj.opt("isPrivate") !is Boolean`). В исходном магазине состояние «Удалить из Quell». В другом магазине блокируется дубликат. Обработчики — `net/StorePage.kt`, `net/ExtensionInstaller.kt`, `android/assets/extensions/quell_shield/` (`1.0.7`), `rust/crates/ext-converter`.
5. Интерфейс «Перо», домашняя кнопка вместо поиска на сайте, раздельный выбор из 10 поисковиков, библиотека, разрешения сайтов и зависимости WebAuthn для формы Google. Основные настройки и данные — Kotlin, JNI и `rust/crates/{ffi-bridge,core-storage}`.
6. Настройки → Пароли. В `passwords/` находятся отдельная закрытая Activity, CSV (`decodeImport` для Google/Chrome/Firefox/Bitwarden, UTF-8/UTF-8 BOM/UTF-16 LE/BE BOM, русские заголовки, безопасный пропуск `android://`/пустых паролей, строгий отказ при неоднозначных синонимах заголовков, лимиты 4 МБ / 5000 HTTP(S) / 20 000 строк / 64 КБ на поле, точные сообщения об ошибках), `AutofillBridge` (одноразовый in-memory токен, `CharArray.wipe()`, доставка в `onResume()`, очистка в `onPause()`/`onDestroy()`) и `Vault` (Android Keystore, AES-256-GCM, AtomicFile в `noBackupFilesDir`, `FLAG_SECURE`, общий `@Synchronized` кэш `login_hashes.v1` с солёным `SHA-256` без открытых доменов). В `quell_shield` (`1.0.12`) добавлен `autofill.js` (строгий `input[type="password"]`, `inIncognitoContext`, `strictOrigin(t.url)`, кириллический `hintRe`, `InputEvent` для React/Vue). Плавающая пилюля `autofillBar` не меняет `geckoLp.bottomMargin`; для удалённых `http://` требуется явное подтверждение из меню страницы. Дуга `Orbit Plume` переведена в замкнутый `fillColor`, фон — в `<vector>`-градиент.
7. Импорт и экспорт через системный выбор файла и повторное подтверждение доступа. CSV в UTF-8 с разделителем-запятой и полями `url,username,password`, дополнительные столбцы допустимы. До 4 МиБ и 5000 строк. Только HTTP(S), хранится origin. Пара «origin + логин» не перезаписывается при импорте. Некорректный файл отклоняется целиком. Экспорт незашифрованный, не открывай в таблицах. После отмены записи проверь и удали неполный файл. При потере ключа Android восстановление локальной базы без заранее сделанного экспорта невозможно.

## Проверки и результаты

- `plume.py`, 24 сценария StorePage, тесты CSV на синтетических данных, синтаксис JS, Clippy без предупреждений, 38 Rust-тестов и отдельно проверка реального подписанного CRX3 Dark Reader прошли. Сборка arm64, D8 release, подпись v2/v3, zipalign 16 КиБ, классы WebAuthn найдены. Сообщение про libjansi на Bionic не остановило Kotlin. Это локальная подпись, публикации не было.
- На SM-S938B проверены открытие формы входа Google без падения, Habr с автоскрытием и закреплением, обновление Gemini без авторизации, разные настройки Google и Mojeek, оба режима автозапуска звука. На Gemini журнал показал `refresh: pull committed` и `refresh: page stopped` через 724 мс. Переключение поиска, домашняя страница, история, окно расширения, список источников, параметры uBlock и возврат назад проверены системным KEYCODE_BACK.
- В изолированной сборке с теми же DEX, ресурсами и нативными библиотеками установлены Dark Reader 4.9.138 из CWS и uBlock Origin 1.78.2 из AMO. После force-stop обе панели открылись. Dark Reader выключен и включён обратно. Открыты настройки uBlock. Заблокирован дубликат Dark Reader из AMO. В прежнем QA открыта панель Tampermonkey.
- Визуальный аудит просмотрел все 18 исходных кадров и новые серии. На Habr верх меняется с y=269 до y=96 и обратно, низ стабилен от y=2134 без просветов. На Gemini индикатор появляется, меняет угол и исчезает. На последнем кадре переключатель Dark Reader стал заметнее, тёмный ползунок ещё малоконтрастен. В Options сайта расширения край следующей вкладки частично виден. Проверка движения между отдельными кадрами ограничена.
- Финальные статические code review и security audit Cycle 3 по изменениям — CLEAN. В последнем повторном прогоне после установки финальной сборки окно потеряло фокус после выбора Dark Reader. Скрипт прекратил ввод, падения процесса Quell по журналу не найдено. Результаты полного прогона выше относятся к сборке перед последними изменениями контраста и прав доступа.
- Финальный прогон Cycle 3 (после `d0ac97b`):
  - `node --check` (`background.js`, `store_replace.js`) → `JS_OK`; `plume.py` → 5/5 групп OK; `store.sh` → 24/24; `vault.sh` → OK; `cargo clippy --workspace --all-targets -- -D warnings` → **0 warnings**; `cargo test --workspace` → **38/38 passed** (1 real-CRX ignored); `android/build.sh` → **0 Kotlin warnings**, v2+v3 signed, 16 КБ align, WebAuthn OK, `202M`.
  - **Code Review Cycle 3:** `CLEAN` · **Security Audit Cycle 3:** `CLEAN` · **Visual QA (`p5_v9_shots/`):** `PASS` (`01_start`, `03_amo_styled`, `04_after_back_to_cws`, `05_settings` с `Пароли`, `06_ext_manager` с `.empty .halo`, `07_back_to_settings`; `02_cws_or_consent` попал на `consent.google.com`).
  - **Живой прогон `p5_v8` + `p5_v9` (`ZERO_CRASHES`):** проверены холодный старт (`298–329 мс`), pull-to-refresh на `gemini.google.com` (`refresh: pull committed` → `refresh: page stopped`), попап «Расширения», `Back` с попапа / AMO→CWS / `Управление расширениями`→`Настройки`, нативная кнопка AMO (`store: replaced=true`, белый текст, без полосы сверху).
  - **ОЗУ на холодном старте `example.org` (после тюнинга `MinRam` в `memory-governor`):** **`361,3 МиБ`** (`370 015 КиБ`: UI `171,5 МиБ`, GPU `134,3 МиБ`, `sandboxed_tab` `47,7 МиБ`, `crashhelper` `7,8 МиБ`) — **`−39,4 МиБ`** к `400,7 МиБ` в `d0ac97b` (`Private Other` процесса UI снизился с `153,7 МБ` до `62,3 МБ`, `Java Heap` суммарно `4,0 МБ`). Пустой старт: **`71,4 МиБ`**, `339 мс`.
  - Внесены правки Cycle 2/3: `PlumeSheet.styleSwitch` (единый контраст ON/OFF + `state_enabled`), оформление и отступы `PasswordActivity` под Demo 8 (`onSaveInstanceState`, гибкие высоты ≥48dp, `NO_SUGGESTIONS` + запрет copy/cut, `closeOnError=false` для импорта CSV, точный подсчёт дубликатов, `safIo`, `deleteDocument` в `try/catch`, `Theme_DeviceDefault_Dialog_Alert`), `Csv.kt` (UTF-8 байтовый лимит, `url <= 2048`, `trimEnd('.')`, BiDi-фильтр), `Vault.kt` (UTF-8 AAD, учёт `.bak`, `zeroReads`, `KeyPermanentlyInvalidatedException`), `QuellOverlays.kt` (13 ограниченных доменов, линейный two-pointer `matchWildcard` вместо ReDoS-регулярки, `VALUE_PROMPT`, `allOptPerms`, busy-guard, `ignoreCase` в `canSavePage()`, пометка о сниженной изоляции `MinRam`, отцентрированная пилюля `"Установить по ссылке или ID"`), `MainActivity.kt` (`trimEnd('.')` на Gemini, `OnLayoutChangeListener` на `topBar`, отмена `toolbarSnap` при IME), `background.js` (`u.port`, `incognito` debug gate, fail-closed `sender.tab && sender.tab.active === true`, `typeof msg.host`), `store_replace.js` (`reqKey` race guard), `memory-governor` (`harmfuladdon.update: true`, `dns.disablePrefetch: true`, `speculative-parallel-limit: 0`).

| Сценарий | PSS, КиБ | Медиана, МиБ | am start -W, мс |
|---|---|---:|---:|
| Стартовая (`d0ac97b` / после тюнинга) | 77 911 / 73 067 | 76,1 / **71,4** | 366 / **339** |
| Одна вкладка `example.org` (`d0ac97b`) | 479 152 / 409 216 / 410 297 | 400,7 | 124 |
| Одна вкладка `example.org` (после тюнинга `MinRam`) | 391 132 / 387 589 / 385 788 → **370 015** | **361,3–378,5** | 298–329 |
| + Dark Reader (`d0ac97b`) | 460 348 / 458 718 / 463 441 | 449,6 | 296 |
| + uBlock Origin вместе с Dark Reader (`d0ac97b`) | 540 855 / 547 013 / 549 074 | 534,2 | 237 |

## Что делать следующим

1. На изолированном профиле повторить сценарии прав доступа и Back из новой вкладки на финальном APK. Проверить оттяжку в авторизованном Gemini в начале и середине длинного чата, включая открытый ввод. Вход и биометрию выполняет владелец устройства. Проверить Google с ключом доступа. Не собирать содержимое аккаунтов.
2. Проверить весь цикл менеджера после разблокировки владельцем. Создать тестовый логин, изменить, экспортировать, удалить, импортировать, проверить дубликат, отмену, возврат после сворачивания, перезапуск, удаление CSV. На устройстве проверены системная аутентификация до показа запроса и безопасная отмена. Защищённые экраны не снимать, реальные пароли не использовать.
3. Доработать контраст переключателя в обеих темах. Повторить визуальную проверку, в том числе иконки в лаунчере. Повторить замеры на итоговом APK, отдельно исследовать GPU и процессы Gecko через Perfetto. Бюджет §3.2 для одной страницы и двух расширений превышен. Проверить 15 вкладок и полный чеклист §5.3. Подготовить R8 и релизную подпись отдельно, сохраняя правила для GeckoView, JNI и WebAuthn.

## Команды в Codex

```bash
cd "$HOME/q5/current"
export PATH="$HOME/usr/lib/jvm/java-21-openjdk/bin:$PATH"
export CC=clang CFLAGS_aarch64_linux_android="--target=aarch64-linux-android26 -march=armv8.1-a"
export GIT_CONFIG_NOSYSTEM=1
python3 android/tests/plume.py
bash android/tests/store.sh
bash android/tests/vault.sh
(cd rust && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace)
bash android/build.sh
(cd android/build && zipalign -c -P 16 4 Quell.apk && apksigner verify --verbose Quell.apk)
```

Установка через Shizuku с промежуточным файлом в `/data/local/tmp/` и `pm install -r`. В каждой серии тестов с переключением окон используй в shell устройства `trap 'am start -n com.ce.ide/.ui.launcher.LauncherDarkActivity >/dev/null 2>&1 || :' EXIT`. Сам Antigravity не открывай. Скриншоты проверяет только research. Не используй desktop browser, bwrap, git reset/clean и pkill по имени скрипта. Удаляй только свои временные файлы. Сохраняй `.git` и чужие изменения.
