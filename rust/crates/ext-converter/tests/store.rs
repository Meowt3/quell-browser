use ext_converter::verify_and_convert_crx;
#[test]
#[ignore = "set QUELL_CWS_CRX to a real Chrome Web Store file named <id>.crx"]
fn verifies_store_and_author_for_requested_id() {
    let path = std::path::PathBuf::from(std::env::var_os("QUELL_CWS_CRX").unwrap());
    let id = path.file_stem().unwrap().to_str().unwrap();
    let dir = tempfile::tempdir().unwrap();
    assert!(verify_and_convert_crx(&path, dir.path(), Some("wrong")).is_err());
    assert_eq!(dir.path().read_dir().unwrap().count(), 0);
    let report = verify_and_convert_crx(&path, dir.path(), Some(id)).unwrap();
    assert!(report.proof_count >= 2);
    assert_eq!(report.chrome_id, id);
}
