use std::collections::VecDeque;
use std::f64::consts::PI;

use super::ncc::find_best_splice_pos;
use super::ring::PlanarRing;

#[derive(Debug, Clone, Copy)]
struct OutSegment {
    total_out: usize,
    emitted_out: usize,
    total_src_milli: i64,
}

#[derive(Debug, Clone, Copy)]
struct SpeedPoint {
    in_pos: i64,
    speed: f64,
}

/// Multichannel channel-linked WSOLA time-stretcher with exact per-output-chunk
/// source sample progress (`milli-samples`).
pub struct TimescaleProcessor {
    channels: usize,
    sample_rate: u32,
    speed: f64,
    speed_points: VecDeque<SpeedPoint>,
    ov_len: usize,
    hop_out: usize,
    w_seek: i64,
    hann: Vec<f32>,
    ring: PlanarRing,
    ola_tail: Vec<Vec<f32>>,
    has_prev_frame: bool,
    nominal_src_pos: f64,
    tail_src_pos: i64,
    reported_src_milli: i64,
    out_data: Vec<Vec<f32>>,
    out_head: usize,
    out_segments: VecDeque<OutSegment>,
}

impl TimescaleProcessor {
    const OUT_COMPACT_THRESHOLD: usize = 4096;

    pub fn new(channels: usize, sample_rate: u32) -> Result<Self, ()> {
        if channels == 0 || channels > 16 || sample_rate < 8_000 || sample_rate > 192_000 {
            return Err(());
        }
        let scale = sample_rate as f64 / 48_000.0;
        let mut ov_len = ((512.0 * scale).round() as usize).max(32);
        if ov_len % 2 != 0 {
            ov_len += 1;
        }
        let hop_out = ov_len / 2;
        let w_seek = ((384.0 * scale).round() as i64).max(16);

        let mut hann = Vec::with_capacity(ov_len);
        for i in 0..ov_len {
            let w = 0.5 * (1.0 - (2.0 * PI * i as f64 / ov_len as f64).cos());
            hann.push(w as f32);
        }

        let ola_tail = (0..channels).map(|_| vec![0.0f32; hop_out]).collect();
        let out_data = (0..channels).map(|_| Vec::with_capacity(8192)).collect();

        Ok(Self {
            channels,
            sample_rate,
            speed: 1.0,
            speed_points: VecDeque::with_capacity(64),
            ov_len,
            hop_out,
            w_seek,
            hann,
            ring: PlanarRing::new(channels, 16_384),
            ola_tail,
            has_prev_frame: false,
            nominal_src_pos: 0.0,
            tail_src_pos: 0,
            reported_src_milli: 0,
            out_data,
            out_head: 0,
            out_segments: VecDeque::with_capacity(32),
        })
    }

    #[inline]
    pub fn channels(&self) -> usize {
        self.channels
    }

    #[inline]
    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    #[inline]
    pub fn speed(&self) -> f64 {
        self.speed
    }

    pub fn set_speed(&mut self, speed: f64) -> Result<(), ()> {
        if !speed.is_finite() {
            return Err(());
        }
        let clamped = speed.clamp(0.5, 2.0);
        if (clamped - self.speed).abs() > 1e-9 || self.speed_points.is_empty() {
            let pos = self.ring.total_pushed();
            if let Some(back) = self.speed_points.back_mut() {
                if back.in_pos == pos {
                    back.speed = clamped;
                } else {
                    self.speed_points.push_back(SpeedPoint { in_pos: pos, speed: clamped });
                }
            } else {
                self.speed_points.push_back(SpeedPoint { in_pos: pos, speed: clamped });
            }
        }
        self.speed = clamped;
        Ok(())
    }

    #[inline]
    fn speed_at(&mut self, pos: i64) -> f64 {
        while self.speed_points.len() >= 2 && self.speed_points[1].in_pos <= pos {
            self.speed_points.pop_front();
        }
        if let Some(front) = self.speed_points.front() {
            if front.in_pos <= pos {
                return front.speed;
            }
        }
        self.speed
    }

    pub fn reset(&mut self) {
        self.ring.clear();
        self.speed_points.clear();
        if (self.speed - 1.0).abs() > 1e-9 {
            self.speed_points.push_back(SpeedPoint { in_pos: 0, speed: self.speed });
        }
        for ch in &mut self.ola_tail {
            ch.fill(0.0);
        }
        self.has_prev_frame = false;
        self.nominal_src_pos = 0.0;
        self.tail_src_pos = 0;
        self.reported_src_milli = 0;
        for ch in &mut self.out_data {
            ch.clear();
        }
        self.out_head = 0;
        self.out_segments.clear();
    }

