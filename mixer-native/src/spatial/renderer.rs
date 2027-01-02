use std::f64::consts::PI;

pub const MAX_BLOCK: usize = 1024;
const FS: i32 = 48_000;
const FS_F64: f64 = 48_000.0;
const RING: usize = 4096;
const RING_MASK: usize = RING - 1;
const DENORMAL: f32 = 1e-20;
const BIQUAD_DENORMAL: f32 = 1e-15;

const ROOM_L: usize = 0;
const ROOM_R: usize = 1;
const SURROUND_L: usize = 2;
const SURROUND_R: usize = 3;
const TOP_L: usize = 4;
const TOP_R: usize = 5;
const FEEDS: usize = 6;

const ROOM_RT60_SEC: f32 = 0.4;
const REVERB_SEND: f32 = 0.5;

#[derive(Clone, Copy)]
pub struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: f32,
    z2: f32,
}

impl Biquad {
    fn butterworth_q() -> f64 {
        1.0 / 2.0_f64.sqrt()
    }

    pub fn new() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            z1: 0.0,
            z2: 0.0,
        }
    }

    pub fn reset(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }

    pub fn set_low_pass(&mut self, sample_rate: i32, cutoff_hz: f32, q: f64) {
        let omega = 2.0 * PI * (cutoff_hz as f64) / (sample_rate as f64);
        let cos_w = omega.cos();
        let sin_w = omega.sin();
        let alpha = sin_w / (2.0 * q);
        let a0 = 1.0 + alpha;
        self.b0 = (((1.0 - cos_w) / 2.0) / a0) as f32;
        self.b1 = ((1.0 - cos_w) / a0) as f32;
        self.b2 = (((1.0 - cos_w) / 2.0) / a0) as f32;
        self.a1 = ((-2.0 * cos_w) / a0) as f32;
        self.a2 = ((1.0 - alpha) / a0) as f32;
    }

    pub fn set_high_pass(&mut self, sample_rate: i32, cutoff_hz: f32, q: f64) {
        let omega = 2.0 * PI * (cutoff_hz as f64) / (sample_rate as f64);
        let cos_w = omega.cos();
        let sin_w = omega.sin();
        let alpha = sin_w / (2.0 * q);
        let a0 = 1.0 + alpha;
        self.b0 = (((1.0 + cos_w) / 2.0) / a0) as f32;
        self.b1 = ((-(1.0 + cos_w)) / a0) as f32;
        self.b2 = (((1.0 + cos_w) / 2.0) / a0) as f32;
        self.a1 = ((-2.0 * cos_w) / a0) as f32;
        self.a2 = ((1.0 - alpha) / a0) as f32;
    }

    pub fn set_band_pass(&mut self, sample_rate: i32, center_hz: f32, q: f64) {
        let omega = 2.0 * PI * (center_hz as f64) / (sample_rate as f64);
        let cos_w = omega.cos();
        let alpha = omega.sin() / (2.0 * q);
        let a0 = 1.0 + alpha;
        self.b0 = (alpha / a0) as f32;
        self.b1 = 0.0;
        self.b2 = (-alpha / a0) as f32;
        self.a1 = ((-2.0 * cos_w) / a0) as f32;
        self.a2 = ((1.0 - alpha) / a0) as f32;
    }

    pub fn process(&mut self, input: &[f32], output: &mut [f32], n: usize) {
        let mut z1 = self.z1;
        let mut z2 = self.z2;
        let b0 = self.b0;
        let b1 = self.b1;
        let b2 = self.b2;
        let a1 = self.a1;
        let a2 = self.a2;

        for i in 0..n {
            let x = input[i];
            let y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            output[i] = y;
        }

        if z1 != 0.0 && z1.abs() < BIQUAD_DENORMAL {
            z1 = 0.0;
        }
        if z2 != 0.0 && z2.abs() < BIQUAD_DENORMAL {
            z2 = 0.0;
        }
        self.z1 = z1;
        self.z2 = z2;
    }

    pub fn process_in_place(&mut self, buf: &mut [f32], n: usize) {
        let mut z1 = self.z1;
        let mut z2 = self.z2;
        let b0 = self.b0;
        let b1 = self.b1;
        let b2 = self.b2;
        let a1 = self.a1;
        let a2 = self.a2;

        for x_ref in buf[..n].iter_mut() {
            let x = *x_ref;
            let y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            *x_ref = y;
        }

        if z1 != 0.0 && z1.abs() < BIQUAD_DENORMAL {
            z1 = 0.0;
        }
        if z2 != 0.0 && z2.abs() < BIQUAD_DENORMAL {
            z2 = 0.0;
        }
        self.z1 = z1;
        self.z2 = z2;
    }
}

