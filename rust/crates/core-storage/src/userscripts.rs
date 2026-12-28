//! User scripts are data, never native code. Only approved metadata reaches Gecko.
use crate::{params, OptionalExtension, Result, Storage};
use anyhow::{bail, ensure};
use serde_json::{json, Value};

fn normalize_pattern(raw: &str) -> Result<String> {
    if matches!(raw, "*" | "<all_urls>") {
        return Ok("*://*/*".to_string());
    }
    let mut normalized = if let Some(rest) = raw.strip_prefix("http*://") {
        format!("*://{rest}")
    } else if let Some(rest) = raw.strip_prefix("HTTP*://") {
        format!("*://{rest}")
    } else if let Some((scheme, rest)) = raw.split_once("://") {
        format!("{}://{rest}", scheme.to_ascii_lowercase())
    } else {
        raw.to_string()
    };
    if let Some((scheme, rest)) = normalized.split_once("://") {
        if matches!(scheme, "*" | "http" | "https") && !rest.is_empty() && !rest.contains('/') {
            normalized.push_str("/*");
        }
    }
    let valid = normalized.split_once("://").is_some_and(|(scheme, rest)| {
        matches!(scheme, "*" | "http" | "https")
            && rest.split_once('/').is_some_and(|(host, _)| {
                let domain = host.strip_prefix("*.").unwrap_or(host);
                host == "*"
                    || (!domain.is_empty()
                        && domain.split('.').all(|label| {
                            !label.is_empty()
                                && label.len() <= 63
                                && !label.starts_with('-')
                                && !label.ends_with('-')
                                && label
                                    .bytes()
                                    .all(|c| c.is_ascii_alphanumeric() || c == b'-')
                        }))
            })
    });
    ensure!(
        valid && !normalized.contains(['\\', ' ', '#']),
        "Поддерживаются только шаблоны HTTP(S) с путём"
    );
    Ok(normalized)
}

fn is_disallowed_connect_host(host: &str, wildcard: bool) -> bool {
    let lower = host.trim_end_matches('.').to_ascii_lowercase();
    if lower == "localhost"
        || [
            ".localhost",
            ".local",
            ".lan",
            ".internal",
            ".home.arpa",
            ".test",
            ".invalid",
        ]
        .iter()
        .any(|sfx| lower.ends_with(sfx))
    {
        return true;
    }
    if !wildcard {
        return false;
    }
    // Reject overly broad wildcards on multi-label public suffixes / shared hosting roots.
    matches!(
        lower.as_str(),
        "co.uk"
            | "uk"
            | "me.uk"
            | "org.uk"
            | "gov.uk"
            | "ac.uk"
            | "com.ru"
            | "net.ru"
            | "org.ru"
            | "msk.ru"
            | "spb.ru"
            | "com.br"
            | "org.br"
            | "net.br"
            | "com.au"
            | "net.au"
            | "org.au"
            | "co.jp"
            | "or.jp"
            | "ne.jp"
            | "co.kr"
            | "co.in"
            | "com.cn"
            | "net.cn"
            | "org.cn"
            | "com.ua"
            | "org.ua"
            | "in.ua"
            | "kiev.ua"
            | "com.tr"
            | "com.mx"
            | "co.nz"
            | "com.tw"
            | "github.io"
            | "gitlab.io"
            | "pages.dev"
            | "workers.dev"
            | "vercel.app"
            | "netlify.app"
            | "cloudfront.net"
            | "amazonaws.com"
            | "s3.amazonaws.com"
            | "azurewebsites.net"
            | "appspot.com"
            | "firebaseapp.com"
            | "web.app"
            | "onrender.com"
            | "herokuapp.com"
            | "fly.dev"
            | "duckdns.org"
            | "ngrok.io"
            | "ngrok-free.app"
    )
}

