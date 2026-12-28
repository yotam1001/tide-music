//! Fixed native audio processing and bounded output metadata. No executable input.
use serde_json::Value;
use tide_core::AudioDevice;
#[derive(Clone, Debug, PartialEq)]
pub struct AudioOptions {
    pub normalize: bool,
    pub device: String,
    /// Index into [`EQUALIZER_PRESETS`]; 0 is off.
    pub equalizer: u8,
    /// Fade each song in and out (see [`fade_gain`]).
    pub fade: bool,
    /// Output gain in dB, from -90 (silent) to 0, applied after volume.
    /// Crossfades use it so the volume setting itself never moves.
    pub gain_db: f64,
    /// Bit-perfect output: WASAPI exclusive mode and no processing at all
    /// (no equalizer, normalization, fades or gain), so the decoded stream
    /// reaches the device unchanged. The app also holds volume at 100%.
    pub bit_perfect: bool,
}
impl Default for AudioOptions {
    fn default() -> Self {
        Self {
            normalize: false,
            device: "auto".into(),
            equalizer: 0,
            fade: false,
            gain_db: 0.0,
            bit_perfect: false,
        }
    }
}

/// Quietest crossfade gain; mpv treats it as silence.
pub const SILENT_GAIN_DB: f64 = -90.0;

/// Seconds over which a song fades in, and out before it ends.
pub const FADE_IN_SECONDS: f64 = 2.5;
pub const FADE_OUT_SECONDS: f64 = 4.0;

/// The fade filter's level at `position` of a song `duration` long, in steps
/// of 0.05 so the player is sent a change only every few hundred ms. Short or
/// unknown-length songs play at full level.
pub fn fade_gain(position: f64, duration: f64) -> f64 {
    if !position.is_finite()
        || !duration.is_finite()
        || duration < 2.0 * (FADE_IN_SECONDS + FADE_OUT_SECONDS)
    {
        return 1.0;
    }
    let fade_in = position / FADE_IN_SECONDS;
    let fade_out = (duration - position) / FADE_OUT_SECONDS;
    let gain = fade_in.min(fade_out).clamp(0.0, 1.0);
    (gain * 20.0).round() / 20.0
}

/// Fixed equalizer presets as (name, lavfi chain). Boosting presets lower the
/// level first so the raised bands don't clip.
pub const EQUALIZER_PRESETS: [(&str, &str); 6] = [
    ("Off", ""),
    (
        "Bass boost",
        "volume=-5dB,equalizer=f=60:t=o:w=1.4:g=6,equalizer=f=150:t=o:w=1.4:g=3",
    ),
    (
        "Bass reducer",
        "equalizer=f=60:t=o:w=1.4:g=-6,equalizer=f=150:t=o:w=1.4:g=-3",
    ),
    (
        "Treble boost",
        "volume=-4dB,equalizer=f=6000:t=o:w=1.4:g=4,equalizer=f=12000:t=o:w=1.4:g=5",
    ),
    (
        "Vocal",
        "volume=-3dB,equalizer=f=250:t=o:w=1.2:g=-2,equalizer=f=2500:t=o:w=1.2:g=4",
    ),
    (
        "Loudness",
        "volume=-5dB,equalizer=f=60:t=o:w=1.4:g=5,equalizer=f=10000:t=o:w=1.4:g=4",
    ),
];
impl AudioOptions {
    pub(crate) fn fade_active(&self) -> bool {
        self.fade && !self.bit_perfect
    }
    pub fn valid(&self) -> bool {
        (SILENT_GAIN_DB..=0.0).contains(&self.gain_db)
            && usize::from(self.equalizer) < EQUALIZER_PRESETS.len()
            && (self.device == "auto" || valid_device_name(&self.device))
    }
    /// Whether a change from `old` needs the audio filter chain replaced.
    pub(crate) fn filters_differ(&self, old: &Self) -> bool {
        self.normalize != old.normalize
            || self.equalizer != old.equalizer
            || self.fade != old.fade
            || self.bit_perfect != old.bit_perfect
    }
    pub(crate) fn filter(&self) -> String {
        if self.bit_perfect {
            return String::new();
        }
        let mut filters = Vec::new();
        if let Some((_, chain)) = EQUALIZER_PRESETS
            .get(usize::from(self.equalizer))
            .filter(|(_, chain)| !chain.is_empty())
        {
            filters.push(format!("@tide-equalizer:lavfi=[{chain}]"));
        }
        if self.normalize {
            filters.push("@tide-normalize:lavfi=[dynaudnorm=f=150:g=5:p=0.9:m=4]".into());
        }
        // Last, so normalization can't undo the fade.
        if self.fade_active() {
            filters.push("@tide-fade:lavfi=[volume=volume=1]".into());
        }
        filters.join(",")
    }
}
fn valid_device_name(name: &str) -> bool {
    device_prefixes()
        .iter()
        .any(|prefix| name.len() > prefix.len() && name.starts_with(prefix))
        && name.len() <= 512
        && !name.chars().any(char::is_control)
}