struct AllPass {
    buf: Vec<f32>,
    at: usize,
}

impl AllPass {
    fn new(size: usize) -> Self {
        Self {
            buf: vec![0.0; size],
            at: 0,
        }
    }

    fn reset(&mut self) {
        self.buf.fill(0.0);
    }

    #[inline]
    fn next(&mut self, x: f32) -> f32 {
        let delayed = self.buf[self.at];
        let mut w = x + delayed * 0.5;
        if w.abs() < DENORMAL {
            w = 0.0;
        }
        self.buf[self.at] = w;
        self.at = if self.at + 1 == self.buf.len() {
            0
        } else {
            self.at + 1
        };
        delayed - w * 0.5
    }
}

struct HeadModel {
    whole: usize,
    frac: f32,
    b0: f32,
    b1: f32,
    a1: f32,
    x1: f32,
    y1: f32,
}

impl HeadModel {
    const HEAD_RADIUS_M: f64 = 0.0875;
    const SPEED_OF_SOUND: f64 = 343.0;

    fn new(azimuth_deg: f64, elevation_deg: f64, delay_ms: f64, right_ear: bool) -> Self {
        let az = azimuth_deg.to_radians();
        let el = elevation_deg.to_radians();
        let ear_az = (if right_ear { 100.0_f64 } else { -100.0_f64 }).to_radians();
        let cosine = (el.cos() * (az - ear_az).cos()).clamp(-1.0, 1.0);
        let incidence = cosine.acos();

        let head_sec = Self::HEAD_RADIUS_M / Self::SPEED_OF_SOUND;
        let arrival = if incidence < PI / 2.0 {
            -head_sec * cosine
        } else {
            head_sec * (incidence - PI / 2.0)
        };
        let delay = (delay_ms / 1000.0 + head_sec + arrival) * FS_F64;
        let whole = delay as usize;
        let frac = (delay - whole as f64) as f32;

        let alpha = 1.05 + 0.95 * (incidence * 180.0 / 150.0).cos();
        let beta = 2.0 * Self::SPEED_OF_SOUND / Self::HEAD_RADIUS_M;
        let k = 2.0 * FS_F64;
        let b0 = ((alpha * k + beta) / (k + beta)) as f32;
        let b1 = ((beta - alpha * k) / (k + beta)) as f32;
        let a1 = ((beta - k) / (k + beta)) as f32;

        Self {
            whole,
            frac,
            b0,
            b1,
            a1,
            x1: 0.0,
            y1: 0.0,
        }
    }

    fn reset(&mut self) {
        self.x1 = 0.0;
        self.y1 = 0.0;
    }

    fn render_add(&mut self, ring: &[f32; RING], start: usize, n: usize, gain: f32, out: &mut [f32]) {
        let mut px = self.x1;
        let mut py = self.y1;
        let b0 = self.b0;
        let b1 = self.b1;
        let a1 = self.a1;
        let frac = self.frac;
        let base = start + RING - self.whole;
        for (i, dst) in out[..n].iter_mut().enumerate() {
            let a = ring[(base + i) & RING_MASK];
            let b = ring[(base + i - 1) & RING_MASK];
            let x = a + (b - a) * frac;
            let y = b0 * x + b1 * px - a1 * py;
            px = x;
            py = y;
            *dst += y * gain;
        }
        self.x1 = px;
        self.y1 = if py.abs() < DENORMAL { 0.0 } else { py };
    }
}

struct VirtualSource {
    feed: usize,
    gain: f32,
    left: HeadModel,
    right: HeadModel,
}