    pub fn push_and_process(
        &mut self,
        flat_in: &[f32],
        in_frames: usize,
        in_stride: usize,
        in_channels: usize,
    ) {
        if in_frames > 0 {
            self.ring.push_planar(flat_in, in_channels, in_stride, in_frames);
        }
        self.synthesize_available(false);
    }

    /// Flushes all remaining real samples from the internal ring without inventing silence padding.
    pub fn flush(&mut self) {
        self.synthesize_available(true);
        let rem = (self.ring.total_pushed() - self.tail_src_pos).max(0) as usize;
        if rem > 0 {
            let tail_abs = self.tail_src_pos;
            if self.has_prev_frame {
                let blend_len = rem.min(self.hop_out);
                for c in 0..self.channels {
                    let src = self.ring.slice_at(c, tail_abs, rem);
                    let tail = &self.ola_tail[c];
                    let out = &mut self.out_data[c];
                    for i in 0..blend_len {
                        out.push(tail[i] + src[i] * self.hann[i]);
                    }
                    if rem > blend_len {
                        out.extend_from_slice(&src[blend_len..rem]);
                    }
                }
                self.has_prev_frame = false;
            } else {
                for c in 0..self.channels {
                    let src = self.ring.slice_at(c, tail_abs, rem);
                    self.out_data[c].extend_from_slice(src);
                }
            }
            let consumed_milli = self.advance_reported_to(self.ring.total_pushed());
            self.out_segments.push_back(OutSegment {
                total_out: rem,
                emitted_out: 0,
                total_src_milli: consumed_milli,
            });
            self.tail_src_pos = self.ring.total_pushed();
            self.nominal_src_pos = self.tail_src_pos as f64;
        }
        self.ring.discard_before(self.tail_src_pos);
    }

    /// Moves the reported source position to `src_pos` and returns the signed milli-sample
    /// delta. A backward splice replays source audio, so its delta can be negative; clamping
    /// it would leave the reported position ahead of the audible one.
    #[inline]
    fn advance_reported_to(&mut self, src_pos: i64) -> i64 {
        let actual_milli = src_pos * 1000;
        let delta = actual_milli - self.reported_src_milli;
        self.reported_src_milli = actual_milli;
        delta
    }

