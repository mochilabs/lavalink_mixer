/// Contiguous planar multichannel sample ring with absolute sample indexing.
///
/// Keeping each channel contiguous avoids ring wrap-around branches inside SIMD
/// NCC and OLA loops; compaction runs only when at least `COMPACT_THRESHOLD`
/// consumed samples accumulate at the front.
pub struct PlanarRing {
    channels: usize,
    data: Vec<Vec<f32>>,
    head_abs: i64,
}

impl PlanarRing {
    const COMPACT_THRESHOLD: usize = 4096;

    pub fn new(channels: usize, initial_cap: usize) -> Self {
        let data = (0..channels).map(|_| Vec::with_capacity(initial_cap)).collect();
        Self {
            channels,
            data,
            head_abs: 0,
        }
    }

    #[inline]
    pub fn channels(&self) -> usize {
        self.channels
    }

    #[inline]
    pub fn len(&self) -> usize {
        self.data[0].len()
    }

    #[inline]
    pub fn head_abs(&self) -> i64 {
        self.head_abs
    }

    #[inline]
    pub fn total_pushed(&self) -> i64 {
        self.head_abs + self.len() as i64
    }

    /// Pushes `frames` planar samples per channel. If `in_channels < self.channels`,
    /// replicates the last available channel (e.g., mono -> stereo).
    pub fn push_planar(&mut self, flat_in: &[f32], in_channels: usize, in_stride: usize, frames: usize) {
        if frames == 0 {
            return;
        }
        for c in 0..self.channels {
            let src_ch = c.min(in_channels - 1);
            let start = src_ch * in_stride;
            self.data[c].extend_from_slice(&flat_in[start..start + frames]);
        }
    }

    /// Pushes `frames` from explicit per-channel slices (mono-replicated if needed).
    #[cfg(test)]
    pub fn push_slices(&mut self, slices: &[&[f32]], frames: usize) {
        if frames == 0 {
            return;
        }
        for c in 0..self.channels {
            let src_ch = c.min(slices.len() - 1);
            self.data[c].extend_from_slice(&slices[src_ch][..frames]);
        }
    }

    #[inline]
    pub fn slice_at(&self, ch: usize, abs_start: i64, len: usize) -> &[f32] {
        let rel = (abs_start - self.head_abs) as usize;
        &self.data[ch][rel..rel + len]
    }

    #[inline]
    pub fn channel_data(&self, ch: usize) -> &[f32] {
        &self.data[ch]
    }

    /// Drops samples strictly before `keep_from_abs` once enough slack accumulates.
    pub fn discard_before(&mut self, keep_from_abs: i64) {
        if keep_from_abs <= self.head_abs {
            return;
        }
        let drop_n = (keep_from_abs - self.head_abs).min(self.len() as i64) as usize;
        if drop_n >= Self::COMPACT_THRESHOLD {
            for ch in &mut self.data {
                ch.drain(0..drop_n);
            }
            self.head_abs += drop_n as i64;
        }
    }

    pub fn clear(&mut self) {
        for ch in &mut self.data {
            ch.clear();
        }
        self.head_abs = 0;
    }
}