impl VirtualSource {
    fn new(feed: usize, az: f64, el: f64, delay_ms: f64, gain: f32) -> Self {
        Self {
            feed,
            gain,
            left: HeadModel::new(az, el, delay_ms, false),
            right: HeadModel::new(az, el, delay_ms, true),
        }
    }

    fn reset(&mut self) {
        self.left.reset();
        self.right.reset();
    }
}

struct StereoReverb {
    comb_buf_l: Vec<Vec<f32>>,
    comb_buf_r: Vec<Vec<f32>>,
    comb_pos_l: [usize; Self::NUM_COMBS],
    comb_pos_r: [usize; Self::NUM_COMBS],
    comb_store_l: [f32; Self::NUM_COMBS],
    comb_store_r: [f32; Self::NUM_COMBS],
    comb_gain_l: [f32; Self::NUM_COMBS],
    comb_gain_r: [f32; Self::NUM_COMBS],

    ap_buf_l: Vec<Vec<f32>>,
    ap_buf_r: Vec<Vec<f32>>,
    ap_pos_l: [usize; Self::NUM_ALLPASS],
    ap_pos_r: [usize; Self::NUM_ALLPASS],
}

impl StereoReverb {
    const NUM_COMBS: usize = 8;
    const NUM_ALLPASS: usize = 4;
    const COMB_TUNING: [usize; Self::NUM_COMBS] = [1215, 1293, 1390, 1476, 1548, 1623, 1695, 1760];
    const ALLPASS_TUNING: [usize; Self::NUM_ALLPASS] = [605, 480, 371, 245];
    const STEREO_SPREAD: usize = 25;
    const INPUT_GAIN: f32 = 0.015;
    const WET: f32 = 2.0;
    const DAMPING: f32 = 0.35;
    const ALLPASS_GAIN: f32 = 0.5;
    const RT60_CALIBRATION: f64 = 1.28;

    fn new(rt60: f32) -> Self {
        let mut comb_buf_l = Vec::with_capacity(Self::NUM_COMBS);
        let mut comb_buf_r = Vec::with_capacity(Self::NUM_COMBS);
        let mut comb_gain_l = [0.0_f32; Self::NUM_COMBS];
        let mut comb_gain_r = [0.0_f32; Self::NUM_COMBS];
        for (i, &len_l) in Self::COMB_TUNING.iter().enumerate() {
            let len_r = len_l + Self::STEREO_SPREAD;
            comb_buf_l.push(vec![0.0; len_l]);
            comb_buf_r.push(vec![0.0; len_r]);
            comb_gain_l[i] = Self::feedback_for(len_l, rt60);
            comb_gain_r[i] = Self::feedback_for(len_r, rt60);
        }

        let mut ap_buf_l = Vec::with_capacity(Self::NUM_ALLPASS);
        let mut ap_buf_r = Vec::with_capacity(Self::NUM_ALLPASS);
        for &len_l in Self::ALLPASS_TUNING.iter() {
            ap_buf_l.push(vec![0.0; len_l]);
            ap_buf_r.push(vec![0.0; len_l + Self::STEREO_SPREAD]);
        }

        Self {
            comb_buf_l,
            comb_buf_r,
            comb_pos_l: [0; Self::NUM_COMBS],
            comb_pos_r: [0; Self::NUM_COMBS],
            comb_store_l: [0.0; Self::NUM_COMBS],
            comb_store_r: [0.0; Self::NUM_COMBS],
            comb_gain_l,
            comb_gain_r,
            ap_buf_l,
            ap_buf_r,
            ap_pos_l: [0; Self::NUM_ALLPASS],
            ap_pos_r: [0; Self::NUM_ALLPASS],
        }
    }

    fn feedback_for(delay: usize, rt60: f32) -> f32 {
        10.0_f64
            .powf(-3.0 * (delay as f64) / ((rt60 as f64) * Self::RT60_CALIBRATION * FS_F64))
            as f32
    }

