package org.quell.browser.core

import android.content.Context
import java.util.Locale

/**
 * Lightweight 13-language UI localization & first-run state manager.
 * Defaults to the device's system language ("system"), persisted in private SharedPreferences
 * so strings resolve immediately at boot before native core init.
 */
object AppLocale {
    private const val PREFS = "quell_app_prefs"
    private const val KEY_LANG = "app_lang"
    private const val KEY_ONBOARDING_DONE = "onboarding_done"
    private const val KEY_TRANSLATE_INIT = "translate_lang_initialized"

    const val MODE_SYSTEM = "system"
    const val MODE_EN = "en"
    const val MODE_RU = "ru"
    const val MODE_UK = "uk"
    const val MODE_DE = "de"
    const val MODE_FR = "fr"
    const val MODE_ES = "es"
    const val MODE_PT = "pt"
    const val MODE_IT = "it"
    const val MODE_PL = "pl"
    const val MODE_TR = "tr"
    const val MODE_ZH = "zh"
    const val MODE_JA = "ja"
    const val MODE_KO = "ko"

    data class LangOption(val code: String, val nativeName: String, val subtitle: String)

    val SUPPORTED_LANGUAGES: List<LangOption> = listOf(
        LangOption(MODE_EN, "English", "English"),
        LangOption(MODE_RU, "Русский", "Russian"),
        LangOption(MODE_UK, "Українська", "Ukrainian"),
        LangOption(MODE_DE, "Deutsch", "German"),
        LangOption(MODE_FR, "Français", "French"),
        LangOption(MODE_ES, "Español", "Spanish"),
        LangOption(MODE_PT, "Português", "Portuguese"),
        LangOption(MODE_IT, "Italiano", "Italian"),
        LangOption(MODE_PL, "Polski", "Polish"),
        LangOption(MODE_TR, "Türkçe", "Turkish"),
        LangOption(MODE_ZH, "中文 (简体)", "Chinese (Simplified)"),
        LangOption(MODE_JA, "日本語", "Japanese"),
        LangOption(MODE_KO, "한국어", "Korean")
    )

    private val SUPPORTED_CODES = SUPPORTED_LANGUAGES.map { it.code }.toSet()

    @Volatile
    var currentMode: String = MODE_SYSTEM
        private set

    @Volatile
    var resolvedCode: String = MODE_EN
        private set

