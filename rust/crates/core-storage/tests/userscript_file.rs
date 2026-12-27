use core_storage::Storage;

#[test]
#[ignore = "set QUELL_USER_JS to an external .user.js file"]
fn import_and_restore_user_script() -> anyhow::Result<()> {
    let source = std::fs::read_to_string(std::env::var("QUELL_USER_JS")?)?;
    let db = Storage::open_in_memory()?;
    let preview = db.inspect_script(&source)?;
    assert!(!preview["meta"]["matches"].as_array().unwrap().is_empty());
    let id = db.install_script(&source, "file", None)?;
    assert_eq!(db.scripts(true)?[0]["code"], source);
    db.change_script(id, Some(false))?;
    assert!(db.scripts(true)?.is_empty());
    db.change_script(id, None)?;
    assert!(db.scripts(false)?.is_empty());
    Ok(())
}