pub(crate) fn devices(value: &Value) -> Vec<AudioDevice> {
    let mut devices: Vec<AudioDevice> = value
        .as_array()
        .into_iter()
        .flatten()
        .take(1024)
        .filter_map(|entry| {
            let name = entry.get("name")?.as_str()?;
            if name == "auto" || !valid_device_name(name) {
                return None;
            }
            let description = entry.get("description")?.as_str()?;
            if description.is_empty()
                || description.len() > 512
                || description.chars().any(char::is_control)
            {
                return None;
            }
            Some(AudioDevice {
                name: name.into(),
                description: description.into(),
            })
        })
        .collect();
    // mpv lists one output once per driver; offer only the preferred driver's.
    if let Some(prefix) = device_prefixes().iter().find(|prefix| {
        devices
            .iter()
            .any(|device| device.name.starts_with(*prefix))
    }) {
        devices.retain(|device| device.name.starts_with(prefix));
    }
    devices.truncate(64);
    devices
}
/// Output drivers whose devices can be chosen, in order of preference.
fn device_prefixes() -> &'static [&'static str] {
    if cfg!(target_os = "macos") {
        &["coreaudio/"]
    } else if cfg!(windows) {
        &["wasapi/"]
    } else {
        &["pipewire/", "pulse/", "alsa/"]
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn bounded_device_metadata_rejects_other_backends_and_control_characters() {
        let value = json!([{"name":"wasapi/123", "description":"Headphones"},
            {"name":"auto","description":"Default"}, {"name":"https://host","description":"bad"},
            {"name":"wasapi/abc\n", "description":"bad"}]);
        let value = serde_json::from_str::<Value>(
            &value.to_string().replace("wasapi/", device_prefixes()[0]),
        )
        .unwrap();
        assert_eq!(
            devices(&value),
            vec![AudioDevice {
                name: format!("{}123", device_prefixes()[0]),
                description: "Headphones".into()
            }]
        );
        assert!(devices(
            &json!([{"name":format!("{}1", device_prefixes()[0]),"description":"x".repeat(513)}])
        )
        .is_empty());
        assert!(AudioOptions::default().valid());
        assert!(AudioOptions::default().filter().is_empty());
        assert!(AudioOptions {
            normalize: true,
            ..Default::default()
        }
        .filter()
        .contains("dynaudnorm"));
    }
    #[cfg(target_os = "linux")]
    #[test]
    fn the_sound_servers_outputs_are_offered_once_and_a_saved_alsa_one_still_works() {
        let mut listed: Vec<Value> = (0..100)
            .map(|n| json!({"name": format!("alsa/pcm{n}"), "description": "PCM"}))
            .collect();
        listed.push(json!({"name": "pulse/headset", "description": "Headset"}));
        listed.push(json!({"name": "pipewire/headset", "description": "Headset"}));
        let names = |listed: &[Value]| -> Vec<String> {
            let devices = devices(&Value::from(listed.to_vec()));
            devices.into_iter().map(|device| device.name).collect()
        };
        assert_eq!(names(&listed), ["pipewire/headset"]);
        assert_eq!(names(&listed[..101]), ["pulse/headset"]);
        assert_eq!(names(&listed[..100]).len(), 64);
        assert!(valid_device_name("alsa/hw:0,0"));
        assert!(!valid_device_name("pipewire/"));
    }
    #[test]
    fn bit_perfect_bypasses_every_effect() {
        let options = AudioOptions {
            normalize: true,
            equalizer: 1,
            fade: true,
            bit_perfect: true,
            ..Default::default()
        };
        assert!(options.filter().is_empty());
        assert!(!options.fade_active());
        assert!(options.filters_differ(&AudioOptions {
            bit_perfect: false,
            ..options.clone()
        }));
    }
    #[test]
    fn fades_shape_only_full_length_songs_and_come_last_in_the_chain() {
        assert_eq!(fade_gain(0.0, 200.0), 0.0);
        assert_eq!(fade_gain(1.25, 200.0), 0.5);
        assert_eq!(fade_gain(10.0, 200.0), 1.0);
        assert_eq!(fade_gain(198.0, 200.0), 0.5);
        assert_eq!(fade_gain(200.0, 200.0), 0.0);
        assert_eq!(fade_gain(1.0, 10.0), 1.0, "short clips are not faded");
        assert_eq!(fade_gain(f64::NAN, 200.0), 1.0);
        assert_eq!(fade_gain(0.0, f64::INFINITY), 1.0);
        let options = AudioOptions {
            normalize: true,
            equalizer: 2,
            fade: true,
            ..Default::default()
        };
        assert!(options
            .filter()
            .ends_with("@tide-fade:lavfi=[volume=volume=1]"));
        assert!(options.fade_active());
        assert!(options.filters_differ(&AudioOptions {
            fade: false,
            ..options.clone()
        }));
        assert!(!AudioOptions::default().filter().contains("tide-fade"));
    }
    #[test]
    fn equalizer_presets_chain_before_normalization_and_are_bounded() {
        let both = AudioOptions {
            normalize: true,
            equalizer: 1,
            ..Default::default()
        };
        let filter = both.filter();
        assert!(filter.starts_with("@tide-equalizer:lavfi=[volume=-5dB,equalizer="));
        assert!(filter.ends_with("dynaudnorm=f=150:g=5:p=0.9:m=4]"));
        assert!(both.filters_differ(&AudioOptions {
            normalize: true,
            ..Default::default()
        }));
        for index in 1..EQUALIZER_PRESETS.len() as u8 {
            let options = AudioOptions {
                equalizer: index,
                ..Default::default()
            };
            assert!(options.valid());
            assert!(options.filter().starts_with("@tide-equalizer:lavfi=["));
            assert!(!options.filter().contains("dynaudnorm"));
        }
        assert!(!AudioOptions {
            equalizer: EQUALIZER_PRESETS.len() as u8,
            ..Default::default()
        }
        .valid());
    }
}
