//! Zero-allocation binary reader for VSLD v1 (900,000+ Russian inflected wordforms with stress & ё info).
//! Lookup complexity: O(log(N / 64)) binary search on block index + <=64 prefix-coded entries (~2–3 µs).

const MAGIC: &[u8; 4] = b"VSLD";
pub const COMBINING_ACUTE: char = '\u{0301}';

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StressOutputMode {
    /// Only restore 'ё' (leave other vowels unmarked — safe when engine ignores U+0301)
    YoOnly = 0,
    /// Unicode combining acute accent U+0301 after stressed vowel (RHVoice 1.2.3+, SherpaTTS, UI display)
    UnicodeAcute = 1,
    /// '+' before stressed vowel (RHVoice with stress_marker=+)
    PlusBefore = 2,
    /// Phonetic vowel doubling (e.g. морооз) — forces stress even on engines ignoring U+0301
    PhoneticBoost = 3,
}

impl StressOutputMode {
    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => Self::UnicodeAcute,
            2 => Self::PlusBefore,
            3 => Self::PhoneticBoost,
            _ => Self::YoOnly,
        }
    }
}

pub struct StressDictionary {
    data: Vec<u8>,
    block_size: usize,
    entry_count: u32,
    block_count: usize,
}

impl StressDictionary {
    pub fn from_bytes(data: Vec<u8>) -> Option<Self> {
        if data.len() < 16 || &data[0..4] != MAGIC {
            return None;
        }
        let version = u16::from_le_bytes([data[4], data[5]]);
        if version != 1 {
            return None;
        }
        let block_size = u16::from_le_bytes([data[6], data[7]]) as usize;
        let entry_count = u32::from_le_bytes([data[8], data[9], data[10], data[11]]);
        let block_count = u32::from_le_bytes([data[12], data[13], data[14], data[15]]) as usize;
        if block_size == 0 || block_count == 0 || data.len() < 16 + block_count * 4 {
            return None;
        }
        Some(Self {
            data,
            block_size,
            entry_count,
            block_count,
        })
    }

    pub fn entry_count(&self) -> u32 {
        self.entry_count
    }

    #[inline]
    fn block_offset(&self, block_idx: usize) -> usize {
        let pos = 16 + block_idx * 4;
        u32::from_le_bytes([
            self.data[pos],
            self.data[pos + 1],
            self.data[pos + 2],
            self.data[pos + 3],
        ]) as usize
    }

    #[inline]
    fn block_first_key(&self, block_idx: usize) -> Option<&[u8]> {
        let off = self.block_offset(block_idx);
        if off + 2 > self.data.len() {
            return None;
        }
        let klen = self.data[off] as usize;
        let start = off + 2;
        if start + klen > self.data.len() {
            return None;
        }
        Some(&self.data[start..start + klen])
    }

