"""Contract checks for the native design entry points and resources."""
from pathlib import Path
import xml.etree.ElementTree as ET
root = Path(__file__).resolve().parents[1]
src = root / 'src/org/quell/browser'
activity = (src / 'MainActivity.kt').read_text()
overlay = (src / 'ui/QuellOverlays.kt').read_text()
modules = activity.split('btnModules.setOnClickListener {',1)[1].split('navTabs.setOnClickListener',1)[0]
assert 'openExtensions' in modules and 'openShieldSheet' not in modules
assert 'ic_home' in activity and 'navSearch.setImageResource' in activity
assert 'StorePage.parse' in activity and 'Установить в Quell' in activity
assert 'Добавить расширение' in overlay and all(x in overlay for x in ('Магазин Firefox','Магазин Chrome','Из файла'))
assert 'ic_plume' in (root/'res/layout/activity_main.xml').read_text()
for name in ['foreground','monochrome']:
    paths=ET.parse(root / f'res/drawable/ic_launcher_{name}.xml').findall('.//path')
    assert len(paths)==2
print('Plume native entry points present')

# The scroll path must never resize the underlying EGL surface.
gestures = activity.split('override fun onScrollChanged(', 1)[1].split('override fun isProtectionEnabledForUrl', 1)[0]
insets = activity.split('private fun applyChromeInsets()', 1)[1].split('private fun applyAndPersistTheme', 1)[0]
progress = activity.split('override fun onProgressChange(', 1)[1].split('override fun onNavigationStateChange', 1)[0]
assert 'topBarHidden' not in insets and 'scrollAccumPx' not in gestures
assert 'setDynamicToolbarMaxHeight(' in activity and 'setVerticalClipping(-' in activity
assert 'topBarOffsetPx' in gestures and 'applyChromeInsets()' not in gestures
assert 'progress >= 100' in progress and 'finishRefresh(' in progress
assert 'ValueAnimator.INFINITE' in activity and 'removeCallbacks(refreshTimeout)' in activity
assert 'topIdx + 1' in activity
print('Toolbar geometry and refresh lifecycle hooks present')
home = activity.split('private fun leaveHome()', 1)[1].split('private fun currentListing', 1)[0]
assert 'ActivateOrRestore' in home
assert 'onTouchEventForDetailResult' in activity and 'SCROLLABLE_FLAG_TOP' in activity
assert 'if (autoInstallVerified && origin != null && key != null && prepared.storeKey == key)' in activity
assert 'startExtensionInstallFromInput' in activity and 'autoInstallVerified' not in activity.split('private fun startExtensionInstallFromInput', 1)[1].split('private fun ', 1)[0]
assert 'isStoreActionBlocked()' in activity
assert 'syncInstallButton(pushState = false)' in activity and 'if (prev == next) return@runOnUiThread' in activity
assert 'isPrivate != tab.isPrivate' in activity
bg_js = (root / 'assets/extensions/quell_shield/background.js').read_text()
assert 'm.origin + m.pathname' in bg_js and 'const isActive = sender.tab.active === true;' in bg_js
assert 'typeof state.isPrivate !== "boolean"' in bg_js and 'activeStoreTabId' in bg_js and 'forgetStoreTab' in bg_js and 'tabs.onActivated' in bg_js
sr_js = (root / 'assets/extensions/quell_shield/store_replace.js').read_text()
assert 'reportStatus(true, true)' in sr_js and 'replacedPairs = new Map()' in sr_js and 'ownedButtons = new WeakSet()' in sr_js and 'ev.persisted' in sr_js and 'href: window.location.href' in sr_js
gh_kt = (src / 'gecko/GeckoHost.kt').read_text()
assert 'if (state.optBoolean("isPrivate", true)) null else state' in gh_kt
assert 'obj.opt("isPrivate") !is Boolean' in gh_kt
print('Home reattachment, nested scroll and store safeguards present')
assert 'pullDecisionPending' in activity and 'gemini.google.com' in activity
assert 'PasswordActivity::class.java' in activity
vault = ET.parse(root / 'AndroidManifest.xml').find(".//activity[@{http://schemas.android.com/apk/res/android}name='org.quell.browser.passwords.PasswordActivity']")
assert vault is not None and vault.get('{http://schemas.android.com/apk/res/android}exported') == 'false'
print('Refresh decision and private vault entry point present')
manifest = (root / 'AndroidManifest.xml').read_text()
assert 'android:enableOnBackInvokedCallback="true"' in manifest
assert 'navBack.setOnClickListener { handleBackAction() }' in activity
assert 'moveTaskToBack(true)' in activity and 'returnToOpener()' in activity
sheets = (src / 'ui/PlumeSheet.kt').read_text()
assert 'dialog.setOnCancelListener' in sheets
assert 'markActiveExtensionSession(if (home) null else session)' in (src / 'gecko/GeckoHost.kt').read_text()
print('System back and extension session isolation present')
assert 'live.optionalOrigins + live.grantedOptionalOrigins' in overlay
assert 'if (grant) meta.optionalOrigins else meta.grantedOptionalOrigins' in (src / 'gecko/GeckoHost.kt').read_text()
assert 'changeSiteAccess(extId, name, listOf(origin), next)' in overlay
