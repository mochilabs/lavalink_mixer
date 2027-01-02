use crate::ffi::NativeError;
use crate::spatial::convolver::{HrirIrData, PartitionedConvolver, BLOCK};
use crate::spatial::upmixer::{SurroundUpmixer, SPEAKERS};
use crate::spatial::{all_finite, finite_or_zero, Repairs, SpatialStageImpl};
use std::sync::Arc;

const FULL_BLEND: f32 = 4.0;

pub struct HrirStage {
    convolver: PartitionedConvolver,
    upmixer: Option<SurroundUpmixer>,
    input: [[f32; BLOCK]; 2],
    output: [[f32; BLOCK]; 2],
    fill: usize,
}

impl HrirStage {
    pub fn new(ir: Arc<HrirIrData>) -> Self {
        let upmixer = if ir.speakers == SPEAKERS {
            Some(SurroundUpmixer::new())
        } else {
            None
        };
        Self {
            convolver: PartitionedConvolver::new(ir),
            upmixer,
            input: [[0.0; BLOCK]; 2],
            output: [[0.0; BLOCK]; 2],
            fill: 0,
        }
    }

    fn render(&mut self, intensity: f32) -> Result<(), NativeError> {
        let gain = self.convolver.ir().gain;
        let (out_l_slice, out_r_slice) = self.output.split_at_mut(1);
        let out_l = &mut out_l_slice[0];
        let out_r = &mut out_r_slice[0];

        if let Some(upmixer) = self.upmixer.as_mut() {
            upmixer.process(&self.input[0], &self.input[1], intensity)?;
            let feeds: [&[f32]; SPEAKERS] = [
                &upmixer.feeds[0],
                &upmixer.feeds[1],
                &upmixer.feeds[2],
                &upmixer.feeds[3],
                &upmixer.feeds[4],
            ];
            self.convolver.process(&feeds, out_l, out_r)?;
            for i in 0..BLOCK {
                out_l[i] = out_l[i] * gain + upmixer.bass[0][i];
                out_r[i] = out_r[i] * gain + upmixer.bass[1][i];
            }
        } else {
            let feeds: [&[f32]; 2] = [&self.input[0], &self.input[1]];
            self.convolver.process(&feeds, out_l, out_r)?;
            for i in 0..BLOCK {
                out_l[i] *= gain;
                out_r[i] *= gain;
            }
        }
        Ok(())
    }
}

impl SpatialStageImpl for HrirStage {
    fn reset(&mut self) {
        self.input[0].fill(0.0);
        self.input[1].fill(0.0);
        self.output[0].fill(0.0);
        self.output[1].fill(0.0);
        self.convolver.reset();
        if let Some(upmixer) = self.upmixer.as_mut() {
            upmixer.reset();
        }
        self.fill = 0;
    }

    fn process(
        &mut self,
        left: &mut [f32],
        right: &mut [f32],
        from: f32,
        to: f32,
    ) -> Result<Repairs, NativeError> {
        let mut repairs = Repairs::default();
        let n = left.len();
        let inv_n = 1.0_f32 / (n as f32);
        for i in 0..n {
            let level = from + (to - from) * ((i + 1) as f32) * inv_n;
            let blend = (level * FULL_BLEND).min(1.0);
            let l = finite_or_zero(left[i], &mut repairs.input);
            let r = finite_or_zero(right[i], &mut repairs.input);
            left[i] = l + (self.output[0][self.fill] - l) * blend;
            right[i] = r + (self.output[1][self.fill] - r) * blend;
            self.input[0][self.fill] = l;
            self.input[1][self.fill] = r;
            self.fill += 1;
            if self.fill == BLOCK {
                self.fill = 0;
                self.render(level)?;
                if !all_finite(&self.output) {
                    // Finite but absurd input can still overflow inside the stage.
                    self.reset();
                    repairs.state = true;
                }
            }
        }
        Ok(repairs)
    }
}
