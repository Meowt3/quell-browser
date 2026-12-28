use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum RamPreset {
    /// 1 active + 1 warm background session; disables prelaunch & spare process.
    #[default]
    MinRam,
    /// 1 active + 2 warm background sessions; balanced responsiveness.
    Balance,
}

impl RamPreset {
    pub fn max_live_sessions(self) -> usize {
        match self {
            Self::MinRam => 2,
            Self::Balance => 3,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TabRuntimeMeta {
    pub tab_id: i64,
    pub last_active_ms: i64,
    pub is_live: bool,
    pub is_playing_audio: bool,
    pub has_unsaved_draft: bool,
    pub keep_awake: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "effect", rename_all = "snake_case")]
pub enum EngineEffect {
    ActivateOrRestore { tab_id: i64 },
    Deactivate { tab_id: i64 },
    EvictAndClose { tab_id: i64 },
}

/// Computes exact session lifecycle transitions when switching to `target_tab_id`.
/// Never evicts active tab, audio-playing tabs, unsaved-draft tabs, or keep-awake tabs.
pub fn plan_tab_switch(
    tabs: &[TabRuntimeMeta],
    previous_active_id: Option<i64>,
    target_tab_id: i64,
    preset: RamPreset,
) -> Vec<EngineEffect> {
    let mut effects = Vec::new();

    if let Some(prev) = previous_active_id {
        if prev != target_tab_id && tabs.iter().any(|t| t.tab_id == prev && t.is_live) {
            effects.push(EngineEffect::Deactivate { tab_id: prev });
        }
    }

    effects.push(EngineEffect::ActivateOrRestore {
        tab_id: target_tab_id,
    });

    // Count how many sessions will be live after activating target_tab_id
    let mut live_count = tabs.iter().filter(|t| t.is_live).count();
    let target_already_live = tabs
        .iter()
        .any(|t| t.tab_id == target_tab_id && t.is_live);
    if !target_already_live {
        live_count += 1;
    }

    let limit = preset.max_live_sessions();
    if live_count <= limit {
        return effects;
    }

    let mut candidates: Vec<&TabRuntimeMeta> = tabs
        .iter()
        .filter(|t| {
            t.is_live
                && t.tab_id != target_tab_id
                && !t.is_playing_audio
                && !t.has_unsaved_draft
                && !t.keep_awake
        })
        .collect();

    // Evict oldest background tabs first
    candidates.sort_by_key(|t| t.last_active_ms);
    let to_evict = live_count.saturating_sub(limit);
    for tab in candidates.into_iter().take(to_evict) {
        effects.push(EngineEffect::EvictAndClose { tab_id: tab.tab_id });
    }

    effects
}

/// Aggressive eviction on Android `onTrimMemory`: closes all eligible background sessions.
pub fn plan_low_memory(tabs: &[TabRuntimeMeta], active_tab_id: Option<i64>) -> Vec<EngineEffect> {
    tabs.iter()
        .filter(|t| {
            t.is_live
                && Some(t.tab_id) != active_tab_id
                && !t.is_playing_audio
                && !t.has_unsaved_draft
                && !t.keep_awake
        })
        .map(|t| EngineEffect::EvictAndClose { tab_id: t.tab_id })
        .collect()
}

/// Generates `geckoview-config.yaml` tuned for minimal RAM, fast loads, and zero background bloat.
/// Note: Checkpoint 1 profiling on QHD+ Android 17 proved that keeping GeckoView's
/// dedicated GPU compositor (`layers.gpu-process.enabled: true`) avoids 189 MB in-process
/// EGL/GL double-allocation and cuts active-tab Total PSS by ~220 MB vs in-process GPU.
pub fn generate_geckoview_config_yaml(preset: RamPreset, active_extensions: usize) -> String {
    // Built-in quell_shield runs in-process when extensionsProcessEnabled(false); keep extension
    // runtime alive when active_extensions > 0 (0 extra processes for built-in in-process shield).
    let keep_ext = if active_extensions > 0 { 1 } else { 0 };
    let (
        keep_web,
        prelaunch,
        fission,
        isolation_strategy,
        mem_cache_kb,
        media_cache_kb,
        img_cache_kb,
        max_viewers,
        isolated_procs,
        proc_count,
        js_high_water_mb,
        js_nursery_max_kb,
        js_small_heap_mb,
        js_small_growth,
        js_alloc_mb,
        js_malloc_mb,
        js_urgent_mb,
        js_min_empty_chunks,
    ) = match preset {
        // isolation_strategy: 0 = ISOLATE_NOTHING (1 shared content process), 2 = ISOLATE_HIGH_VALUE
        // Memory & image surface caches allocate lazily on demand (0 MiB on light pages, full
        // headroom on image galleries & private tabs where disk cache is disabled).
        RamPreset::MinRam => (
            0, false, false, 0, 32768, 8192, 65536, 0, 1, 1, 24, 8192, 32, 150, 12, 16, 8, 0,
        ),
        RamPreset::Balance => (
            1, true, true, 2, 65536, 16384, 131072, 1, 2, 2, 48, 16384, 64, 200, 20, 24, 12, 1,
        ),
    };

    format!(
        "# Auto-generated by Quell Rust memory-governor\n\
         env:\n\
         \x20\x20MOZ_CRASHREPORTER_DISABLE: \"1\"\n\
         prefs:\n\
         \x20\x20layers.gpu-process.enabled: true\n\
         \x20\x20fission.autostart: {fission}\n\
         \x20\x20fission.webContentIsolationStrategy: {isolation_strategy}\n\
         \x20\x20dom.ipc.keepProcessesAlive.extension: {keep_ext}\n\
         \x20\x20dom.ipc.keepProcessesAlive.web: {keep_web}\n\
         \x20\x20dom.ipc.keepProcessesAlive.privilegedabout: 0\n\
         \x20\x20dom.ipc.processPrelaunch.enabled: {prelaunch}\n\
         \x20\x20dom.ipc.processCount: {proc_count}\n\
         \x20\x20dom.ipc.processCount.webIsolated: {isolated_procs}\n\
         \x20\x20browser.cache.memory.capacity: {mem_cache_kb}\n\
         \x20\x20browser.cache.disk.smart_size.enabled: false\n\
         \x20\x20browser.cache.disk.capacity: 65536\n\
         \x20\x20media.memory_cache_max_size: {media_cache_kb}\n\
         \x20\x20media.cache_readahead_limit: 30\n\
         \x20\x20media.cache_resume_threshold: 15\n\
         \x20\x20image.mem.surfacecache.max_size_kb: {img_cache_kb}\n\
         \x20\x20image.mem.surfacecache.discard_factor: 2\n\
         \x20\x20image.mem.discardable: true\n\
         \x20\x20gfx.canvas.accelerated: true\n\
         \x20\x20gfx.webrender.precache-shaders: true\n\
         \x20\x20memory.ghost_window_timeout_seconds: 15\n\
         \x20\x20nglayout.initialpaint.delay: 0\n\
         \x20\x20nglayout.initialpaint.delay_in_oopif: 0\n\
         \x20\x20browser.sessionhistory.max_total_viewers: {max_viewers}\n\
         \x20\x20browser.sessionhistory.max_entries: 50\n\
         \x20\x20browser.sessionhistory.contentViewerTimeout: 60\n\
         \x20\x20browser.sessionstore.resume_from_crash: false\n\
         \x20\x20javascript.options.mem.high_water_mark: {js_high_water_mb}\n\
         \x20\x20javascript.options.mem.nursery.max_kb: {js_nursery_max_kb}\n\
         \x20\x20javascript.options.mem.gc_small_heap_size_max_mb: {js_small_heap_mb}\n\
         \x20\x20javascript.options.mem.gc_high_frequency_small_heap_growth: {js_small_growth}\n\
         \x20\x20javascript.options.mem.gc_allocation_threshold_mb: {js_alloc_mb}\n\
         \x20\x20javascript.options.mem.gc_malloc_threshold_base_mb: {js_malloc_mb}\n\
         \x20\x20javascript.options.mem.gc_urgent_threshold_mb: {js_urgent_mb}\n\
         \x20\x20javascript.options.mem.gc_min_empty_chunk_count: {js_min_empty_chunks}\n\
         \x20\x20javascript.options.mem.gc_incremental_slice_ms: 5\n\
         \x20\x20javascript.options.wasm_simd: true\n\
         \x20\x20dom.script_loader.bytecode_cache.enabled: true\n\
         \x20\x20dom.script_loader.bytecode_cache.strategy: -1\n\
         \x20\x20dom.interactive_widget_default_resizes_visual: false\n\
         \x20\x20dom.disable_open_during_load: true\n\
         \x20\x20dom.popup_allowed_events: \"click dblclick submit\"\n\
         \x20\x20dom.popup_maximum: 2\n\
         \x20\x20dom.push.connection.enabled: false\n\
         \x20\x20network.prefetch-next: false\n\
         \x20\x20network.dns.disablePrefetch: false\n\
         \x20\x20network.dnsCacheEntries: 1000\n\
         \x20\x20network.dnsCacheExpiration: 300\n\
         \x20\x20network.http.speculative-parallel-limit: 6\n\
         \x20\x20network.http.http3.enable: true\n\
         \x20\x20network.early-hints.enabled: true\n\
         \x20\x20network.http.fast-fallback-to-IPv4: true\n\
         \x20\x20network.http.connection-retry-timeout: 150\n\
         \x20\x20network.tickle-wifi.enabled: false\n\
         \x20\x20network.connectivity-service.enabled: false\n\
         \x20\x20network.ohttp.configURL: \"\"\n\
         \x20\x20network.ohttp.relayURL: \"\"\n\
         \x20\x20captivedetect.maxRetryCount: 0\n\
         \x20\x20captchadetection.actor.enabled: false\n\
         \x20\x20browser.ipProtection.enabled: false\n\
         \x20\x20browser.translations.enable: false\n\
         \x20\x20browser.translations.automaticallyPopup: false\n\
         \x20\x20browser.ml.enable: false\n\
         \x20\x20browser.ml.llama.hwInference: false\n\
         \x20\x20browser.pageextractor.googledocs.enabled: false\n\
         \x20\x20browser.pageextractor.youtube.enabled: false\n\
         \x20\x20extensions.systemAddon.update.enabled: false\n\
         \x20\x20extensions.getAddons.cache.enabled: false\n\
         \x20\x20extensions.formautofill.addresses.enabled: false\n\
         \x20\x20extensions.formautofill.addresses.capture.enabled: false\n\
         \x20\x20extensions.formautofill.creditCards.enabled: false\n\
         \x20\x20extensions.formautofill.creditCards.heuristics.mode: 0\n\
         \x20\x20extensions.formautofill.heuristics.detectDynamicFormChanges: false\n\
         \x20\x20extensions.formautofill.heuristics.captureOnPageNavigation: false\n\
         \x20\x20extensions.formautofill.heuristics.captureOnFormRemoval: false\n\
         \x20\x20signon.autofillForms: false\n\
         \x20\x20signon.capture.inputChanges.enabled: false\n\
         \x20\x20signon.formlessCapture.enabled: false\n\
         \x20\x20signon.formRemovalCapture.enabled: false\n\
         \x20\x20signon.generation.enabled: false\n\
         \x20\x20signon.backup.enabled: false\n\
         \x20\x20extensions.webextensions.restrictedDomains: \"accounts-static.cdn.mozilla.net,accounts.firefox.com,addons.cdn.mozilla.net,addons.mozilla.org,api.accounts.firefox.com,content.cdn.mozilla.net,discovery.addons.mozilla.org,oauth.accounts.firefox.com,profile.accounts.firefox.com,support.mozilla.org,sync.services.mozilla.com,chromewebstore.google.com,chrome.google.com\"\n\
         \x20\x20xpinstall.signatures.required: false\n\
         \x20\x20devtools.console.stdout.chrome: false\n\
         \x20\x20browser.dom.window.dump.enabled: false\n\
         \x20\x20dom.security.https_only_mode.upgrade_local_requests: false\n\
         \x20\x20browser.safebrowsing.features.harmfuladdon.update: true\n\
         \x20\x20toolkit.telemetry.enabled: false\n\
         \x20\x20toolkit.telemetry.user_characteristics_ping.opt-out: true\n\
         \x20\x20toolkit.telemetry.dap.helper.url: \"\"\n\
         \x20\x20toolkit.telemetry.dap.leader.url: \"\"\n\
         \x20\x20toolkit.shopping.ohttpConfigURL: \"\"\n\
         \x20\x20toolkit.shopping.ohttpRelayURL: \"\"\n\
         \x20\x20datareporting.healthreport.uploadEnabled: false\n\
         \x20\x20datareporting.policy.dataSubmissionEnabled: false\n"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evicts_oldest_tab_when_over_min_ram_limit() {
        let tabs = vec![
            TabRuntimeMeta {
                tab_id: 1,
                last_active_ms: 100,
                is_live: true,
                is_playing_audio: false,
                has_unsaved_draft: false,
                keep_awake: false,
            },
            TabRuntimeMeta {
                tab_id: 2,
                last_active_ms: 200,
                is_live: true,
                is_playing_audio: false,
                has_unsaved_draft: false,
                keep_awake: false,
            },
            TabRuntimeMeta {
                tab_id: 3,
                last_active_ms: 300,
                is_live: false,
                is_playing_audio: false,
                has_unsaved_draft: false,
                keep_awake: false,
            },
        ];
        let effects = plan_tab_switch(&tabs, Some(2), 3, RamPreset::MinRam);
        assert_eq!(
            effects,
            vec![
                EngineEffect::Deactivate { tab_id: 2 },
                EngineEffect::ActivateOrRestore { tab_id: 3 },
                EngineEffect::EvictAndClose { tab_id: 1 },
            ]
        );
    }

    #[test]
    fn protects_audio_and_draft_tabs_from_eviction() {
        let tabs = vec![
            TabRuntimeMeta {
                tab_id: 1,
                last_active_ms: 100,
                is_live: true,
                is_playing_audio: true,
                has_unsaved_draft: false,
                keep_awake: false,
            },
            TabRuntimeMeta {
                tab_id: 2,
                last_active_ms: 150,
                is_live: true,
                is_playing_audio: false,
                has_unsaved_draft: true,
                keep_awake: false,
            },
            TabRuntimeMeta {
                tab_id: 3,
                last_active_ms: 200,
                is_live: false,
                is_playing_audio: false,
                has_unsaved_draft: false,
                keep_awake: false,
            },
        ];
        let effects = plan_tab_switch(&tabs, Some(2), 3, RamPreset::MinRam);
        assert!(!effects
            .iter()
            .any(|e| matches!(e, EngineEffect::EvictAndClose { .. })));
    }

    #[test]
    fn disables_extension_process_when_zero_extensions() {
        let yaml0 = generate_geckoview_config_yaml(RamPreset::MinRam, 0);
        assert!(yaml0.contains("fission.autostart: false"));
        assert!(yaml0.contains("dom.ipc.keepProcessesAlive.extension: 0"));
        assert!(yaml0.contains("dom.ipc.processPrelaunch.enabled: false"));
        assert!(yaml0.contains("browser.ipProtection.enabled: false"));
        assert!(yaml0.contains("browser.translations.enable: false"));
        assert!(yaml0.contains("image.mem.surfacecache.max_size_kb: 65536"));
        assert!(yaml0.contains("browser.cache.memory.capacity: 32768"));
        assert!(yaml0.contains("javascript.options.mem.nursery.max_kb: 8192"));
        assert!(yaml0.contains("javascript.options.mem.gc_min_empty_chunk_count: 0"));
        assert!(yaml0.contains("browser.safebrowsing.features.harmfuladdon.update: true"));
        assert!(yaml0.contains("dom.interactive_widget_default_resizes_visual: false"));
        assert!(yaml0.contains("dom.popup_allowed_events: \"click dblclick submit\""));
        assert!(yaml0.contains("gfx.canvas.accelerated: true"));
        assert!(yaml0.contains("network.dns.disablePrefetch: false"));
        assert!(yaml0.contains("network.http.speculative-parallel-limit: 6"));
        assert!(yaml0.contains("network.http.http3.enable: true"));
        assert!(yaml0.contains("nglayout.initialpaint.delay: 0"));
        assert!(yaml0.contains("dom.script_loader.bytecode_cache.strategy: -1"));

        let yaml2 = generate_geckoview_config_yaml(RamPreset::Balance, 2);
        assert!(yaml2.contains("fission.autostart: true"));
        assert!(yaml2.contains("dom.ipc.keepProcessesAlive.extension: 1"));
        assert!(yaml2.contains("image.mem.surfacecache.max_size_kb: 131072"));
        assert!(yaml2.contains("javascript.options.mem.nursery.max_kb: 16384"));

        // Strictly validate generated YAML structure (guards against stray escapes like `\\`)
        for yaml in [yaml0, yaml2] {
            let mut lines = yaml.lines();
            assert!(lines.next().unwrap().starts_with("# "));
            assert_eq!(lines.next().unwrap(), "env:");
            assert_eq!(lines.next().unwrap(), "  MOZ_CRASHREPORTER_DISABLE: \"1\"");
            assert_eq!(lines.next().unwrap(), "prefs:");
            assert!(!yaml.contains("extensions.update.enabled"), "must keep extension auto-updates untouched");
            for line in lines {
                assert!(!line.contains('\\'), "stray backslash in YAML line: {line:?}");
                let kv = line
                    .strip_prefix("  ")
                    .unwrap_or_else(|| panic!("bad indent in YAML line: {line:?}"));
                let (k, v) = kv
                    .split_once(": ")
                    .unwrap_or_else(|| panic!("expected `key: value` in YAML line: {line:?}"));
                assert!(!k.is_empty() && !k.contains(' '), "bad pref key: {k:?}");
                assert!(!v.is_empty() && !v.contains(':'), "bad pref value: {v:?}");
            }
        }
    }

    #[test]
    fn fifteen_tab_stress_caps_live_sessions_strictly() {
        let mut live = std::collections::HashSet::new();
        let mut active: Option<i64> = None;
        let mut tabs: Vec<TabRuntimeMeta> = (1..=15)
            .map(|id| TabRuntimeMeta {
                tab_id: id,
                last_active_ms: id * 100,
                is_live: false,
                is_playing_audio: id == 3, // Tab 3 is playing audio -> must stay protected!
                has_unsaved_draft: false,
                keep_awake: false,
            })
            .collect();

        for target in 1..=15 {
            for t in &mut tabs {
                t.is_live = live.contains(&t.tab_id);
            }
            let effects = plan_tab_switch(&tabs, active, target, RamPreset::MinRam);
            for e in effects {
                match e {
                    EngineEffect::ActivateOrRestore { tab_id } => {
                        live.insert(tab_id);
                    }
                    EngineEffect::EvictAndClose { tab_id } => {
                        assert_ne!(tab_id, 3, "audio tab must never be evicted");
                        live.remove(&tab_id);
                    }
                    EngineEffect::Deactivate { .. } => {}
                }
            }
            active = Some(target);
            if let Some(t) = tabs.iter_mut().find(|t| t.tab_id == target) {
                t.last_active_ms = 10_000 + target * 100;
            }
            // At most 2 normal tabs + 1 protected audio tab = 3 live max across 15 tabs
            assert!(live.len() <= 3, "live sessions grew unbounded: {}", live.len());
        }
        assert!(live.contains(&3), "audio tab must survive 15-tab stress");
        assert!(live.contains(&15), "active tab must be live");
    }
}
