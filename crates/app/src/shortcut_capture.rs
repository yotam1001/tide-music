//! Focused shortcut recording only: no keyboard hook, typing log or background capture.
#[cfg(any(native_shell, test))]
fn encode(
    text: &str,
    control: bool,
    alt: bool,
    shift: bool,
    meta: bool,
) -> Result<Option<String>, &'static str> {
    use slint::platform::Key;
    let Some(key) = text.chars().next().filter(|_| text.chars().count() == 1) else {
        return Ok(None);
    };
    if [
        Key::Control,
        Key::ControlR,
        Key::Alt,
        Key::AltGr,
        Key::Shift,
        Key::ShiftR,
        Key::Meta,
        Key::MetaR,
    ]
    .into_iter()
    .any(|k| char::from(k) == key)
    {
        return Ok(None);
    }
    // Slint reports ⌘ as `control` on macOS and the physical Control key as `meta`.
    let mac = cfg!(target_os = "macos");
    if (meta && !mac) || !(control || alt || meta) {
        return Err(if mac {
            "Hold ⌘, ⌥ or ⌃, then press a letter, number, Space or function key."
        } else {
            "Hold Ctrl or Alt, then press a letter, number, Space or function key."
        });
    }
    let name = if key.is_ascii_alphanumeric() {
        key.to_ascii_uppercase().to_string()
    } else if key == ' ' {
        "Space".into()
    } else if ('\u{f704}'..='\u{f71b}').contains(&key) {
        format!("F{}", key as u32 - 0xf704 + 1)
    } else if let Some(name) = crate::platform::shortcuts::layout_key_name(key) {
        name
    } else {
        return Err(if mac {
            "Choose a letter, number, Space or function key with ⌘, ⌥ or ⌃."
        } else {
            "Choose a letter, number, Space or function key with Ctrl or Alt."
        });
    };
    let mut value = String::new();
    if control {
        value.push_str(if mac { "Cmd+" } else { "Ctrl+" });
    }
    if meta {
        value.push_str("Ctrl+");
    }
    if alt {
        value.push_str(if mac { "Option+" } else { "Alt+" });
    }
    if shift {
        value.push_str("Shift+");
    }
    value.push_str(&name);
    crate::platform::shortcuts::parse_bindings(&[value.clone(), String::new(), String::new()])
        .map_err(|_| "That combination is reserved. Choose another shortcut.")?;
    Ok(Some(value))
}

/// A saved binding in the canonical form Settings draws as keycaps:
/// `Cmd+`, `Ctrl+`, `Alt+`/`Option+`, `Shift+`, then the key. Hand-edited
/// settings may use aliases (`Control`, `Command`, `\u{2318}`) or any case;
/// those keep working for registration and only change how they are shown.
/// Text that is not a modifier chord is returned unchanged.
pub(crate) fn display_shortcut(text: &str) -> String {
    let text = text.trim();
    if text.is_empty() {
        return String::new();
    }
    let mut modifiers = [None; 4];
    let mut key = None;
    for part in text.split('+').map(str::trim) {
        let slot = match part.to_uppercase().as_str() {
            "CMD" | "COMMAND" | "\u{2318}" => Some((0, "Cmd")),
            "CTRL" | "CONTROL" | "\u{2303}" => Some((1, "Ctrl")),
            "ALT" => Some((2, "Alt")),
            "OPTION" | "\u{2325}" => Some((2, "Option")),
            "SHIFT" | "\u{21e7}" => Some((3, "Shift")),
            _ => None,
        };
        match slot {
            Some((index, name)) if key.is_none() && modifiers[index].is_none() => {
                modifiers[index] = Some(name)
            }
            None if key.is_none() && !part.is_empty() => key = Some(part),
            _ => return text.into(),
        }
    }
    let Some(key) = key else {
        return text.into();
    };
    let upper = key.to_ascii_uppercase();
    let key = if upper == "SPACE" {
        "Space".to_string()
    } else if key.chars().count() == 1
        || (upper.starts_with('F') && upper[1..].parse::<u32>().is_ok())
    {
        upper
    } else {
        key.to_string()
    };
    let mut value = String::new();
    for name in modifiers.into_iter().flatten() {
        value.push_str(name);
        value.push('+');
    }
    value.push_str(&key);
    value
}

