use crate::command::valid_package;
use std::fs;
use std::path::Path;

#[derive(Clone, Debug)]
pub struct Target {
    pub package: String,
    /// Human-readable label for progress lines, Meta.txt and the installer.
    /// Carried as the optional eleventh field; falls back to the folder for a
    /// ten-field line written before it existed.
    pub label: String,
    /// Backup folder component under `Apps/User` or `Apps/System` (second
    /// field). Separate from `label` because two apps can share a label and
    /// the folder may be disambiguated with the package name.
    pub folder: String,
    pub version: String,
    pub version_code: String,
    pub kind: String,
    pub apk_path: String,
    pub app_size: u64,
    pub data_size: u64,
    pub media_size: u64,
    pub components: Option<String>,
}

pub fn read(path: &Path) -> Result<Vec<Target>, String> {
    let input = fs::read_to_string(path)
        .map_err(|_| format!("Targets file not found at {}", path.display()))?;
    let mut targets = Vec::new();
    for raw_line in input.lines().filter(|line| !line.trim().is_empty()) {
        let line = raw_line.trim_end_matches('\r');
        let mut fields = line.split('|');
        let package = fields.next().unwrap_or_default().to_string();
        let folder = fields.next().unwrap_or_default().to_string();
        let version = fields.next().unwrap_or_default().to_string();
        let version_code = fields.next().unwrap_or_default().to_string();
        let kind = fields.next().unwrap_or("User").to_string();
        let apk_path = fields.next().unwrap_or_default().to_string();
        let app_size = fields.next().unwrap_or("0").parse().unwrap_or(0);
        let data_size = fields.next().unwrap_or("0").parse().unwrap_or(0);
        let media_size = fields.next().unwrap_or("0").parse().unwrap_or(0);
        let components = fields.next().filter(|v| !v.is_empty()).map(str::to_string);
        let label = fields
            .next()
            .filter(|v| !v.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| folder.clone());
        if !valid_package(&package) {
            return Err(format!("Invalid package in target list: {package}"));
        }
        if label.is_empty()
            || label.contains('/')
            || label.contains('|')
            || label.chars().any(char::is_control)
        {
            return Err("Invalid label in target list".into());
        }
        if !valid_folder_name(&folder) {
            return Err("Invalid backup folder in target list".into());
        }
        if kind != "User" && kind != "System" {
            return Err("Invalid app type in target list".into());
        }
        if !apk_path.is_empty()
            && (!apk_path.starts_with('/')
                || apk_path.contains('\n')
                || apk_path.contains('\r')
                || apk_path.contains('|'))
        {
            return Err("Invalid APK source path in target list".into());
        }
        targets.push(Target {
            package,
            label,
            folder,
            version,
            version_code,
            kind,
            apk_path,
            app_size,
            data_size,
            media_size,
            components,
        });
    }
    Ok(targets)
}

/// Whether one backup folder component is safe to join under the vault.
///
/// The folder is a single path component AND a pipe-delimited protocol field.
/// Legacy vaults may still hold names Windows refuses (a colon from
/// `Tachiyomi: X`), so those stay restorable until the app's migration renames
/// them; what must never pass is a name that escapes the folder (`.`/`..`), a
/// separator or backslash that changes the path, a field delimiter, a control
/// character that breaks a listing, or an overlong component.
pub fn valid_folder_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 512
        && name != "."
        && name != ".."
        && !name.contains('/')
        && !name.contains('\\')
        && !name.contains('|')
        && !name.chars().any(char::is_control)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn parse(text: &str) -> Result<Vec<Target>, String> {
        let path = std::env::temp_dir().join(format!(
            "droidvault-targets-{}-{}.txt",
            std::process::id(),
            text.len()
        ));
        fs::write(&path, text).unwrap();
        let result = read(&path);
        let _ = fs::remove_file(&path);
        result
    }

    #[test]
    fn parses_eleven_fields_with_separate_display_label_and_folder() {
        let targets = parse(
            "com.example.game|Game (com.example.game)|1.2|120|User|/data/app/game/base.apk|10|20|30|1 2|Game\n",
        )
        .unwrap();
        assert_eq!(targets.len(), 1);
        assert_eq!(targets[0].label, "Game");
        assert_eq!(targets[0].folder, "Game (com.example.game)");
        assert_eq!(targets[0].components.as_deref(), Some("1 2"));
    }

    #[test]
    fn ten_field_line_falls_back_to_label_as_folder() {
        let targets =
            parse("com.example.game|Game|1.2|120|User|/data/app/game/base.apk|10|20|30|1 2\n")
                .unwrap();
        assert_eq!(targets[0].folder, "Game");
    }

    #[test]
    fn legacy_colon_folder_is_still_restorable() {
        assert!(valid_folder_name("Aniyomi - AnimeFLV"));
        assert!(valid_folder_name("Tachiyomi: Mangakakalot"));
        assert!(valid_folder_name("Brave (com.brave.browser)"));
    }

    #[test]
    fn rejects_unsafe_folders() {
        for bad in [
            "",
            ".",
            "..",
            "a/b",
            "a\\b",
            "a|b",
            "a\nb",
            "a\tb",
            "a\u{7f}b",
            &"x".repeat(513),
        ] {
            assert!(!valid_folder_name(bad), "accepted {bad:?}");
        }
        assert!(valid_folder_name(&"x".repeat(512)));
    }

    #[test]
    fn rejects_control_characters_in_display_label() {
        let err = parse("com.example.game|Game|1.2|120|User||10|20|30||Ga\tme\n").unwrap_err();
        assert!(err.contains("label"));
    }
}