    val isRu: Boolean
        get() = resolvedCode == MODE_RU

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_LANG, MODE_SYSTEM) ?: MODE_SYSTEM
        currentMode = normalizeMode(saved)
        resolvedCode = resolveCode(currentMode)
    }

    fun setLanguage(context: Context, mode: String) {
        val norm = normalizeMode(mode)
        currentMode = norm
        resolvedCode = resolveCode(norm)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG, norm)
            .apply()
    }

    fun isOnboardingDone(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ONBOARDING_DONE, false)

    fun setOnboardingDone(context: Context, done: Boolean = true) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ONBOARDING_DONE, done)
            .apply()
    }

    fun consumeFirstBootTranslateInit(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_TRANSLATE_INIT, false)) return false
        prefs.edit().putBoolean(KEY_TRANSLATE_INIT, true).apply()
        return true
    }

    /** Returns best-matching Rust translator target code for the device locale. */
    fun deviceTranslateTarget(): String {
        val lang = Locale.getDefault().language.lowercase(Locale.ROOT)
        return when (lang) {
            "ru", "en", "uk", "de", "fr", "es", "it", "pt", "pl", "tr",
            "ja", "ko", "ar", "hi", "kk", "be", "cs", "nl", "vi" -> lang
            "zh" -> "zh-CN"
            else -> if (resolvedCode == MODE_ZH) "zh-CN" else resolvedCode
        }
    }

    fun nativeNameOf(code: String): String =
        SUPPORTED_LANGUAGES.firstOrNull { it.code == code }?.nativeName ?: "English"

    fun systemLanguageLabel(): String {
        val sysName = nativeNameOf(resolveCode(MODE_SYSTEM))
        return "${t("Как на устройстве", "System default")} ($sysName)"
    }

    fun currentLanguageLabel(): String = when (currentMode) {
        MODE_SYSTEM -> "${t("Системный", "System")} (${nativeNameOf(resolvedCode)})"
        else -> nativeNameOf(currentMode)
    }

    /** Concise inline localization helper: `t("Русский", "English")`. */
    fun t(ru: String, en: String): String = when (resolvedCode) {
        MODE_RU -> ru
        MODE_EN -> en
        else -> TRANSLATIONS[resolvedCode]?.get(en) ?: en
    }

    private fun normalizeMode(raw: String): String {
        val lc = raw.lowercase(Locale.ROOT)
        return if (lc in SUPPORTED_CODES) lc else MODE_SYSTEM
    }

    private fun resolveCode(mode: String): String {
        if (mode in SUPPORTED_CODES) return mode
        val lang = Locale.getDefault().language.lowercase(Locale.ROOT)
        return when (lang) {
            in SUPPORTED_CODES -> lang
            "be", "kk" -> MODE_RU
            else -> MODE_EN
        }
    }

    private val TRANSLATIONS: Map<String, Map<String, String>> = mapOf(
        MODE_UK to mapOf(
            "System default" to "Як на пристрої",
            "System" to "Системна",
            "Skip" to "Пропустити",
            "Back" to "Назад",
            "Continue" to "Далі",
            "Start Browsing" to "Почати роботу",
            "Welcome to Quell" to "Ласкаво просимо до Quell",
            "Fast, lightweight browser built on GeckoView + Rust with Chrome & Firefox extensions, built-in Adblock, and inline translator. Choose your language:" to "Швидкий і легкий браузер на GeckoView + Rust із розширеннями Chrome/Firefox, вбудованим Adblock і перекладачем. Оберіть мову інтерфейсу:",
            "Automatically follows your Android language" to "Визначається автоматично за мовою Android",
            "Theme & Accent" to "Тема та акцент",
            "Choose a comfortable theme and accent color. Changes apply instantly." to "Оберіть комфортну тему та колір акцентів. Зміни застосовуються миттєво.",
            "Dark" to "Темна",
            "Balanced dark graphite" to "Спокійний графітовий фон",
            "Pure black for OLED screens" to "Чистий чорний для OLED-екранів",
            "Light" to "Світла",
            "Crisp minimalist light UI" to "Світла мінімалістична тема",
            "Accent Color" to "Колір акценту",
            "Toolbar Position" to "Розташування панелі",
            "Pick where you prefer the address bar — classic top or bottom for easy one-handed reach." to "Оберіть розташування адресного рядка — зверху або знизу під великий палець.",
            "Top" to "Зверху",
            "Bottom" to "Знизу",
            "Home Wallpaper" to "Шпалери головної",
            "Keep the clean minimalist gradient or choose your own photo for the home screen." to "Залиште мінімалістичний градієнт або встановіть власне фото.",
            "Default Quell Gradient" to "Стандартний градієнт Quell",
            "Clean look, 0 MB extra memory" to "Легкий фон, 0 МБ додаткової пам'яті",
            "Custom photo selected (change)" to "Обрано власне фото (змінити)",
            "Choose photo from gallery" to "Обрати фото з галереї",
            "Automatically downscaled to screen size" to "Автоматично стискається під екран",
            "Search Engine" to "Пошукова система",
            "Pick your default search engine. Private tabs can use a separate search engine in Settings." to "Оберіть пошук за замовчуванням. Для приватних вкладок його можна змінити в Налаштуваннях.",
            "Set as Default Browser" to "Браузер за замовчуванням",
            "Open links from apps and messengers directly in Quell — with built-in ad/popup blocking and inline translation." to "Відкривайте посилання одразу в Quell — із блокуванням реклами та перекладачем.",
            "✓ Quell is set as your default browser" to "✓ Quell уже встановлено за замовчуванням",
            "Ready to go" to "Готово до роботи",
            "• Quell Shield v2 (39,000+ auto-updating ad & popup rules)\n• Chrome Web Store, Firefox AMO extensions & UserScripts\n• Built-in Rust inline page translator (0 MB idle RAM)" to "• Quell Shield v2 (39 000+ правил, автооновлення)\n• Розширення Chrome Web Store, Firefox AMO та UserScripts\n• Вбудований Rust-перекладач сторінок",
            "App Language" to "Мова інтерфейсу",
            "About Quell" to "Про Quell",
            "Quell v1.0.0 · Android browser powered by custom GeckoView Lite 162 + Rust" to "Quell v1.0.0 · Android-браузер на кастомному GeckoView Lite 162 + Rust",
            "Open tabs — " to "Відкрито вкладок — ",
            "\nActive sessions — " to "\nАктивних сесій — ",
            "\nBlocked requests — " to "\nЗаблоковано запитів — ",
            "Settings" to "Налаштування",
            "Top · auto-hide" to "Зверху · автоприховування",
            "Top · pinned" to "Зверху · закріплена",
            "Appearance" to "Зовнішній вигляд",
            "accent & opacity" to "колір і прозорість",
            "Home Screen" to "Стартова сторінка",
            "Wallpaper & Speed Dial" to "Шпалери та швидкий набір",
            "Address Bar" to "Адресний рядок",
            "Tabs" to "Вкладки",
            "Grid" to "Сітка",
            "List" to "Список",
            "Search (normal tabs)" to "Пошук (звичайні вкладки)",
            "Search (private tabs)" to "Пошук (приватні вкладки)",
            "Privacy & Shield" to "Приватність і захист",
            "History paused" to "Запис історії вимкнено",
            "Adblock v2, history & clear data" to "Adblock v2, історія та очищення даних",
            "Passwords" to "Паролі",
            "Logins, CSV import & export" to "Логіни, імпорт і експорт CSV",
            "UserScripts" to "Користувацькі скрипти",
            "Install & manage" to "Встановлення та керування",
            "Extensions" to "Розширення",
            "Default Browser" to "Браузер за замовчуванням",
            "Active" to "Встановлено",
            "Set in Android" to "Обрати в системі",
            "Setup Wizard" to "Майстер швидкого налаштування",
            "Free Memory" to "Звільнити пам'ять",
            "Bookmarks" to "Закладки",
            "History" to "Історія",
            "Notes" to "Нотатки",
            "Reading" to "Читання",
            "Downloads" to "Завантаження",
            "Recently Closed" to "Нещодавно закриті",
            "Quell is already the default browser" to "Quell уже встановлено за замовчуванням",
            "Open Android Default Apps settings" to "Відкрийте системні налаштування програм за замовчуванням",
            "Could not load image" to "Не вдалося завантажити зображення"
        ),
        MODE_DE to mapOf(
            "System default" to "Systemstandard",
            "System" to "System",
            "Skip" to "Überspringen",
            "Back" to "Zurück",
            "Continue" to "Weiter",
            "Start Browsing" to "Loslegen",
            "Welcome to Quell" to "Willkommen bei Quell",
            "Fast, lightweight browser built on GeckoView + Rust with Chrome & Firefox extensions, built-in Adblock, and inline translator. Choose your language:" to "Schneller, schlanker Browser mit GeckoView + Rust, Chrome-/Firefox-Erweiterungen, Adblock und Übersetzer. Sprache wählen:",
            "Automatically follows your Android language" to "Folgt automatisch der Android-Sprache",
            "Theme & Accent" to "Design & Akzent",
            "Choose a comfortable theme and accent color. Changes apply instantly." to "Wähle Design und Akzentfarbe. Änderungen gelten sofort.",
            "Dark" to "Dunkel",
            "Balanced dark graphite" to "Ausgewogenes dunkles Graphit",
            "Pure black for OLED screens" to "Reines Schwarz für OLED-Displays",
            "Light" to "Hell",
            "Crisp minimalist light UI" to "Klares minimalistisches Design",
            "Accent Color" to "Akzentfarbe",
            "Toolbar Position" to "Leistenposition",
            "Pick where you prefer the address bar — classic top or bottom for easy one-handed reach." to "Wähle die Position der Adressleiste — klassisch oben oder unten für Einhandbedienung.",
            "Top" to "Oben",
            "Bottom" to "Unten",
            "Home Wallpaper" to "Startseiten-Hintergrund",
            "Keep the clean minimalist gradient or choose your own photo for the home screen." to "Behalte den schlichten Farbverlauf oder wähle ein eigenes Foto.",
            "Default Quell Gradient" to "Standard-Quell-Verlauf",
            "Clean look, 0 MB extra memory" to "Schlicht, 0 MB zusätzlicher RAM",
            "Custom photo selected (change)" to "Eigenes Foto gewählt (ändern)",
            "Choose photo from gallery" to "Foto aus Galerie wählen",
            "Automatically downscaled to screen size" to "Wird automatisch auf Bildschirmgröße skaliert",
            "Search Engine" to "Suchmaschine",
            "Pick your default search engine. Private tabs can use a separate search engine in Settings." to "Wähle deine Standardsuchmaschine. Private Tabs können eine eigene nutzen.",
            "Set as Default Browser" to "Als Standardbrowser festlegen",
            "Open links from apps and messengers directly in Quell — with built-in ad/popup blocking and inline translation." to "Öffne Links direkt in Quell — mit Werbe-/Popup-Blocker und Übersetzer.",
            "✓ Quell is set as your default browser" to "✓ Quell ist als Standardbrowser festgelegt",
            "Ready to go" to "Startklar",
            "App Language" to "App-Sprache",
            "About Quell" to "Über Quell",
            "Settings" to "Einstellungen",
            "Top · auto-hide" to "Oben · automatisch ausblenden",
            "Top · pinned" to "Oben · fixiert",
            "Appearance" to "Darstellung",
            "accent & opacity" to "Akzent & Transparenz",
            "Home Screen" to "Startseite",
            "Wallpaper & Speed Dial" to "Hintergrund & Kurzwahl",
            "Address Bar" to "Adressleiste",
            "Tabs" to "Tabs",
            "Grid" to "Raster",
            "List" to "Liste",
            "Search (normal tabs)" to "Suche (normale Tabs)",
            "Search (private tabs)" to "Suche (private Tabs)",
            "Privacy & Shield" to "Datenschutz & Schutz",
            "History paused" to "Verlauf pausiert",
            "Adblock v2, history & clear data" to "Adblock v2, Verlauf & Daten löschen",
            "Passwords" to "Passwörter",
            "Logins, CSV import & export" to "Logins, CSV-Import & Export",
            "UserScripts" to "Benutzerskripte",
            "Install & manage" to "Installieren & verwalten",
            "Extensions" to "Erweiterungen",
            "Default Browser" to "Standardbrowser",
            "Active" to "Aktiv",
            "Set in Android" to "In Android festlegen",
            "Setup Wizard" to "Einrichtungsassistent",
            "Free Memory" to "Speicher freigeben",
            "Bookmarks" to "Lesezeichen",
            "History" to "Verlauf",
            "Notes" to "Notizen",
            "Reading" to "Leseliste",
            "Downloads" to "Downloads",
            "Recently Closed" to "Kürzlich geschlossen"
        ),
        MODE_FR to mapOf(
            "System default" to "Langue du système",
            "System" to "Système",
            "Skip" to "Passer",
            "Back" to "Retour",
            "Continue" to "Continuer",
            "Start Browsing" to "Commencer",
            "Welcome to Quell" to "Bienvenue dans Quell",
            "Fast, lightweight browser built on GeckoView + Rust with Chrome & Firefox extensions, built-in Adblock, and inline translator. Choose your language:" to "Navigateur rapide sur GeckoView + Rust avec extensions Chrome/Firefox, bloqueur de pub et traducteur. Choisissez votre langue :",
            "Automatically follows your Android language" to "Suit automatiquement la langue d'Android",
            "Theme & Accent" to "Thème et accent",
            "Choose a comfortable theme and accent color. Changes apply instantly." to "Choisissez un thème et une couleur d'accentuation. Effet immédiat.",
            "Dark" to "Sombre",
            "Balanced dark graphite" to "Graphite sombre équilibré",
            "Pure black for OLED screens" to "Noir pur pour écrans OLED",
            "Light" to "Clair",
            "Crisp minimalist light UI" to "Interface claire minimaliste",
            "Accent Color" to "Couleur d'accentuation",
            "Toolbar Position" to "Position de la barre",
            "Pick where you prefer the address bar — classic top or bottom for easy one-handed reach." to "Placez la barre d'adresse en haut ou en bas pour une utilisation à une main.",
            "Top" to "En haut",
            "Bottom" to "En bas",
            "Home Wallpaper" to "Fond d'accueil",
            "Default Quell Gradient" to "Dégradé Quell par défaut",
            "Choose photo from gallery" to "Choisir une photo",
            "Search Engine" to "Moteur de recherche",
            "Set as Default Browser" to "Définir par défaut",
            "App Language" to "Langue de l'application",
            "About Quell" to "À propos de Quell",
            "Settings" to "Paramètres",
            "Appearance" to "Apparence",
            "accent & opacity" to "accent et opacité",
            "Home Screen" to "Page d'accueil",
            "Address Bar" to "Barre d'adresse",
            "Tabs" to "Onglets",
            "Grid" to "Grille",
            "List" to "Liste",
            "Privacy & Shield" to "Confidentialité & Bouclier",
            "Passwords" to "Mots de passe",
            "Extensions" to "Extensions",
            "Default Browser" to "Navigateur par défaut",
            "Active" to "Actif",
            "Set in Android" to "Configurer dans Android",
            "Setup Wizard" to "Assistant de configuration",
            "Free Memory" to "Libérer la mémoire",
            "Bookmarks" to "Favoris",
            "History" to "Historique",
            "Notes" to "Notes",
            "Reading" to "Lecture",
            "Downloads" to "Téléchargements",
            "Recently Closed" to "Récemment fermés"
        ),
        MODE_ES to mapOf(
            "System default" to "Predeterminado del sistema",
            "System" to "Sistema",
            "Skip" to "Omitir",
            "Back" to "Atrás",
            "Continue" to "Continuar",
            "Start Browsing" to "Empezar a navegar",
            "Welcome to Quell" to "Bienvenido a Quell",
            "Fast, lightweight browser built on GeckoView + Rust with Chrome & Firefox extensions, built-in Adblock, and inline translator. Choose your language:" to "Navegador rápido con GeckoView + Rust, extensiones de Chrome/Firefox, bloqueador y traductor integrado. Elige tu idioma:",
            "Automatically follows your Android language" to "Sigue automáticamente el idioma de Android",
            "Theme & Accent" to "Tema y acento",
            "Dark" to "Oscuro",
            "Light" to "Claro",
            "Accent Color" to "Color de acento",
            "Toolbar Position" to "Posición de la barra",
            "Top" to "Arriba",
            "Bottom" to "Abajo",
            "Home Wallpaper" to "Fondo de inicio",
            "Default Quell Gradient" to "Degradado Quell",
            "Choose photo from gallery" to "Elegir foto de la galería",
            "Search Engine" to "Buscador",
            "Set as Default Browser" to "Navegador predeterminado",
            "App Language" to "Idioma de la app",
            "About Quell" to "Acerca de Quell",
            "Settings" to "Ajustes",
            "Appearance" to "Apariencia",
            "accent & opacity" to "color y opacidad",
            "Home Screen" to "Inicio",
            "Address Bar" to "Barra de direcciones",
            "Tabs" to "Pestañas",
            "Grid" to "Cuadrícula",
            "List" to "Lista",
            "Privacy & Shield" to "Privacidad y escudo",
            "Passwords" to "Contraseñas",
            "Extensions" to "Extensiones",
            "Default Browser" to "Navegador predeterminado",
            "Active" to "Activo",
            "Set in Android" to "Elegir en Android",
            "Setup Wizard" to "Asistente de configuración",
            "Free Memory" to "Liberar memoria",
            "Bookmarks" to "Marcadores",
            "History" to "Historial",
            "Notes" to "Notas",
            "Reading" to "Lectura",
            "Downloads" to "Descargas",
            "Recently Closed" to "Cerradas recientemente"
        ),
        MODE_PT to mapOf(
            "System default" to "Padrão do sistema",
            "System" to "Sistema",
            "Skip" to "Pular",
            "Back" to "Voltar",
            "Continue" to "Continuar",
            "Start Browsing" to "Começar",
            "Welcome to Quell" to "Bem-vindo ao Quell",
            "Automatically follows your Android language" to "Segue automaticamente o idioma do Android",
            "Theme & Accent" to "Tema e destaque",
            "Dark" to "Escuro",
            "Light" to "Claro",
            "Accent Color" to "Cor de destaque",
            "Toolbar Position" to "Posição da barra",
            "Top" to "Topo",
            "Bottom" to "Inferior",
            "Home Wallpaper" to "Papel de parede",
            "Search Engine" to "Mecanismo de busca",
            "Set as Default Browser" to "Definir como padrão",
            "App Language" to "Idioma do app",
            "About Quell" to "Sobre o Quell",
            "Settings" to "Configurações",
            "Appearance" to "Aparência",
            "Home Screen" to "Tela inicial",
            "Address Bar" to "Barra de endereços",
            "Tabs" to "Abas",
            "Grid" to "Grade",
            "List" to "Lista",
            "Privacy & Shield" to "Privacidade e proteção",
            "Passwords" to "Senhas",
            "Extensions" to "Extensões",
            "Default Browser" to "Navegador padrão",
            "Active" to "Ativo",
            "Setup Wizard" to "Assistente inicial",
            "Free Memory" to "Liberar memória",
            "Bookmarks" to "Favoritos",
            "History" to "Histórico",
            "Notes" to "Notas",
            "Reading" to "Leitura",
            "Downloads" to "Downloads",
            "Recently Closed" to "Fechadas recentemente"
        ),
        MODE_IT to mapOf(
            "System default" to "Predefinito di sistema",
            "System" to "Sistema",
            "Skip" to "Salta",
            "Back" to "Indietro",
            "Continue" to "Continua",
            "Start Browsing" to "Inizia",
            "Welcome to Quell" to "Benvenuto in Quell",
            "Theme & Accent" to "Tema e accento",
            "Dark" to "Scuro",
            "Light" to "Chiaro",
            "Toolbar Position" to "Posizione barra",
            "Top" to "In alto",
            "Bottom" to "In basso",
            "Home Wallpaper" to "Sfondo home",
            "Search Engine" to "Motore di ricerca",
            "Set as Default Browser" to "Browser predefinito",
            "App Language" to "Lingua app",
            "About Quell" to "Info su Quell",
            "Settings" to "Impostazioni",
            "Appearance" to "Aspetto",
            "Home Screen" to "Home",
            "Address Bar" to "Barra indirizzi",
            "Tabs" to "Schede",
            "Grid" to "Griglia",
            "List" to "Elenco",
            "Privacy & Shield" to "Privacy e scudo",
            "Passwords" to "Password",
            "Extensions" to "Estensioni",
            "Default Browser" to "Browser predefinito",
            "Setup Wizard" to "Configurazione guidata",
            "Free Memory" to "Libera memoria",
            "Bookmarks" to "Segnalibri",
            "History" to "Cronologia",
            "Notes" to "Note",
            "Reading" to "Lettura",
            "Downloads" to "Download"
        ),
        MODE_PL to mapOf(
            "System default" to "Domyślny systemu",
            "System" to "Systemowy",
            "Skip" to "Pomiń",
            "Back" to "Wstecz",
            "Continue" to "Dalej",
            "Start Browsing" to "Rozpocznij",
            "Welcome to Quell" to "Witaj w Quell",
            "Theme & Accent" to "Motyw i akcent",
            "Dark" to "Ciemny",
            "Light" to "Jasny",
            "Toolbar Position" to "Położenie paska",
            "Top" to "Góra",
            "Bottom" to "Dół",
            "Home Wallpaper" to "Tapeta startowa",
            "Search Engine" to "Wyszukiwarka",
            "Set as Default Browser" to "Domyślna przeglądarka",
            "App Language" to "Język aplikacji",
            "About Quell" to "O Quell",
            "Settings" to "Ustawienia",
            "Appearance" to "Wygląd",
            "Home Screen" to "Ekran startowy",
            "Address Bar" to "Pasek adresu",
            "Tabs" to "Karty",
            "Grid" to "Siatka",
            "List" to "Lista",
            "Privacy & Shield" to "Prywatność i ochrona",
            "Passwords" to "Hasła",
            "Extensions" to "Rozszerzenia",
            "Default Browser" to "Domyślna przeglądarka",
            "Setup Wizard" to "Kreator konfiguracji",
            "Free Memory" to "Zwolnij pamięć",
            "Bookmarks" to "Zakładki",
            "History" to "Historia",
            "Notes" to "Notatki",
            "Reading" to "Do przeczytania",
            "Downloads" to "Pobrane"
        ),
        MODE_TR to mapOf(
            "System default" to "Sistem varsayılanı",
            "System" to "Sistem",
            "Skip" to "Atla",
            "Back" to "Geri",
            "Continue" to "Devam",
            "Start Browsing" to "Başla",
            "Welcome to Quell" to "Quell'e Hoş Geldiniz",
            "Theme & Accent" to "Tema ve vurgu",
            "Dark" to "Koyu",
            "Light" to "Açık",
            "Toolbar Position" to "Araç çubuğu konumu",
            "Top" to "Üst",
            "Bottom" to "Alt",
            "Home Wallpaper" to "Ana ekran duvar kağıdı",
            "Search Engine" to "Arama motoru",
            "Set as Default Browser" to "Varsayılan tarayıcı yap",
            "App Language" to "Uygulama dili",
            "About Quell" to "Quell hakkında",
            "Settings" to "Ayarlar",
            "Appearance" to "Görünüm",
            "Home Screen" to "Ana sayfa",
            "Address Bar" to "Adres çubuğu",
            "Tabs" to "Sekmeler",
            "Grid" to "Izgara",
            "List" to "Liste",
            "Privacy & Shield" to "Gizlilik ve kalkan",
            "Passwords" to "Parolalar",
            "Extensions" to "Uzantılar",
            "Default Browser" to "Varsayılan tarayıcı",
            "Setup Wizard" to "Kurulum sihirbazı",
            "Free Memory" to "Belleği temizle",
            "Bookmarks" to "Yer imleri",
            "History" to "Geçmiş",
            "Notes" to "Notlar",
            "Reading" to "Okuma listesi",
            "Downloads" to "İndirilenler"
        ),
        MODE_ZH to mapOf(
            "System default" to "跟随系统",
            "System" to "系统默认",
            "Skip" to "跳过",
            "Back" to "返回",
            "Continue" to "继续",
            "Start Browsing" to "开始浏览",
            "Welcome to Quell" to "欢迎使用 Quell",
            "Fast, lightweight browser built on GeckoView + Rust with Chrome & Firefox extensions, built-in Adblock, and inline translator. Choose your language:" to "基于 GeckoView + Rust 的轻量级快速浏览器，支持 Chrome/Firefox 扩展、内置广告拦截和网页翻译。请选择语言：",
            "Automatically follows your Android language" to "自动跟随 Android 系统语言",
            "Theme & Accent" to "主题与强调色",
            "Dark" to "深色",
            "Light" to "浅色",
            "Accent Color" to "强调色",
            "Toolbar Position" to "地址栏位置",
            "Top" to "顶部",
            "Bottom" to "底部",
            "Home Wallpaper" to "主页壁纸",
            "Default Quell Gradient" to "默认 Quell 渐变",
            "Choose photo from gallery" to "从相册选择照片",
            "Search Engine" to "搜索引擎",
            "Set as Default Browser" to "设为默认浏览器",
            "App Language" to "界面语言",
            "About Quell" to "关于 Quell",
            "Settings" to "设置",
            "Appearance" to "外观",
            "Home Screen" to "主页",
            "Address Bar" to "地址栏",
            "Tabs" to "标签页",
            "Grid" to "网格",
            "List" to "列表",
            "Privacy & Shield" to "隐私与拦截",
            "Passwords" to "密码",
            "Extensions" to "扩展程序",
            "Default Browser" to "默认浏览器",
            "Active" to "已设置",
            "Setup Wizard" to "快速设置向导",
            "Free Memory" to "释放内存",
            "Bookmarks" to "书签",
            "History" to "历史记录",
            "Notes" to "笔记",
            "Reading" to "阅读列表",
            "Downloads" to "下载"
        ),
        MODE_JA to mapOf(
            "System default" to "システム設定に従う",
            "System" to "システム",
            "Skip" to "スキップ",
            "Back" to "戻る",
            "Continue" to "次へ",
            "Start Browsing" to "ブラウジング開始",
            "Welcome to Quell" to "Quell へようこそ",
            "Automatically follows your Android language" to "Android の言語設定を自動適用",
            "Theme & Accent" to "テーマとアクセント",
            "Dark" to "ダーク",
            "Light" to "ライト",
            "Accent Color" to "アクセントカラー",
            "Toolbar Position" to "ツールバーの位置",
            "Top" to "上部",
            "Bottom" to "下部",
            "Home Wallpaper" to "ホーム壁紙",
            "Search Engine" to "検索エンジン",
            "Set as Default Browser" to "デフォルトブラウザに設定",
            "App Language" to "アプリ言語",
            "About Quell" to "Quell について",
            "Settings" to "設定",
            "Appearance" to "外観",
            "Home Screen" to "ホーム画面",
            "Address Bar" to "アドレスバー",
            "Tabs" to "タブ",
            "Grid" to "グリッド",
            "List" to "リスト",
            "Privacy & Shield" to "プライバシーと保護",
            "Passwords" to "パスワード",
            "Extensions" to "拡張機能",
            "Default Browser" to "デフォルトブラウザ",
            "Active" to "設定済み",
            "Setup Wizard" to "セットアップウィザード",
            "Free Memory" to "メモリ解放",
            "Bookmarks" to "ブックマーク",
            "History" to "履歴",
            "Notes" to "メモ",
            "Reading" to "リーディングリスト",
            "Downloads" to "ダウンロード"
        ),
        MODE_KO to mapOf(
            "System default" to "시스템 기본값",
            "System" to "시스템",
            "Skip" to "건너뛰기",
            "Back" to "뒤로",
            "Continue" to "계속",
            "Start Browsing" to "시작하기",
            "Welcome to Quell" to "Quell에 오신 것을 환영합니다",
            "Automatically follows your Android language" to "Android 시스템 언어를 자동으로 따릅니다",
            "Theme & Accent" to "테마 및 강조 색상",
            "Dark" to "다크",
            "Light" to "라이트",
            "Accent Color" to "강조 색상",
            "Toolbar Position" to "툴바 위치",
            "Top" to "상단",
            "Bottom" to "하단",
            "Home Wallpaper" to "홈 배경화면",
            "Search Engine" to "검색 엔진",
            "Set as Default Browser" to "기본 브라우저로 설정",
            "App Language" to "앱 언어",
            "About Quell" to "Quell 정보",
            "Settings" to "설정",
            "Appearance" to "모양",
            "Home Screen" to "홈 화면",
            "Address Bar" to "주소 표시줄",
            "Tabs" to "탭",
            "Grid" to "격자",
            "List" to "목록",
            "Privacy & Shield" to "개인정보 및 차단",
            "Passwords" to "비밀번호",
            "Extensions" to "확장 프로그램",
            "Default Browser" to "기본 브라우저",
            "Active" to "설정됨",
            "Setup Wizard" to "초기 설정 마법사",
            "Free Memory" to "메모리 정리",
            "Bookmarks" to "북마크",
            "History" to "방문 기록",
            "Notes" to "메모",
            "Reading" to "읽기 목록",
            "Downloads" to "다운로드"
        )
    )
}