    fn synthesize_available(&mut self, at_eof: bool) {
        let hop = self.hop_out;
        let ov = self.ov_len;

        loop {
            let total_in = self.ring.total_pushed();
            let active_speed = self.speed_at(self.nominal_src_pos.round() as i64);
            let is_unity = (active_speed - 1.0).abs() <= 1e-4;

            if !self.has_prev_frame {
                // First frame needs at least `ov` samples so `ola_tail` can be seeded.
                let needed_end = self.tail_src_pos + ov as i64;
                if total_in < needed_end {
                    break;
                }
                let start_abs = self.tail_src_pos;
                for c in 0..self.channels {
                    let src = self.ring.slice_at(c, start_abs, ov);
                    self.out_data[c].extend_from_slice(&src[..hop]);
                    for i in 0..hop {
                        self.ola_tail[c][i] = src[hop + i] * self.hann[hop + i];
                    }
                }
                self.has_prev_frame = true;
                self.tail_src_pos = start_abs + hop as i64;
                self.reported_src_milli = self.tail_src_pos * 1000;
                // Relative to this segment's start: after `flush()` it is not sample 0.
                self.nominal_src_pos = if is_unity {
                    self.tail_src_pos as f64
                } else {
                    start_abs as f64 + hop as f64 * active_speed
                };
                self.out_segments.push_back(OutSegment {
                    total_out: hop,
                    emitted_out: 0,
                    total_src_milli: hop as i64 * 1000,
                });
                continue;
            }

            let in_a = self.tail_src_pos;
            if is_unity {
                // Unity lock: 1:1 synthesis (`in_b == in_a`), zero search/drift, exact hop*1000.
                let needed_end = in_a + ov as i64;
                if total_in < needed_end {
                    break;
                }
                for c in 0..self.channels {
                    let src = self.ring.slice_at(c, in_a, ov);
                    let tail = &mut self.ola_tail[c];
                    let out = &mut self.out_data[c];
                    for i in 0..hop {
                        out.push(tail[i] + src[i] * self.hann[i]);
                        tail[i] = src[hop + i] * self.hann[hop + i];
                    }
                }
                self.tail_src_pos = in_a + hop as i64;
                self.nominal_src_pos = self.tail_src_pos as f64;
                let consumed_milli = self.advance_reported_to(self.tail_src_pos);
                self.out_segments.push_back(OutSegment {
                    total_out: hop,
                    emitted_out: 0,
                    total_src_milli: consumed_milli,
                });
                let keep_from = (self.tail_src_pos - self.w_seek - 16).max(0);
                self.ring.discard_before(keep_from);
                continue;
            }

            let search_center = self.nominal_src_pos.round() as i64;
            let needed_end = if at_eof {
                (in_a + ov as i64).max(search_center + ov as i64)
            } else {
                (in_a + ov as i64).max(search_center + self.w_seek + ov as i64)
            };
            if total_in < needed_end {
                break;
            }

            // Allow full bass-period backward splices (e.g. 110Hz = 436 samples @ 48kHz)
            // without clamping to `in_a - hop`. Such a hop reports negative source progress.
            let lo_abs = (search_center - self.w_seek)
                .max(self.ring.head_abs())
                .max(0);
            let hi_abs = (search_center + self.w_seek).min(total_in - ov as i64);
            let in_b = find_best_splice_pos(
                &self.ring,
                in_a,
                search_center,
                lo_abs,
                hi_abs,
                ov,
                self.w_seek,
            );

            for c in 0..self.channels {
                let src_b = self.ring.slice_at(c, in_b, ov);
                let tail = &mut self.ola_tail[c];
                let out = &mut self.out_data[c];
                for i in 0..hop {
                    out.push(tail[i] + src_b[i] * self.hann[i]);
                    tail[i] = src_b[hop + i] * self.hann[hop + i];
                }
            }

            let next_tail = in_b + hop as i64;
            let consumed_milli = self.advance_reported_to(next_tail);
            self.tail_src_pos = next_tail;
            self.nominal_src_pos += hop as f64 * active_speed;

            self.out_segments.push_back(OutSegment {
                total_out: hop,
                emitted_out: 0,
                total_src_milli: consumed_milli,
            });

            let keep_from = self
                .tail_src_pos
                .min(self.nominal_src_pos.floor() as i64 - self.w_seek - 16)
                .max(0);
            self.ring.discard_before(keep_from);
        }
    }

    #[inline]
    pub fn available_output_frames(&self) -> usize {
        self.out_data[0].len() - self.out_head
    }

    /// Pops up to `max_frames` planar samples into `flat_out` (stride = `max_frames`)
    /// and returns `(out_frames, source_progress_milli_samples, has_more)`. The progress is
    /// signed: it is negative when the popped frames contain a backward splice.
    pub fn pop_output(&mut self, flat_out: &mut [f32], max_frames: usize) -> (usize, i64, bool) {
        let avail = self.available_output_frames();
        let n = avail.min(max_frames);
        if n == 0 {
            return (0, 0, !self.out_segments.is_empty());
        }

        let start = self.out_head;
        for c in 0..self.channels {
            let dst_off = c * max_frames;
            flat_out[dst_off..dst_off + n].copy_from_slice(&self.out_data[c][start..start + n]);
        }
        self.out_head += n;
        if self.out_head >= Self::OUT_COMPACT_THRESHOLD || self.out_head == self.out_data[0].len() {
            let drop_n = self.out_head;
            for ch in &mut self.out_data {
                ch.drain(0..drop_n);
            }
            self.out_head = 0;
        }

        let mut rem = n;
        let mut src_milli = 0i64;
        while rem > 0 {
            let seg = self
                .out_segments
                .front_mut()
                .expect("out_segments must match buffered output frames");
            let left = seg.total_out - seg.emitted_out;
            let take = rem.min(left);
            let t_out = seg.total_out as i64;
            // `div_euclid` rounds negative progress the same way, so partial pops still telescope.
            let old_m = (seg.emitted_out as i64 * seg.total_src_milli + t_out / 2).div_euclid(t_out);
            seg.emitted_out += take;
            let new_m = (seg.emitted_out as i64 * seg.total_src_milli + t_out / 2).div_euclid(t_out);
            src_milli += new_m - old_m;
            rem -= take;
            if seg.emitted_out >= seg.total_out {
                self.out_segments.pop_front();
            }
        }

        let has_more = self.available_output_frames() > 0;
        (n, src_milli, has_more)
    }
}