    fn reset(&mut self) {
        for b in &mut self.comb_buf_l {
            b.fill(0.0);
        }
        for b in &mut self.comb_buf_r {
            b.fill(0.0);
        }
        for b in &mut self.ap_buf_l {
            b.fill(0.0);
        }
        for b in &mut self.ap_buf_r {
            b.fill(0.0);
        }
        self.comb_pos_l.fill(0);
        self.comb_pos_r.fill(0);
        self.comb_store_l.fill(0.0);
        self.comb_store_r.fill(0.0);
        self.ap_pos_l.fill(0);
        self.ap_pos_r.fill(0);
    }

    #[inline]
    fn comb(buf: &mut [f32], pos: &mut usize, store: &mut f32, gain: f32, x: f32) -> f32 {
        let p = *pos;
        let out = buf[p];
        let mut s = out * (1.0 - Self::DAMPING) + *store * Self::DAMPING;
        if s.abs() < DENORMAL {
            s = 0.0;
        }
        *store = s;
        let mut w = x + s * gain;
        if w.abs() < DENORMAL {
            w = 0.0;
        }
        buf[p] = w;
        *pos = if p + 1 == buf.len() { 0 } else { p + 1 };
        out
    }

    #[inline]
    fn allpass(buf: &mut [f32], pos: &mut usize, x: f32) -> f32 {
        let p = *pos;
        let buf_out = buf[p];
        let out = buf_out - x;
        let mut w = x + buf_out * Self::ALLPASS_GAIN;
        if w.abs() < DENORMAL {
            w = 0.0;
        }
        buf[p] = w;
        *pos = if p + 1 == buf.len() { 0 } else { p + 1 };
        out
    }

    fn process_add(
        &mut self,
        in_l: &[f32],
        in_r: &[f32],
        send: f32,
        n: usize,
        out_l: &mut [f32],
        out_r: &mut [f32],
    ) {
        let scale_in = Self::INPUT_GAIN * send;
        for idx in 0..n {
            let x = (in_l[idx] + in_r[idx]) * scale_in;
            let mut sum_l = 0.0_f32;
            let mut sum_r = 0.0_f32;
            for i in 0..Self::NUM_COMBS {
                sum_l += Self::comb(
                    &mut self.comb_buf_l[i],
                    &mut self.comb_pos_l[i],
                    &mut self.comb_store_l[i],
                    self.comb_gain_l[i],
                    x,
                );
                sum_r += Self::comb(
                    &mut self.comb_buf_r[i],
                    &mut self.comb_pos_r[i],
                    &mut self.comb_store_r[i],
                    self.comb_gain_r[i],
                    x,
                );
            }
            for i in 0..Self::NUM_ALLPASS {
                sum_l = Self::allpass(&mut self.ap_buf_l[i], &mut self.ap_pos_l[i], sum_l);
                sum_r = Self::allpass(&mut self.ap_buf_r[i], &mut self.ap_pos_r[i], sum_r);
            }
            out_l[idx] += sum_l * Self::WET;
            out_r[idx] += sum_r * Self::WET;
        }
    }
}

pub struct SpatialRenderer {
    sources: Vec<VirtualSource>,
    feeds: Vec<[f32; RING]>,
    pos: usize,

    room_hp: [Biquad; 2],
    top_hp: [Biquad; 2],
    top_color: [Biquad; 2],
    rear_lp: [Biquad; 2],
    decorrelate: [AllPass; 2],
    reverb: StereoReverb,

    room: [[f32; MAX_BLOCK]; 2],
    top: [[f32; MAX_BLOCK]; 2],
    color: [f32; MAX_BLOCK],
    surround: [[f32; MAX_BLOCK]; 2],
    pub wet: [[f32; MAX_BLOCK]; 2],
}

