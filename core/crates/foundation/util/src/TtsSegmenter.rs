#[derive(Debug, Clone, Default)]
/// Splits cleaned TTS text into synthesis-sized segments.
pub struct TtsSegmenter;

impl TtsSegmenter {
    /// Segments text without exceeding the requested maximum character count.
    pub fn segment(text: &str, maxChars: usize) -> Vec<String> {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Vec::new();
        }
        if maxChars == 0 {
            return vec![trimmed.to_string()];
        }
        let mut result = Vec::new();
        let mut current = String::new();
        let mut currentLen = 0usize;
        for ch in trimmed.chars() {
            if currentLen >= maxChars {
                result.push(current.trim().to_string());
                current.clear();
                currentLen = 0;
            }
            current.push(ch);
            currentLen += 1;
        }
        let tail = current.trim();
        if !tail.is_empty() {
            result.push(tail.to_string());
        }
        result
    }

    /// Splits text along natural sentence and clause boundaries for low-latency streaming playback.
    pub fn segmentForStreaming(text: &str, firstMaxChars: usize, maxChars: usize) -> Vec<String> {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Vec::new();
        }
        if maxChars == 0 {
            return vec![trimmed.to_string()];
        }
        let firstLimit = firstMaxChars.clamp(1, maxChars);
        let sentences = split_sentences(trimmed);
        let mut result = Vec::new();
        let mut current = String::new();
        let mut currentLen = 0usize;

        for sentence in sentences {
            let limit = if result.is_empty() { firstLimit } else { maxChars };
            let pieces = split_oversized_sentence(&sentence, limit);
            for piece in pieces {
                let pieceLen = piece.chars().count();
                if pieceLen == 0 {
                    continue;
                }
                let activeLimit = if result.is_empty() { firstLimit } else { maxChars };
                if currentLen > 0 && currentLen + pieceLen + 1 > activeLimit {
                    let flushed = current.trim();
                    if !flushed.is_empty() {
                        result.push(flushed.to_string());
                    }
                    current.clear();
                    currentLen = 0;
                }
                if !current.is_empty() && needs_space_between(&current, &piece) {
                    current.push(' ');
                    currentLen += 1;
                }
                current.push_str(&piece);
                currentLen += pieceLen;
            }
        }
        let tail = current.trim();
        if !tail.is_empty() {
            result.push(tail.to_string());
        }
        result
    }
}

fn split_sentences(text: &str) -> Vec<String> {
    let chars: Vec<char> = text.chars().collect();
    let mut sentences = Vec::new();
    let mut current = String::new();
    let mut i = 0usize;
    while i < chars.len() {
        let ch = chars[i];
        if ch == '\n' || ch == '\r' {
            let piece = current.trim();
            if !piece.is_empty() {
                sentences.push(piece.to_string());
            }
            current.clear();
            i += 1;
            continue;
        }
        current.push(ch);
        let prev = if i > 0 { Some(chars[i - 1]) } else { None };
        let next = chars.get(i + 1).copied();
        let is_decimal_dot = ch == '.'
            && prev.is_some_and(|c| c.is_ascii_digit())
            && next.is_some_and(|c| c.is_ascii_digit());
        let is_terminator = matches!(ch, '。' | '！' | '？' | '；' | '!' | '?')
            || (ch == '.' && !is_decimal_dot && next.map_or(true, |c| c.is_whitespace() || matches!(c, '"' | '\'' | '”' | '’' | ')' | '）')));
        if is_terminator {
            while let Some(&trail) = chars.get(i + 1) {
                if matches!(trail, '。' | '！' | '？' | '!' | '?' | '"' | '\'' | '”' | '’' | ')' | '）') {
                    current.push(trail);
                    i += 1;
                } else {
                    break;
                }
            }
            let piece = current.trim();
            if !piece.is_empty() {
                sentences.push(piece.to_string());
            }
            current.clear();
        }
        i += 1;
    }
    let tail = current.trim();
    if !tail.is_empty() {
        sentences.push(tail.to_string());
    }
    sentences
}

fn split_oversized_sentence(sentence: &str, max_chars: usize) -> Vec<String> {
    if sentence.chars().count() <= max_chars {
        return vec![sentence.to_string()];
    }
    let mut parts = Vec::new();
    let mut current = String::new();
    let mut current_len = 0usize;
    let mut last_soft_break_byte: Option<usize> = None;

    for ch in sentence.chars() {
        current.push(ch);
        current_len += 1;
        if matches!(ch, '，' | '、' | '：' | ',' | ';' | ':' | ' ') {
            last_soft_break_byte = Some(current.len());
        }
        if current_len >= max_chars {
            if let Some(break_at) = last_soft_break_byte.filter(|&pos| pos > 0 && pos < current.len()) {
                let left = current[..break_at].trim().to_string();
                let right = current[break_at..].trim_start().to_string();
                if !left.is_empty() {
                    parts.push(left);
                }
                current_len = right.chars().count();
                current = right;
                last_soft_break_byte = None;
            } else {
                let flushed = current.trim().to_string();
                if !flushed.is_empty() {
                    parts.push(flushed);
                }
                current.clear();
                current_len = 0;
                last_soft_break_byte = None;
            }
        }
    }
    let tail = current.trim();
    if !tail.is_empty() {
        parts.push(tail.to_string());
    }
    parts
}

fn needs_space_between(left: &str, right: &str) -> bool {
    let last = left.chars().last();
    let first = right.chars().next();
    matches!((last, first), (Some(a), Some(b)) if a.is_ascii_alphanumeric() && b.is_ascii_alphanumeric())
}

#[cfg(test)]
mod tests {
    use super::TtsSegmenter;

    #[test]
    fn streaming_segments_keep_first_sentence_short_and_preserve_decimals() {
        let text = "好的，我现在打开 Spotify 播放音乐。当前音量是 3.5 格，马上开始播放你常听的歌单！如果你需要切歌直接告诉我。";
        let segments = TtsSegmenter::segmentForStreaming(text, 30, 80);
        assert!(segments.len() >= 2, "segments={segments:?}");
        assert_eq!(segments[0], "好的，我现在打开 Spotify 播放音乐。");
        assert!(segments.iter().any(|s| s.contains("3.5")));
    }
}