    /// Looks up a Russian word (case-insensitive, strips combining acute, normalizes ё->е).
    /// Returns `Some((vowel_index_1based, is_yo))`.
    pub fn lookup(&self, word: &str) -> Option<(u8, bool)> {
        let mut key_buf = [0u8; 64];
        let key_len = encode_key(word, &mut key_buf)?;
        let target = &key_buf[..key_len];

        // Binary search the last block whose first key <= target
        let mut lo = 0usize;
        let mut hi = self.block_count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let first_key = self.block_first_key(mid)?;
            if first_key <= target {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        if lo == 0 {
            return None;
        }
        let block_idx = lo - 1;
        let block_start = self.block_offset(block_idx);
        let block_end = if block_idx + 1 < self.block_count {
            self.block_offset(block_idx + 1)
        } else {
            self.data.len()
        };

        if block_start + 2 > block_end || block_end > self.data.len() {
            return None;
        }

        // Entry 0 (full key)
        let mut cur_buf = [0u8; 64];
        let k0_len = self.data[block_start] as usize;
        let v0 = self.data[block_start + 1];
        let mut pos = block_start + 2;
        if k0_len > 64 || pos + k0_len > block_end {
            return None;
        }
        cur_buf[..k0_len].copy_from_slice(&self.data[pos..pos + k0_len]);
        pos += k0_len;
        let mut cur_len = k0_len;

        if &cur_buf[..cur_len] == target {
            return Some((v0 & 0x3F, (v0 & 0x80) != 0));
        }

        // Scan remaining prefix-coded entries inside this block
        for _ in 1..self.block_size {
            if pos + 3 > block_end {
                break;
            }
            let plen = self.data[pos] as usize;
            let slen = self.data[pos + 1] as usize;
            let val = self.data[pos + 2];
            pos += 3;
            if plen > cur_len || plen + slen > 64 || pos + slen > block_end {
                break;
            }
            cur_buf[plen..plen + slen].copy_from_slice(&self.data[pos..pos + slen]);
            pos += slen;
            cur_len = plen + slen;

            match cur_buf[..cur_len].cmp(target) {
                std::cmp::Ordering::Equal => return Some((val & 0x3F, (val & 0x80) != 0)),
                std::cmp::Ordering::Greater => return None,
                std::cmp::Ordering::Less => {}
            }
        }
        None
    }

    /// Annotates a single Russian word with stress and/or ё restoration, preserving original case.
    pub fn annotate_word(&self, word: &str, mode: StressOutputMode, apply_yo: bool) -> String {
        // Respect explicit user stress marks or explicit ё already present
        if word.contains(COMBINING_ACUTE) {
            return word.to_string();
        }
        if word.chars().any(|c| c == 'ё' || c == 'Ё') {
            return word.to_string();
        }

        let Some((vowel_idx, is_yo)) = self.lookup(word) else {
            return word.to_string();
        };

        let mut out = String::with_capacity(word.len() + 4);
        let mut v_count = 0u8;
        for ch in word.chars() {
            if is_russian_vowel(ch) {
                v_count += 1;
                if v_count == vowel_idx {
                    if is_yo && apply_yo && (ch == 'е' || ch == 'Е') {
                        out.push(if ch == 'Е' { 'Ё' } else { 'ё' });
                    } else {
                        match mode {
                            StressOutputMode::YoOnly => out.push(ch),
                            StressOutputMode::UnicodeAcute => {
                                out.push(ch);
                                out.push(COMBINING_ACUTE);
                            }
                            StressOutputMode::PlusBefore => {
                                out.push('+');
                                out.push(ch);
                            }
                            StressOutputMode::PhoneticBoost => {
                                out.push(ch);
                                if ch != 'ё' && ch != 'Ё' {
                                    for lc in ch.to_lowercase() {
                                        out.push(lc);
                                    }
                                }
                            }
                        }
                    }
                    continue;
                }
            }
            out.push(ch);
        }
        out
    }

    /// Annotates every Cyrillic word in an arbitrary text while preserving all punctuation and spacing.
    pub fn annotate_text(&self, text: &str, mode: StressOutputMode, apply_yo: bool) -> String {
        let mut out = String::with_capacity(text.len() + text.len() / 8);
        let mut token_start: Option<usize> = None;

        for (idx, ch) in text.char_indices() {
            let is_tok = is_cyrillic_or_stress_token(ch);
            if is_tok {
                if token_start.is_none() {
                    token_start = Some(idx);
                }
            } else {
                if let Some(start) = token_start.take() {
                    let tok = &text[start..idx];
                    out.push_str(&self.annotate_word(tok, mode, apply_yo));
                }
                out.push(ch);
            }
        }
        if let Some(start) = token_start {
            let tok = &text[start..];
            out.push_str(&self.annotate_word(tok, mode, apply_yo));
        }
        out
    }
}

#[inline]
fn is_cyrillic_or_stress_token(c: char) -> bool {
    matches!(c, 'а'..='я' | 'А'..='Я' | 'ё' | 'Ё' | '-' | '\u{0301}')
}

#[inline]
pub fn is_russian_vowel(c: char) -> bool {
    matches!(
        c,
        'а' | 'е' | 'ё' | 'и' | 'о' | 'у' | 'ы' | 'э' | 'ю' | 'я'
            | 'А' | 'Е' | 'Ё' | 'И' | 'О' | 'У' | 'Ы' | 'Э' | 'Ю' | 'Я'
    )
}

#[inline]
fn char_to_code(c: char) -> Option<u8> {
    let lc = match c {
        'А'..='Я' => char::from_u32(c as u32 + 32)?,
        'Ё' | 'ё' => 'е',
        _ => c,
    };
    match lc {
        'а'..='я' => Some((lc as u32 - 'а' as u32 + 1) as u8),
        '-' => Some(33),
        _ => None,
    }
}

fn encode_key(word: &str, buf: &mut [u8; 64]) -> Option<usize> {
    let mut len = 0usize;
    for ch in word.chars() {
        if ch == COMBINING_ACUTE {
            continue;
        }
        if len >= buf.len() {
            return None;
        }
        buf[len] = char_to_code(ch)?;
        len += 1;
    }
    if len == 0 {
        None
    } else {
        Some(len)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_real_asset_dictionary_if_present() {
        let path = "../app/src/main/assets/vsluh_stress.bin";
        let Ok(bytes) = std::fs::read(path) else {
            return;
        };
        let dict = StressDictionary::from_bytes(bytes).expect("valid VSLD dict");
        assert!(dict.entry_count() > 800_000);

        assert_eq!(dict.lookup("вечор"), Some((2, false)));
        assert_eq!(dict.lookup("лукоморья"), Some((3, false)));
        assert_eq!(dict.lookup("береза"), Some((2, true)));
        assert_eq!(dict.lookup("еще"), Some((2, true)));
        assert_eq!(dict.lookup("принакрылась"), Some((3, false)));

        let annotated = dict.annotate_text(
            "Белая береза, еще вечор у лукоморья!",
            StressOutputMode::UnicodeAcute,
            true,
        );
        assert!(annotated.contains("берёза"));
        assert!(annotated.contains("ещё"));
        assert!(annotated.contains("вечо\u{0301}р"));
        assert!(annotated.contains("лукомо\u{0301}рья"));
    }
}