impl SpatialRenderer {
    pub fn new() -> Self {
        let q_bw = Biquad::butterworth_q();
        let mut room_hp = [Biquad::new(); 2];
        let mut top_hp = [Biquad::new(); 2];
        let mut top_color = [Biquad::new(); 2];
        let mut rear_lp = [Biquad::new(); 2];
        for c in 0..2 {
            room_hp[c].set_high_pass(FS, 180.0, q_bw);
            top_hp[c].set_high_pass(FS, 2500.0, q_bw);
            top_color[c].set_band_pass(FS, 8000.0, 1.2);
            rear_lp[c].set_low_pass(FS, 9000.0, q_bw);
        }

        let sources = vec![
            VirtualSource::new(SURROUND_L, -110.0, 0.0, 11.0, 0.95),
            VirtualSource::new(SURROUND_R, 110.0, 0.0, 13.7, 0.95),
            VirtualSource::new(TOP_L, -45.0, 50.0, 5.3, 0.55),
            VirtualSource::new(TOP_R, 45.0, 50.0, 6.4, 0.55),
            VirtualSource::new(ROOM_L, -70.0, 0.0, 8.3, 0.30),
            VirtualSource::new(ROOM_R, 70.0, 0.0, 9.4, 0.30),
            VirtualSource::new(ROOM_R, -55.0, 0.0, 17.9, 0.22),
            VirtualSource::new(ROOM_L, 55.0, 0.0, 19.6, 0.22),
            VirtualSource::new(ROOM_L, -150.0, 15.0, 23.9, 0.20),
            VirtualSource::new(ROOM_R, 150.0, 15.0, 27.1, 0.20),
        ];

        Self {
            sources,
            feeds: vec![[0.0; RING]; FEEDS],
            pos: 0,
            room_hp,
            top_hp,
            top_color,
            rear_lp,
            decorrelate: [AllPass::new(149), AllPass::new(211)],
            reverb: StereoReverb::new(ROOM_RT60_SEC),
            room: [[0.0; MAX_BLOCK]; 2],
            top: [[0.0; MAX_BLOCK]; 2],
            color: [0.0; MAX_BLOCK],
            surround: [[0.0; MAX_BLOCK]; 2],
            wet: [[0.0; MAX_BLOCK]; 2],
        }
    }

    pub fn reset(&mut self) {
        for f in &mut self.feeds {
            f.fill(0.0);
        }
        for c in 0..2 {
            self.room_hp[c].reset();
            self.top_hp[c].reset();
            self.top_color[c].reset();
            self.rear_lp[c].reset();
            self.decorrelate[c].reset();
        }
        for s in &mut self.sources {
            s.reset();
        }
        self.reverb.reset();
    }

    pub fn render_wet(&mut self, left: &[f32], right: &[f32], n: usize) {
        self.write_feeds(left, right, n);
        let (wet_l, wet_r) = self.wet.split_at_mut(1);
        let wet_l = &mut wet_l[0];
        let wet_r = &mut wet_r[0];
        wet_l[..n].fill(0.0);
        wet_r[..n].fill(0.0);

        for s in &mut self.sources {
            let feed = &self.feeds[s.feed];
            s.left.render_add(feed, self.pos, n, s.gain, wet_l);
            s.right.render_add(feed, self.pos, n, s.gain, wet_r);
        }
        self.reverb
            .process_add(&self.room[0], &self.room[1], REVERB_SEND, n, wet_l, wet_r);
        self.pos = (self.pos + n) & RING_MASK;
    }

    fn write_feeds(&mut self, left: &[f32], right: &[f32], n: usize) {
        self.room_hp[0].process(left, &mut self.room[0], n);
        self.room_hp[1].process(right, &mut self.room[1], n);
        for c in 0..2 {
            self.top_hp[c].process(&self.room[c], &mut self.top[c], n);
            self.top_color[c].process(&self.top[c], &mut self.color, n);
            for i in 0..n {
                self.top[c][i] += self.color[i];
            }
        }
        for i in 0..n {
            let side = (self.room[0][i] - self.room[1][i]) * 0.5;
            self.surround[0][i] = self.decorrelate[0].next(side);
            self.surround[1][i] = self.decorrelate[1].next(-side);
        }
        for c in 0..2 {
            self.rear_lp[c].process_in_place(&mut self.surround[c], n);
        }
        for i in 0..n {
            let p = (self.pos + i) & RING_MASK;
            for c in 0..2 {
                self.feeds[ROOM_L + c][p] = self.room[c][i];
                self.feeds[SURROUND_L + c][p] = self.surround[c][i];
                self.feeds[TOP_L + c][p] = self.top[c][i];
            }
        }
    }
}
