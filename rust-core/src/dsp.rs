//! Native Rust studio audio DSP & WAV masterer for Vsluh.
//!
//! Performs fast f32 PCM mastering over synthesized TTS clause clips:
//! - Automatic leading/trailing TTS silence trimming (tight, musical phrasing)
//! - Per-clause expressive gain & smooth cosine anti-click fades
//! - Studio biquad EQ (rumble high-pass, warm chest low-shelf, vocal clarity, sibilance taming)
//! - Smooth RMS loudness normalization & soft-knee peak limiter
//! - Optional subtle Schroeder studio/stage room ambience decaying naturally into pauses
//! - Returns exact millisecond timestamps per line for lock-screen & in-app scrubbing

use std::collections::BTreeMap;
use std::f32::consts::PI;
use std::fs::File;
use std::io::{Read, Write};

#[derive(Clone, Debug)]
pub struct MasterSegment {
    pub path: String,
    pub trailing_silence_ms: u32,
    pub line_index: i32,
    pub stanza_index: i32,
    pub gain: f32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DspPreset {
    Off = 0,
    Clear = 1,
    WarmPoetic = 2,
    TheatricalStage = 3,
    LyricIntimate = 4,
}

impl DspPreset {
    pub fn from_i32(v: i32) -> Self {
        match v {
            0 => Self::Off,
            1 => Self::Clear,
            2 => Self::WarmPoetic,
            3 => Self::TheatricalStage,
            4 => Self::LyricIntimate,
            _ => Self::WarmPoetic,
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct DspConfig {
    pub preset: DspPreset,
    pub reverb_mix: f32,
    pub trim_silence: bool,
}

#[derive(Clone, Debug)]
pub struct LineTiming {
    pub line_index: i32,
    pub stanza_index: i32,
    pub start_ms: u32,
    pub speech_end_ms: u32,
    pub end_ms: u32,
}

#[derive(Clone, Debug)]
pub struct MasterResult {
    pub duration_ms: u32,
    pub timings: Vec<LineTiming>,
}

struct WavData {
    sample_rate: u32,
    samples_mono: Vec<f32>,
}

/// Reads standard RIFF/WAVE PCM (8-bit or 16-bit, mono or stereo) into normalized mono f32 [-1..1].
fn read_wav_mono(path: &str) -> Result<WavData, String> {
    let mut f = File::open(path).map_err(|e| format!("open {path}: {e}"))?;
    let mut bytes = Vec::new();
    f.read_to_end(&mut bytes).map_err(|e| format!("read {path}: {e}"))?;
    if bytes.len() < 44 || &bytes[0..4] != b"RIFF" || &bytes[8..12] != b"WAVE" {
        return Err("not a RIFF/WAVE file".into());
    }

    let mut audio_format = 0u16;
    let mut channels = 0u16;
    let mut sample_rate = 0u32;
    let mut bits_per_sample = 0u16;
    let mut pcm_slice: Option<&[u8]> = None;

    let mut off = 12usize;
    while off + 8 <= bytes.len() {
        let id = &bytes[off..off + 4];
        let size = u32::from_le_bytes([bytes[off + 4], bytes[off + 5], bytes[off + 6], bytes[off + 7]]) as usize;
        let data_start = off + 8;
        if data_start + size > bytes.len() {
            if id == b"data" && data_start < bytes.len() {
                pcm_slice = Some(&bytes[data_start..]);
            }
            break;
        }
        if id == b"fmt " && size >= 16 {
            audio_format = u16::from_le_bytes([bytes[data_start], bytes[data_start + 1]]);
            channels = u16::from_le_bytes([bytes[data_start + 2], bytes[data_start + 3]]);
            sample_rate = u32::from_le_bytes([
                bytes[data_start + 4],
                bytes[data_start + 5],
                bytes[data_start + 6],
                bytes[data_start + 7],
            ]);
            bits_per_sample = u16::from_le_bytes([bytes[data_start + 14], bytes[data_start + 15]]);
        } else if id == b"data" {
            pcm_slice = Some(&bytes[data_start..data_start + size]);
        }
        off = data_start + size + (size & 1);
    }

    let pcm = pcm_slice.ok_or_else(|| "missing data chunk".to_string())?;
    if audio_format != 1 || channels == 0 || sample_rate == 0 || (bits_per_sample != 8 && bits_per_sample != 16) {
        return Err("unsupported WAV PCM format".into());
    }

    let ch = channels as usize;
    let bps = (bits_per_sample / 8) as usize;
    let frame_size = ch * bps;
    let frame_count = pcm.len() / frame_size;
    let mut mono = Vec::with_capacity(frame_count);

    for i in 0..frame_count {
        let mut sum = 0.0f32;
        for c in 0..ch {
            let p = i * frame_size + c * bps;
            let sample = if bits_per_sample == 16 {
                let s = i16::from_le_bytes([pcm[p], pcm[p + 1]]);
                s as f32 / 32768.0
            } else {
                (pcm[p] as f32 - 128.0) / 128.0
            };
            sum += sample;
        }
        mono.push(sum / ch as f32);
    }

    Ok(WavData {
        sample_rate,
        samples_mono: mono,
    })
}

/// Linear resampler so clips with mismatched sample rates still stitch cleanly if needed.
fn resample_linear(input: &[f32], src_sr: u32, dst_sr: u32) -> Vec<f32> {
    if src_sr == dst_sr || input.is_empty() {
        return input.to_vec();
    }
    let ratio = src_sr as f64 / dst_sr as f64;
    let out_len = ((input.len() as f64) / ratio).round().max(1.0) as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let pos = i as f64 * ratio;
        let idx = pos as usize;
        let frac = (pos - idx as f64) as f32;
        let s0 = input[idx.min(input.len() - 1)];
        let s1 = input[(idx + 1).min(input.len() - 1)];
        out.push(s0 + (s1 - s0) * frac);
    }
    out
}

/// Trims excessive leading/trailing silence added by Android TTS engines while keeping a gentle margin.
fn trim_excess_silence(samples: &[f32], sr: u32) -> &[f32] {
    if samples.len() < (sr as usize / 20) {
        return samples;
    }
    let threshold = 0.0085f32; // ~ -41 dBFS
    let win = (sr as usize / 100).max(16); // 10 ms window
    let margin = (sr as usize * 18) / 1000; // 18 ms natural breath margin

    let mut first_active = 0usize;
    let mut found_start = false;
    let mut i = 0;
    while i + win <= samples.len() {
        let mut peak = 0.0f32;
        for &s in &samples[i..i + win] {
            let a = s.abs();
            if a > peak {
                peak = a;
            }
        }
        if peak >= threshold {
            first_active = i.saturating_sub(margin);
            found_start = true;
            break;
        }
        i += win / 2;
    }
    if !found_start {
        return samples;
    }

    let mut last_active = samples.len();
    let mut j = samples.len();
    while j >= win {
        let start = j - win;
        let mut peak = 0.0f32;
        for &s in &samples[start..j] {
            let a = s.abs();
            if a > peak {
                peak = a;
            }
        }
        if peak >= threshold {
            last_active = (j + margin).min(samples.len());
            break;
        }
        j = j.saturating_sub(win / 2);
    }

    if last_active > first_active + margin {
        &samples[first_active..last_active]
    } else {
        samples
    }
}

fn apply_anti_click_fades(samples: &mut [f32], sr: u32) {
    let fade_in = ((sr as usize * 6) / 1000).min(samples.len() / 2);
    let fade_out = ((sr as usize * 10) / 1000).min(samples.len() / 2);
    for i in 0..fade_in {
        let t = i as f32 / fade_in.max(1) as f32;
        let w = 0.5 - 0.5 * (PI * t).cos();
        samples[i] *= w;
    }
    let n = samples.len();
    for i in 0..fade_out {
        let t = i as f32 / fade_out.max(1) as f32;
        let w = 0.5 - 0.5 * (PI * t).cos();
        samples[n - 1 - i] *= w;
    }
}

/// Standard RBJ Audio EQ Biquad Filter.
struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    x1: f32,
    x2: f32,
    y1: f32,
    y2: f32,
}

impl Biquad {
    fn high_pass(sr: f32, freq: f32, q: f32) -> Self {
        let w0 = 2.0 * PI * (freq / sr).min(0.45);
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / (2.0 * q);
        let a0 = 1.0 + alpha;
        Self {
            b0: ((1.0 + cos_w0) * 0.5) / a0,
            b1: -(1.0 + cos_w0) / a0,
            b2: ((1.0 + cos_w0) * 0.5) / a0,
            a1: (-2.0 * cos_w0) / a0,
            a2: (1.0 - alpha) / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    fn low_shelf(sr: f32, freq: f32, gain_db: f32, slope: f32) -> Self {
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * (freq / sr).min(0.45);
        let cos_w0 = w0.cos();
        let alpha = w0.sin() * 0.5 * ((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0).max(0.01).sqrt();
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
        let a0 = (a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
        Self {
            b0: (a * ((a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha)) / a0,
            b1: (2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0)) / a0,
            b2: (a * ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha)) / a0,
            a1: (-2.0 * ((a - 1.0) + (a + 1.0) * cos_w0)) / a0,
            a2: ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha) / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    fn high_shelf(sr: f32, freq: f32, gain_db: f32, slope: f32) -> Self {
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * (freq / sr).min(0.45);
        let cos_w0 = w0.cos();
        let alpha = w0.sin() * 0.5 * ((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0).max(0.01).sqrt();
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
        let a0 = (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
        Self {
            b0: (a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha)) / a0,
            b1: (-2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0)) / a0,
            b2: (a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha)) / a0,
            a1: (2.0 * ((a - 1.0) - (a + 1.0) * cos_w0)) / a0,
            a2: ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha) / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    fn peaking(sr: f32, freq: f32, q: f32, gain_db: f32) -> Self {
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * (freq / sr).min(0.45);
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / (2.0 * q);
        let a0 = 1.0 + alpha / a;
        Self {
            b0: (1.0 + alpha * a) / a0,
            b1: (-2.0 * cos_w0) / a0,
            b2: (1.0 - alpha * a) / a0,
            a1: (-2.0 * cos_w0) / a0,
            a2: (1.0 - alpha / a) / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    #[inline]
    fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2
            - self.a1 * self.y1
            - self.a2 * self.y2;
        self.x2 = self.x1;
        self.x1 = x;
        self.y2 = self.y1;
        self.y1 = y;
        y
    }
}

/// Warm damped comb filter for subtle studio/stage room ambience.
struct DampedComb {
    buf: Vec<f32>,
    idx: usize,
    feedback: f32,
    damp: f32,
    lp_state: f32,
}

impl DampedComb {
    fn new(delay_samples: usize, feedback: f32, damp: f32) -> Self {
        Self {
            buf: vec![0.0; delay_samples.max(16)],
            idx: 0,
            feedback,
            damp,
            lp_state: 0.0,
        }
    }

    #[inline]
    fn process(&mut self, input: f32) -> f32 {
        let out = self.buf[self.idx];
        self.lp_state = out * (1.0 - self.damp) + self.lp_state * self.damp;
        self.buf[self.idx] = input + self.lp_state * self.feedback;
        self.idx += 1;
        if self.idx >= self.buf.len() {
            self.idx = 0;
        }
        out
    }
}

struct Allpass {
    buf: Vec<f32>,
    idx: usize,
    gain: f32,
}

impl Allpass {
    fn new(delay_samples: usize, gain: f32) -> Self {
        Self {
            buf: vec![0.0; delay_samples.max(8)],
            idx: 0,
            gain,
        }
    }

    #[inline]
    fn process(&mut self, input: f32) -> f32 {
        let delayed = self.buf[self.idx];
        let out = -input + delayed;
        self.buf[self.idx] = input + delayed * self.gain;
        self.idx += 1;
        if self.idx >= self.buf.len() {
            self.idx = 0;
        }
        out
    }
}

fn apply_studio_mastering(samples: &mut [f32], sr: u32, config: DspConfig) {
    if samples.is_empty() || config.preset == DspPreset::Off {
        return;
    }

    let srf = sr as f32;
    let (warm_db, presence_db, deharsh_db) = match config.preset {
        DspPreset::Off => (0.0, 0.0, 0.0),
        DspPreset::Clear => (1.0, 2.0, -1.2),
        DspPreset::WarmPoetic => (2.4, 1.5, -2.0),
        DspPreset::TheatricalStage => (3.0, 2.2, -1.8),
        DspPreset::LyricIntimate => (2.8, 0.8, -2.6),
    };

    // 1. Studio Voice EQ Cascade
    let mut hp = Biquad::high_pass(srf, 85.0, 0.707);
    let mut low = Biquad::low_shelf(srf, 195.0, warm_db, 0.9);
    let mut mid = Biquad::peaking(srf, 2600.0, 1.1, presence_db);
    let mut hi = Biquad::high_shelf(srf, 6600.0, deharsh_db, 0.9);

    for s in samples.iter_mut() {
        let mut x = hp.process(*s);
        x = low.process(x);
        x = mid.process(x);
        x = hi.process(x);
        *s = x;
    }

    // 2. Active-speech RMS loudness normalization (ignores silence pauses!)
    let mut energy_sum = 0.0f64;
    let mut active_count = 0usize;
    for &s in samples.iter() {
        let a = s.abs();
        if a > 0.015 {
            energy_sum += (s as f64) * (s as f64);
            active_count += 1;
        }
    }
    if active_count > 64 {
        let rms = (energy_sum / active_count as f64).sqrt() as f32;
        if rms > 0.005 {
            let target_rms = 0.19f32; // Warm, rich -14.4 dBFS speech level
            let norm_gain = (target_rms / rms).clamp(0.55, 2.4);
            for s in samples.iter_mut() {
                *s *= norm_gain;
            }
        }
    }

    // 3. Gentle voice compressor (evens out TTS dynamics cleanly)
    let mut env = 0.0f32;
    let attack = (-1.0 / (srf * 0.008)).exp();
    let release = (-1.0 / (srf * 0.090)).exp();
    let threshold = 0.36f32;
    let ratio = 2.6f32;
    for s in samples.iter_mut() {
        let level = s.abs();
        let coeff = if level > env { attack } else { release };
        env = coeff * env + (1.0 - coeff) * level;
        if env > threshold {
            let over = env / threshold;
            let comp_gain = over.powf(1.0 / ratio - 1.0);
            *s *= comp_gain;
        }
    }

    // 4. Optional subtle warm studio/stage ambience (Schroeder room decaying smoothly into pauses!)
    let mix = config.reverb_mix.clamp(0.0, 0.24);
    if mix > 0.005 {
        let scale = srf / 24000.0;
        let fb = match config.preset {
            DspPreset::TheatricalStage => 0.68,
            DspPreset::LyricIntimate => 0.62,
            _ => 0.56,
        };
        let mut c1 = DampedComb::new((727.0 * scale) as usize, fb, 0.52);
        let mut c2 = DampedComb::new((853.0 * scale) as usize, fb - 0.02, 0.55);
        let mut c3 = DampedComb::new((991.0 * scale) as usize, fb - 0.04, 0.58);
        let mut c4 = DampedComb::new((1151.0 * scale) as usize, fb - 0.05, 0.60);
        let mut ap1 = Allpass::new((211.0 * scale) as usize, 0.5);
        let mut ap2 = Allpass::new((79.0 * scale) as usize, 0.45);
        let dry = 1.0 - mix * 0.35;

        for s in samples.iter_mut() {
            let x = *s;
            let wet_raw = (c1.process(x) + c2.process(x) + c3.process(x) + c4.process(x)) * 0.25;
            let wet = ap2.process(ap1.process(wet_raw));
            *s = x * dry + wet * mix;
        }
    }

    // 5. Soft-knee brickwall limiter (prevents any harsh digital clipping)
    for s in samples.iter_mut() {
        let x = *s;
        if x.abs() > 0.85 {
            *s = x.signum() * (0.85 + 0.12 * ((x.abs() - 0.85) / 0.15).tanh());
        }
    }
}

fn write_wav_mono_16bit(path: &str, sample_rate: u32, samples: &[f32]) -> Result<(), String> {
    let mut f = File::create(path).map_err(|e| format!("create {path}: {e}"))?;
    let data_bytes = (samples.len() * 2) as u32;
    let mut header = [0u8; 44];
    header[0..4].copy_from_slice(b"RIFF");
    header[4..8].copy_from_slice(&(36 + data_bytes).to_le_bytes());
    header[8..12].copy_from_slice(b"WAVE");
    header[12..16].copy_from_slice(b"fmt ");
    header[16..20].copy_from_slice(&16u32.to_le_bytes());
    header[20..22].copy_from_slice(&1u16.to_le_bytes()); // PCM
    header[22..24].copy_from_slice(&1u16.to_le_bytes()); // mono
    header[24..28].copy_from_slice(&sample_rate.to_le_bytes());
    header[28..32].copy_from_slice(&(sample_rate * 2).to_le_bytes());
    header[32..34].copy_from_slice(&2u16.to_le_bytes());
    header[34..36].copy_from_slice(&16u16.to_le_bytes());
    header[36..40].copy_from_slice(b"data");
    header[40..44].copy_from_slice(&data_bytes.to_le_bytes());
    f.write_all(&header).map_err(|e| format!("write header: {e}"))?;

    let mut pcm_bytes = Vec::with_capacity(samples.len() * 2);
    for &s in samples {
        let clamped = s.clamp(-0.999, 0.999);
        let v = (clamped * 32767.0).round() as i16;
        pcm_bytes.extend_from_slice(&v.to_le_bytes());
    }
    f.write_all(&pcm_bytes).map_err(|e| format!("write pcm: {e}"))?;
    Ok(())
}

pub fn stitch_and_master_wav(
    segments: &[MasterSegment],
    output_path: &str,
    config: DspConfig,
) -> Result<MasterResult, String> {
    if segments.is_empty() {
        return Err("no segments".into());
    }

    let mut target_sr = 0u32;
    let mut combined: Vec<f32> = Vec::new();

    let mut line_start: BTreeMap<i32, u32> = BTreeMap::new();
    let mut line_stanza: BTreeMap<i32, i32> = BTreeMap::new();
    let mut line_speech_end: BTreeMap<i32, u32> = BTreeMap::new();
    let mut line_end: BTreeMap<i32, u32> = BTreeMap::new();

    for (idx, seg) in segments.iter().enumerate() {
        let wav = read_wav_mono(&seg.path)?;
        if target_sr == 0 {
            target_sr = wav.sample_rate;
        }
        let mut clip = if wav.sample_rate != target_sr {
            resample_linear(&wav.samples_mono, wav.sample_rate, target_sr)
        } else {
            wav.samples_mono
        };

        if config.trim_silence {
            clip = trim_excess_silence(&clip, target_sr).to_vec();
        }
        if (seg.gain - 1.0).abs() > 0.005 {
            let g = seg.gain.clamp(0.45, 1.45);
            for s in clip.iter_mut() {
                *s *= g;
            }
        }
        apply_anti_click_fades(&mut clip, target_sr);

        let start_ms = ((combined.len() as u64 * 1000) / target_sr as u64) as u32;
        line_start.entry(seg.line_index).or_insert(start_ms);
        line_stanza.entry(seg.line_index).or_insert(seg.stanza_index);

        combined.extend_from_slice(&clip);
        let speech_end_ms = ((combined.len() as u64 * 1000) / target_sr as u64) as u32;
        line_speech_end.insert(seg.line_index, speech_end_ms);

        let silence_ms = if idx + 1 < segments.len() {
            seg.trailing_silence_ms
        } else if config.reverb_mix > 0.005 {
            280 // Natural room tail decay at the very end of the poem
        } else {
            80
        };
        if silence_ms > 0 {
            let silence_samples = ((target_sr as u64 * silence_ms as u64) / 1000) as usize;
            combined.resize(combined.len() + silence_samples, 0.0);
        }

        let end_ms = ((combined.len() as u64 * 1000) / target_sr as u64) as u32;
        line_end.insert(seg.line_index, end_ms);
    }

    if target_sr == 0 || combined.is_empty() {
        return Err("empty audio".into());
    }

    apply_studio_mastering(&mut combined, target_sr, config);
    write_wav_mono_16bit(output_path, target_sr, &combined)?;

    let duration_ms = ((combined.len() as u64 * 1000) / target_sr as u64).max(1) as u32;
    let timings = line_start
        .into_iter()
        .map(|(line_index, start_ms)| LineTiming {
            line_index,
            stanza_index: *line_stanza.get(&line_index).unwrap_or(&0),
            start_ms,
            speech_end_ms: *line_speech_end.get(&line_index).unwrap_or(&duration_ms),
            end_ms: *line_end.get(&line_index).unwrap_or(&duration_ms),
        })
        .collect();

    Ok(MasterResult {
        duration_ms,
        timings,
    })
}

/// Parses lightweight line-delimited segment descriptors passed from Kotlin:
/// Each line: `<path>\t<trailing_silence_ms>\t<line_index>\t<stanza_index>\t<gain>`
pub fn parse_segments_spec(spec: &str) -> Vec<MasterSegment> {
    let mut out = Vec::new();
    for line in spec.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let parts: Vec<&str> = trimmed.split('\t').collect();
        if parts.len() >= 5 {
            out.push(MasterSegment {
                path: parts[0].to_string(),
                trailing_silence_ms: parts[1].parse().unwrap_or(0),
                line_index: parts[2].parse().unwrap_or(0),
                stanza_index: parts[3].parse().unwrap_or(0),
                gain: parts[4].parse().unwrap_or(1.0),
            });
        }
    }
    out
}

pub fn format_master_result_json(res: &MasterResult) -> String {
    let mut s = String::with_capacity(64 + res.timings.len() * 48);
    s.push_str("{\"durationMs\":");
    s.push_str(&res.duration_ms.to_string());
    s.push_str(",\"timings\":[");
    for (i, t) in res.timings.iter().enumerate() {
        if i > 0 {
            s.push(',');
        }
        s.push_str(&format!(
            "{{\"l\":{},\"s\":{},\"a\":{},\"p\":{},\"e\":{}}}",
            t.line_index, t.stanza_index, t.start_ms, t.speech_end_ms, t.end_ms
        ));
    }
    s.push_str("]}");
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_dsp_pipeline_and_wav_roundtrip() {
        let sr = 22050u32;
        let n = sr as usize / 2;
        let mut tone = vec![0.0f32; n];
        for i in 0..n {
            // Pad silence at start and end to test trimmer
            if i > sr as usize / 10 && i < n - sr as usize / 10 {
                tone[i] = 0.25 * (2.0 * PI * 220.0 * i as f32 / sr as f32).sin();
            }
        }
        let in_path = "/tmp/vsluh_test_in.wav";
        let out_path = "/tmp/vsluh_test_out.wav";
        write_wav_mono_16bit(in_path, sr, &tone).unwrap();

        let segs = vec![MasterSegment {
            path: in_path.into(),
            trailing_silence_ms: 250,
            line_index: 0,
            stanza_index: 0,
            gain: 1.0,
        }];
        let res = stitch_and_master_wav(
            &segs,
            out_path,
            DspConfig {
                preset: DspPreset::WarmPoetic,
                reverb_mix: 0.08,
                trim_silence: true,
            },
        )
        .unwrap();
        assert!(res.duration_ms > 200);
        assert_eq!(res.timings.len(), 1);
        let _ = std::fs::remove_file(in_path);
        let _ = std::fs::remove_file(out_path);
    }
}