fn parse(code: &str) -> Result<Value> {
    ensure!(
        code.len() <= 4 * 1024 * 1024 && !code.contains('\0'),
        "Нужен текстовый скрипт до 4 МБ"
    );
    let mut lines = code.trim_start_matches('\u{feff}').trim_start().lines();
    ensure!(
        lines.next().map(str::trim) == Some("// ==UserScript=="),
        "Нет заголовка UserScript"
    );
    let mut matches = Vec::new();
    let mut excludes = Vec::new();
    let mut globs = Vec::new();
    let mut grants = Vec::new();
    let mut connect = Vec::new();
    let mut style_polyfill = false;
    let mut name = "";
    let mut namespace = "";
    let mut version = "";
    let mut run_at = "document_idle";
    let mut frames = true;
    let mut closed = false;
    for line in lines.by_ref().take(1024) {
        let line = line.trim();
        if line == "// ==/UserScript==" {
            closed = true;
            break;
        }
        if line.is_empty() {
            continue;
        }
        let Some(body) = line.strip_prefix("//") else {
            bail!("Некорректный заголовок скрипта")
        };
        let Some(entry) = body.trim().strip_prefix('@') else {
            continue;
        };
        let (key, value) = entry.split_once(char::is_whitespace).unwrap_or((entry, ""));
        let v = value.trim();
        ensure!(
            v.len() <= 2048
                && !v.chars().any(|c| c.is_control()
                    || matches!(
                        c,
                        '\u{00AD}'
                            | '\u{061C}'
                            | '\u{200B}'..='\u{200F}'
                            | '\u{2028}'..='\u{202E}'
                            | '\u{2060}'
                            | '\u{2066}'..='\u{2069}'
                            | '\u{FEFF}'
                    )),
            "Недопустимые метаданные"
        );
        match key {
            "name" => {
                ensure!(
                    name.is_empty() && !v.is_empty() && v.len() <= 200,
                    "Некорректное имя скрипта"
                );
                name = v;
            }
            "version" => {
                ensure!(version.is_empty() && v.len() <= 80, "Некорректная или повторяющаяся версия");
                version = v;
            }
            "namespace" => {
                ensure!(namespace.is_empty(), "Повторяющийся @namespace");
                namespace = v;
            }
            "match" | "include" => matches.push(normalize_pattern(v)?),
            "exclude-match" => excludes.push(normalize_pattern(v)?),
            "exclude" => {
                ensure!(
                    !v.starts_with('/') && !v.is_empty(),
                    "Регулярные выражения @exclude не поддерживаются"
                );
                globs.push(v);
            }
            "grant" => {
                ensure!(
                    matches!(
                        v,
                        "none"
                            | "GM_info"
                            | "GM.info"
                            | "GM_addStyle"
                            | "GM.addStyle"
                            | "GM_addElement"
                            | "GM.addElement"
                            | "GM_log"
                            | "GM.log"
                            | "GM_getValue" | "GM.getValue" | "GM_getValues" | "GM.getValues"
                            | "GM_setValue" | "GM.setValue" | "GM_setValues" | "GM.setValues"
                            | "GM_deleteValue" | "GM.deleteValue" | "GM_deleteValues" | "GM.deleteValues"
                            | "GM_listValues" | "GM.listValues"
                            | "GM_addValueChangeListener" | "GM.addValueChangeListener"
                            | "GM_removeValueChangeListener" | "GM.removeValueChangeListener"
                            | "GM_registerMenuCommand" | "GM.registerMenuCommand"
                            | "GM_unregisterMenuCommand" | "GM.unregisterMenuCommand"
                            | "GM_setClipboard" | "GM.setClipboard"
                            | "GM_openInTab" | "GM.openInTab"
                            | "GM_xmlhttpRequest" | "GM.xmlHttpRequest" | "GM.xmlhttpRequest"
                            | "GM_notification" | "GM.notification"
                            | "window.focus" | "window.close" | "window.onurlchange"
                    ),
                    "Нет поддержки @grant {}",
                    v
                );
                grants.push(v);
            }
            "run-at" => {
                run_at = match v {
                    "document-start" => "document_start",
                    "document-body" | "document-end" => "document_end",
                    "document-idle" => "document_idle",
                    _ => bail!("Не поддерживается @run-at {}", v),
                }
            }
            "noframes" => frames = false,
            "connect" => {
                if v.eq_ignore_ascii_case("self") {
                    connect.push("self".to_string());
                } else {
                    let (wildcard, host) = match v.strip_prefix("*.") {
                        Some(rest) => (true, rest),
                        None => (false, v),
                    };
                    ensure!(
                        !host.contains('*')
                            && host.len() <= 253
                            && host.contains('.')
                            && !is_disallowed_connect_host(host, wildcard)
                            && host
                                .rsplit('.')
                                .next()
                                .is_some_and(|tld| tld.len() >= 2 && tld.bytes().all(|c| c.is_ascii_alphabetic()))
                            && host.split('.').all(|label| !label.is_empty()
                                && label.len() <= 63
                                && !label.starts_with('-')
                                && !label.ends_with('-')
                                && label.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')),
                        "Недопустимый домен @connect"
                    );
                    connect.push(v.to_ascii_lowercase());
                }
            }
            // This immutable helper only supplies GM_addStyle when absent.
            // Provide the built-in implementation instead of fetching code.
            "require" if v == "https://gist.githubusercontent.com/ilyhalight/6eb5bb4dffc7ca9e3c57d6933e2452f3/raw/7ab38af2228d0bed13912e503bc8a9ee4b11828d/gm-addstyle-polyfill.js" => style_polyfill = true,
            "require" | "resource" | "webRequest" | "unwrap" | "run-in" | "sandbox" => {
                bail!("Пока не поддерживается @{key}")
            }
            "inject-into" if !matches!(v, "auto" | "content") => {
                bail!("Запуск в контексте страницы отключён")
            }
            _ => {}
        }
    }
    ensure!(
        closed && !name.is_empty() && lines.any(|l| !l.trim().is_empty()),
        "Неполный скрипт или заголовок"
    );
    ensure!(
        !matches.is_empty(),
        "Укажите сайты через @match или @include"
    );
    ensure!(
        !grants.contains(&"none") || grants.len() == 1,
        "Конфликт @grant none"
    );
    if style_polyfill {
        ensure!(
            grants.contains(&"GM_addStyle"),
            "Для полифила нужен GM_addStyle"
        );
    }
    if grants.iter().any(|g| {
        matches!(
            *g,
            "GM_xmlhttpRequest" | "GM.xmlHttpRequest" | "GM.xmlhttpRequest"
        )
    }) {
        ensure!(
            !connect.is_empty(),
            "Для сетевых запросов укажите домены @connect"
        );
    }
    Ok(
        json!({"connect":connect,"name":name,"namespace":namespace,"version":version,"matches":matches,"excludeMatches":excludes,"excludeGlobs":globs,"grants":grants,"runAt":run_at,"allFrames":frames}),
    )
}

impl Storage {
    pub fn inspect_script(&self, code: &str) -> Result<Value> {
        let meta = parse(code)?;
        let existing = self
            .conn
            .query_row(
                "SELECT id,source FROM user_scripts WHERE name=?1 AND namespace=?2",
                params![meta["name"].as_str(), meta["namespace"].as_str()],
                |r| Ok(json!({"id":r.get::<_,i64>(0)?,"source":r.get::<_,String>(1)?})),
            )
            .optional()?;
        Ok(json!({"meta":meta,"existing":existing}))
    }

    pub fn install_script(&self, code: &str, source: &str, replace: Option<i64>) -> Result<i64> {
        ensure!(source.len() <= 1024, "Слишком длинный адрес источника");
        let preview = self.inspect_script(code)?;
        let m = &preview["meta"];
        let tx = self.conn.unchecked_transaction()?;
        let existing_id: Option<i64> = tx
            .query_row(
                "SELECT id FROM user_scripts WHERE name=?1 AND namespace=?2",
                params![m["name"].as_str(), m["namespace"].as_str()],
                |r| r.get(0),
            )
            .optional()?;
        ensure!(
            existing_id == replace,
            "Проверьте замену скрипта ещё раз"
        );
        let (n, bytes): (i64, i64) = tx.query_row(
            "SELECT count(*),coalesce(sum(length(cast(code as blob))),0) FROM user_scripts WHERE id != ?1",
            [replace.unwrap_or(0)],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        ensure!(
            n < 64 && bytes + code.len() as i64 <= 16 * 1024 * 1024,
            "Лимит скриптов — 64 файла и 16 МБ"
        );
        let id: i64 = tx.query_row(
            "INSERT INTO user_scripts(name,namespace,meta,source,code) VALUES(?1,?2,?3,?4,?5)
            ON CONFLICT(name,namespace) DO UPDATE SET meta=excluded.meta,source=excluded.source,code=excluded.code,revision=revision+1 RETURNING id",
            params![m["name"].as_str(), m["namespace"].as_str(), m.to_string(), source, code],
            |r| r.get(0),
        )?;
        tx.commit()?;
        Ok(id)
    }

    pub fn change_script(&self, id: i64, enabled: Option<bool>) -> Result<()> {
        let count = match enabled {
            Some(on) => self.conn.execute(
                "UPDATE user_scripts SET enabled=?1 WHERE id=?2",
                params![on, id],
            )?,
            None => self
                .conn
                .execute("DELETE FROM user_scripts WHERE id=?1", [id])?,
        };
        ensure!(count == 1, "Скрипт не найден");
        Ok(())
    }

    pub fn scripts(&self, runtime: bool) -> Result<Vec<Value>> {
        self.scripts_for(runtime, None)
    }

    pub fn scripts_for(&self, runtime: bool, id: Option<i64>) -> Result<Vec<Value>> {
        let mut stmt = self.conn.prepare(if runtime {
            "SELECT id,meta,enabled,source,revision,code FROM user_scripts WHERE enabled=1 AND (?1 IS NULL OR id=?1) ORDER BY id"
        } else {
            "SELECT id,meta,enabled,source,revision FROM user_scripts WHERE (?1 IS NULL OR id=?1) ORDER BY name COLLATE NOCASE"
        })?;
        let mut rows = stmt.query([id])?;
        let mut items = Vec::new();
        while let Some(r) = rows.next()? {
            let mut item: Value = serde_json::from_str(&r.get::<_, String>(1)?)?;
            item["id"] = json!(r.get::<_, i64>(0)?);
            item["enabled"] = json!(r.get::<_, bool>(2)?);
            item["source"] = json!(r.get::<_, String>(3)?);
            item["revision"] = json!(r.get::<_, i64>(4)?);
            if runtime {
                item["code"] = Value::String(r.get(5)?);
            }
            items.push(item);
        }
        Ok(items)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    const CODE: &str = "// ==UserScript==\n// @name Test\n// @namespace q\n// @match https://*.example.org/*\n// @exclude https://example.org/admin*\n// @run-at document-start\n// @grant GM_addStyle\n// ==/UserScript==\nGM_addStyle('p {color:red}')";
    #[test]
    fn userscript_lifecycle() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("db");
        let s = Storage::open(&path)?;
        let p = s.inspect_script(CODE)?;
        assert_eq!(p["meta"]["runAt"], "document_start");
        assert!(p["existing"].is_null());
        assert_eq!(s.scripts(true)?.len(), 0);
        let id = s.install_script(CODE, "https://example.org/test.user.js", None)?;
        assert_eq!(s.inspect_script(CODE)?["existing"]["id"], id);
        assert!(s.install_script(CODE, "untrusted", None).is_err());
        assert!(s.install_script(CODE, "wrong", Some(id + 1)).is_err());
        assert!(s.scripts(false)?[0].get("code").is_none());
        s.change_script(id, Some(false))?;
        drop(s);
        let s = Storage::open(&path)?;
        assert!(s.scripts(true)?.is_empty());
        assert_eq!(s.scripts(false)?[0]["enabled"], false);
        s.change_script(id, Some(true))?;
        assert_eq!(s.scripts(true)?[0]["code"], CODE);
        s.install_script(&CODE.replace("red", "blue"), "file", Some(id))?;
        assert_eq!(s.scripts(true)?.len(), 1);
        s.change_script(id, None)?;
        assert!(s.scripts(false)?.is_empty());
        Ok(())
    }
    #[test]
    fn large_script_with_connect_permissions() -> Result<()> {
        let header = "// @match https://example.org/*\n".repeat(275);
        let code = CODE.replace("@namespace q", &format!(
            "{header}// @grant GM.xmlHttpRequest\n// @connect api.example.org\n// @grant GM.getValues"
        )) + &" ".repeat(1_750_000);
        let meta = parse(&code)?;
        assert_eq!(meta["connect"][0], "api.example.org");
        assert!(parse(&code.replace("api.example.org", "127.0.0.1")).is_err());
        assert!(parse(&code.replace("api.example.org", "https://example.org")).is_err());
        assert!(parse(&code.replace("api.example.org", "a.example.org@evil.com")).is_err());
        Ok(())
    }

    #[test]
    fn userscript_rejects_unsafe_or_unsupported_metadata() {
        for bad in [
            "@grant GM_xmlhttpRequest",
            "@require https://a.org/a.js",
            "@resource x file://a",
            "@match file:///*",
            "@match https://bad@host/*",
            "@include /regexp/",
            "@run-at context-menu",
            "@name Fake",
            "@connect *",
            "@connect *.*.example.org",
            "@connect *.co.uk",
            "@connect *.github.io",
            "@connect app.internal",
            "@connect box.local",
        ] {
            assert!(parse(&CODE.replace("@namespace q", bad)).is_err(), "{bad}");
        }
        assert!(parse(&CODE.replace("@run-at document-start", "@namespace dup")).is_err());
        assert!(parse(&CODE.replace("@run-at document-start", "@version 1\n// @version 2")).is_err());
        assert!(parse(&CODE.replace("Test", "X\u{200b}name")).is_err());
        assert_eq!(
            parse(&CODE.replace("@match https://*.example.org/*", "@match http*://example.org/*"))
                .unwrap()["matches"][0],
            "*://example.org/*"
        );
        assert!(parse(&CODE.replace("@match https://*.example.org/*", "@match https://-bad.org/*")).is_err());
        assert!(parse(&CODE.replace("@match", "@description")).is_err());
        assert!(parse(&CODE.replace("Test", "X\u{202e}name")).is_err());
        assert!(parse(&CODE.replace("==/UserScript==", "")).is_err());
        assert!(parse(&(CODE.to_owned() + &" ".repeat(4 * 1024 * 1024))).is_err());
        let meta = parse(&CODE.replace(
            "@match https://*.example.org/*",
            "@include https://*.example.org/*",
        ))
        .unwrap();
        assert_eq!(meta["matches"][0], "https://*.example.org/*");
    }

    #[test]
    fn userscript_accepts_extended_safe_grants_document_body_and_connect_self() -> Result<()> {
        let code = "// ==UserScript==\n// @name Extended\n// @namespace q\n// @match https://example.org\n// @run-at document-body\n// @grant GM_addElement\n// @grant GM_registerMenuCommand\n// @grant GM_unregisterMenuCommand\n// @grant GM_setClipboard\n// @grant GM_openInTab\n// @grant GM_setValues\n// @grant GM_deleteValues\n// @grant GM_addValueChangeListener\n// @grant GM_removeValueChangeListener\n// @grant GM_xmlhttpRequest\n// @grant window.onurlchange\n// @grant window.close\n// @connect self\n// ==/UserScript==\nconsole.log(1);";
        let meta = parse(code)?;
        assert_eq!(meta["matches"][0], "https://example.org/*");
        assert_eq!(meta["runAt"], "document_end");
        assert_eq!(meta["connect"][0], "self");
        Ok(())
    }
}