#[cfg(native_shell)]
mod recording {
    use super::super::{save, AppWindow, State};
    use crate::platform::shortcuts::{parse_bindings, GlobalShortcuts};
    use slint::ComponentHandle;
    use std::{cell::RefCell, rc::Rc};
    type Manager = Rc<RefCell<Option<GlobalShortcuts>>>;
    fn apply(manager: &Manager, values: &[String; 3]) -> Result<(), String> {
        let bindings = parse_bindings(values)?;
        manager
            .borrow_mut()
            .as_mut()
            .ok_or("Global shortcuts are unavailable in this mode.")?
            .apply(bindings)
    }
    /// The saved shortcuts this system can register. One it cannot read (a
    /// hand-edited file, or one copied from another system) must not keep the
    /// others from working or from being changed.
    pub(super) fn usable(values: &[String; 3]) -> [String; 3] {
        std::array::from_fn(|index| {
            let mut alone: [String; 3] = Default::default();
            alone[index].clone_from(&values[index]);
            match parse_bindings(&alone) {
                Ok(_) => values[index].clone(),
                Err(_) => String::new(),
            }
        })
    }
    fn cancel(ui: &AppWindow, state: &Rc<RefCell<State>>, manager: &Manager) {
        if ui.get_shortcut_recording_index() < 0 {
            return;
        }
        ui.set_shortcut_recording_index(-1);
        let old = usable(&state.borrow().settings.shortcuts);
        ui.set_shortcut_status(apply(manager, &old).err().unwrap_or_default().into());
    }
    fn commit(
        ui: &AppWindow,
        state: &Rc<RefCell<State>>,
        manager: &Manager,
        index: usize,
        value: String,
    ) {
        let mut values = usable(&state.borrow().settings.shortcuts);
        values[index] = value;
        // Validation does not disturb the saved values or registrations.
        if let Err(error) = parse_bindings(&values) {
            ui.set_shortcut_status(error.into());
            return;
        }
        match apply(manager, &values) {
            Ok(()) => {
                ui.set_shortcut_recording_index(-1);
                ui.set_shortcut_toggle(super::display_shortcut(&values[0]).into());
                ui.set_shortcut_next(super::display_shortcut(&values[1]).into());
                ui.set_shortcut_previous(super::display_shortcut(&values[2]).into());
                let mut s = state.borrow_mut();
                s.settings.shortcuts = values;
                save(&s.settings);
                ui.set_shortcut_status("Saved".into());
            }
            Err(error) => {
                cancel(ui, state, manager);
                ui.set_shortcut_status(error.into());
            }
        }
    }
    pub(crate) fn wire(ui: &AppWindow, state: Rc<RefCell<State>>, manager: Manager) {
        let (s, m, w) = (state.clone(), manager.clone(), ui.as_weak());
        ui.on_begin_shortcut(move |index| {
            let Some(u) = w.upgrade() else { return };
            if !(0..3).contains(&index) {
                return;
            }
            cancel(&u, &s, &m);
            match apply(&m, &Default::default()) {
                Ok(()) => {
                    u.set_shortcut_recording_index(index);
                    u.set_shortcut_status("Press your shortcut. Esc cancels.".into());
                }
                Err(error) => u.set_shortcut_status(error.into()),
            }
        });
        let (s, m, w) = (state.clone(), manager.clone(), ui.as_weak());
        ui.on_cancel_shortcut(move || {
            if let Some(u) = w.upgrade() {
                cancel(&u, &s, &m)
            }
        });
        let (s, m, w) = (state.clone(), manager.clone(), ui.as_weak());
        ui.on_clear_shortcut(move |index| {
            let Some(u) = w.upgrade() else { return };
            if !(0..3).contains(&index) {
                return;
            }
            cancel(&u, &s, &m);
            commit(&u, &s, &m, index as usize, String::new());
        });
        let w = ui.as_weak();
        ui.on_record_shortcut(move |text, control, alt, shift, meta| {
            let Some(u) = w.upgrade() else { return };
            let index = u.get_shortcut_recording_index();
            if !(0..3).contains(&index) {
                return;
            }
            match super::encode(&text, control, alt, shift, meta) {
                Ok(Some(value)) => commit(&u, &state, &manager, index as usize, value),
                Ok(None) => {}
                Err(error) => u.set_shortcut_status(error.into()),
            }
        });
    }
}
#[cfg(native_shell)]
pub(super) use recording::wire;

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(native_shell)]
    #[test]
    fn an_unreadable_saved_shortcut_does_not_block_the_others() {
        let saved = [
            "Ctrl+Alt+Left".into(),
            "Ctrl+Alt+P".into(),
            "nonsense".into(),
        ];
        let usable = recording::usable(&saved);
        assert_eq!(usable, ["", "Ctrl+Alt+P", ""].map(String::from));
        assert!(crate::platform::shortcuts::parse_bindings(&usable).is_ok());
    }
    #[test]
    fn saved_shortcuts_are_shown_in_canonical_form() {
        assert_eq!(display_shortcut("Ctrl+Alt+P"), "Ctrl+Alt+P");
        assert_eq!(display_shortcut(" control + alt + p "), "Ctrl+Alt+P");
        assert_eq!(
            display_shortcut("shift+ctrl+alt+space"),
            "Ctrl+Alt+Shift+Space"
        );
        assert_eq!(display_shortcut("Command+Option+P"), "Cmd+Option+P");
        assert_eq!(display_shortcut("\u{2318}+\u{2325}+f5"), "Cmd+Option+F5");
        assert_eq!(display_shortcut("Ctrl+Cmd+K"), "Cmd+Ctrl+K");
        assert_eq!(display_shortcut(""), "");
        // Not a chord: shown as written rather than guessed at.
        assert_eq!(display_shortcut("Ctrl+Ctrl+P"), "Ctrl+Ctrl+P");
        assert_eq!(display_shortcut("Ctrl+P+Q"), "Ctrl+P+Q");
        assert_eq!(display_shortcut("Ctrl+"), "Ctrl+");
    }
    #[cfg(not(target_os = "macos"))]
    #[test]
    fn captured_chords_match_supported_global_bindings() {
        assert_eq!(
            encode("p", true, true, false, false).unwrap().as_deref(),
            Some("Ctrl+Alt+P")
        );
        assert_eq!(
            encode(" ", false, true, true, false).unwrap().as_deref(),
            Some("Alt+Shift+Space")
        );
        assert_eq!(
            encode("\u{f704}", true, false, false, false)
                .unwrap()
                .as_deref(),
            Some("Ctrl+F1")
        );
        assert!(encode("\u{f70f}", true, false, false, false).is_err());
        assert!(encode("p", false, false, false, false).is_err());
        assert!(encode("p", true, false, false, true).is_err());
        assert!(encode("\u{0011}", true, false, false, false)
            .unwrap()
            .is_none());
        assert!(encode("password text", true, false, false, false)
            .unwrap()
            .is_none());
    }

    /// Slint reports ⌘ as `control` and the physical Control key as `meta` on macOS.
    #[cfg(target_os = "macos")]
    #[test]
    fn captured_chords_use_mac_modifier_names() {
        assert_eq!(
            encode("p", true, true, false, false).unwrap().as_deref(),
            Some("Cmd+Option+P")
        );
        assert_eq!(
            encode(" ", false, true, true, false).unwrap().as_deref(),
            Some("Option+Shift+Space")
        );
        assert_eq!(
            encode("p", false, false, false, true).unwrap().as_deref(),
            Some("Ctrl+P")
        );
        assert_eq!(
            encode("\u{f70f}", true, false, false, false)
                .unwrap()
                .as_deref(),
            Some("Cmd+F12")
        );
        assert!(encode("p", false, false, true, false).is_err());
        assert!(encode("\u{0011}", true, false, false, false)
            .unwrap()
            .is_none());
    }
}
