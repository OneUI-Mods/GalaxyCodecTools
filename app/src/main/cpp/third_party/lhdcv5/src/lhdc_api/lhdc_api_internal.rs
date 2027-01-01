// Galaxy Codec Tools で外部依存を標準ライブラリに置換。
// Copyright (C) 2025, The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

use super::cirbuf::*;
use super::*;
use crate::enc::context::Context;
use crate::enc::process::*;
use crate::lhdc_enc::lhdc_enc_header::*;


fn copybox<T: Copy>(v: T, count: usize) -> Box<[T]> {
    std::iter::repeat_n(v, count).collect()
}

const MAX_QUEUE_FRAMES: usize = 4;
const MAX_ENC_FRAME_SAMPLE: usize = 960;
type SampleFrequency = u32;
const LHDC_ENC_IN_SR_192000HZ: SampleFrequency = 192000;
const LHDC_ENC_IN_SR_96000HZ: SampleFrequency = 96000;
const LHDC_ENC_IN_SR_48000HZ: SampleFrequency = 48000;
const LHDC_ENC_IN_SR_44100HZ: SampleFrequency = 44100;
type SampleFormat = u32;
const LHDC_ENC_IN_SMPL_FMT_S24: SampleFormat = 24;
const LHDC_ENC_IN_SMPL_FMT_S16: SampleFormat = 16;
type SampleFrame = u32;
const LHDC_ENC_IN_SAMPLE_FRAME_5MS_192000KHZ: SampleFrame = 960;
const LHDC_ENC_IN_SAMPLE_FRAME_5MS_96000KHZ: SampleFrame = 480;
const LHDC_ENC_IN_SAMPLE_FRAME_5MS_48000KHZ: SampleFrame = 240;
const LHDC_ENC_IN_SAMPLE_FRAME_5MS_44100KHZ: SampleFrame = 240;
type FrameDuration = u32;
const LHDC_ENC_IN_FRAME_1S: FrameDuration = 10000;
const LHDC_ENC_IN_FRAME_5MS: FrameDuration = 50;
type Interval = u32;
const LHDC_ENC_IN_INTERVAL_20MS: Interval = 20;
const LHDC_ENC_IN_INTERVAL_10MS: Interval = 10;
type Quality = u32;
const LHDC_ENC_IN_QUALITY_AUTO: Quality = 13;
const LHDC_ENC_IN_QUALITY_MAX_BITRATE: Quality = LHDC_QUALITY_MAX_BITRATE;
const LHDC_ENC_IN_QUALITY_LOW: Quality = 5;
const LHDC_ENC_IN_QUALITY_LOW0: Quality = 0;
type MtuSize = u32;
const LHDC_ENC_IN_MTU_MAX: MtuSize = 8192;
const LHDC_ENC_IN_MTU_3MBPS: MtuSize = 1023;
const LHDC_ENC_IN_MTU_2MBPS: MtuSize = 660;
const LHDC_ENC_IN_MTU_MIN: MtuSize = 300;
type Version = u32;
const LHDC_ENC_IN_VERSION_1: Version = 1;
#[derive(Debug)]
pub enum Error {
    BufTooSmall,
    CodecNotReady,
    InvalidCodec,
    InvalidInputParam,
    InvalidVersion(u32),
    Context(crate::enc::context::Error),
    Process(crate::enc::process::Error),
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::BufTooSmall => f.write_str("Buffer too small"),
            Self::CodecNotReady => f.write_str("Codec not ready"),
            Self::InvalidCodec => f.write_str("Invalid codec"),
            Self::InvalidInputParam => f.write_str("Invalid Input Param"),
            Self::InvalidVersion(value) => write!(f, "InvalidVersion: {0}", value),
            Self::Context(err) => std::fmt::Display::fmt(err, f),
            Self::Process(err) => std::fmt::Display::fmt(err, f),
        }
    }
}

impl std::error::Error for Error {}

impl From<crate::enc::context::Error> for Error {
    fn from(err: crate::enc::context::Error) -> Self {
        Self::Context(err)
    }
}

impl From<crate::enc::process::Error> for Error {
    fn from(err: crate::enc::process::Error) -> Self {
        Self::Process(err)
    }
}

pub type Result<T> = std::result::Result<T, Error>;

pub struct Parameters {
    pub version: u32,
    pub sample_rate: u32,
    pub bits_per_sample: u32,
    pub bits_per_sample_ui: u32,
    pub last_bitrate: u32,
    pub quality_status: u32,
    pub actual_bitrate: u32,
    pub max_bitrate_inx: u32,
    pub min_bitrate_inx: u32,
    pub samples_per_frame: u32,
    pub frame_duration: u32,
    pub max_frame_per_packet: u32,
    pub frame_per_packet: u32,
    pub host_mtu_size: u32,
    pub target_mtu_size: u32,
    pub encode_interval: u32,
    pub encoded_frame_size: u32,
    pub max_frame_per_interval: u32,
    pub update_frame_info: bool,
    pub lhdc_enc: Context,
    pub input_cbuf: CircularBuffer,
    pub enc_in_buf: Box<[i32]>,
    pub enc_out_buf: Box<[u8]>,
    pub bitrate_table: &'static [u32],
}

impl Parameters {
    pub fn new(version: u32) -> Result<Self> {
        // ステレオ
        let ch_num = 2;
        if version != LHDC_ENC_IN_VERSION_1 {
            error!("Invalid version ({version})!");
            return Err(Error::InvalidVersion(version));
        }
        let mut lhdc_enc = Context::new(ch_num, 192000, 50, LHDC_ENC_MODE_OPTION_0)?;
        lhdc_enc.set_version(version as usize)?;
        let last_bitrate = g_bitrate_table_44k[LHDC_ENC_IN_QUALITY_LOW as usize] as u32;

        Ok(Self {
            version,
            sample_rate: LHDC_ENC_IN_SR_48000HZ,
            bits_per_sample: LHDC_ENC_IN_SMPL_FMT_S24,
            quality_status: LHDC_ENC_IN_QUALITY_LOW,
            last_bitrate,
            actual_bitrate: last_bitrate * 1000,
            max_bitrate_inx: LHDC_ENC_IN_QUALITY_MAX_BITRATE,
            min_bitrate_inx: LHDC_ENC_IN_QUALITY_LOW0,
            frame_duration: LHDC_ENC_IN_FRAME_5MS,
            host_mtu_size: LHDC_ENC_IN_MTU_2MBPS,
            encode_interval: LHDC_ENC_IN_INTERVAL_20MS,
            lhdc_enc,
            input_cbuf: CircularBuffer::new(MAX_QUEUE_FRAMES * MAX_ENC_FRAME_SAMPLE * ch_num),
            enc_in_buf: copybox(0, MAX_ENC_FRAME_SAMPLE * ch_num),
            enc_out_buf: copybox(0, MAX_ENC_FRAME_SAMPLE * ch_num * 4),
            // 後で初期化するフィールドには初期値としてゼロを設定する。
            bitrate_table: &g_bitrate_table_44k,
            bits_per_sample_ui: 0,
            encoded_frame_size: 0,
            frame_per_packet: 0,
            max_frame_per_packet: 0,
            samples_per_frame: 0,
            target_mtu_size: 0,
            update_frame_info: false,
            max_frame_per_interval: 0,
        })
    }
}

pub const LHDC_ENC_MODE_OPTION_0: Mode = 0;
pub type Mode = u32;

fn lhdcv5_encoder_cal_frame_size_and_frames_in_packet(handle: &mut Parameters) -> Result<()> {
    handle.frame_per_packet = 0;
    handle.max_frame_per_packet = 0;
    handle.target_mtu_size = 0;
    lhdcv5_encoder_get_frame_len(handle)?;
    if !matches!(handle.bits_per_sample_ui, LHDC_ENC_IN_SMPL_FMT_S16 | LHDC_ENC_IN_SMPL_FMT_S24)
        || !matches!(handle.encode_interval, LHDC_ENC_IN_INTERVAL_10MS | LHDC_ENC_IN_INTERVAL_20MS)
        || !(LHDC_ENC_IN_MTU_MIN..=LHDC_ENC_IN_MTU_MAX).contains(&handle.host_mtu_size)
        || handle.encoded_frame_size == 0
    {
        return Err(Error::CodecNotReady);
    }
    // ヘッダーを含む実サイズで計算し、44.1 kHz でも浮動小数点の丸めを避ける。
    let frames = handle.max_frame_per_interval.min(handle.host_mtu_size / handle.encoded_frame_size);
    if frames == 0 {
        return Err(Error::BufTooSmall);
    }
    debug!("mtu={} bytes={} frames={}", handle.host_mtu_size, handle.encoded_frame_size, frames);
    handle.frame_per_packet = frames;
    handle.max_frame_per_packet = frames;
    handle.target_mtu_size = handle.encoded_frame_size;
    Ok(())
}

fn read_i32_bits(input: &mut &[u8], bytes: usize) -> i32 {
    let smear = (4 - bytes) * 8;
    let mut raw = [0; 4];
    raw[..bytes].copy_from_slice(&input[..bytes]);
    *input = &input[bytes..];
    i32::from_le_bytes(raw) << smear >> smear
}

fn lhdcv5_encoder_deinterleave24(mut in_0: &[u8], out: &mut [i32], out_samples: usize) {
    let left: usize = 0;
    let right: usize = out_samples;
    for i in 0..out_samples {
        out[left + i] = read_i32_bits(&mut in_0, 3);
        out[right + i] = read_i32_bits(&mut in_0, 3);
    }
}

fn lhdcv5_encoder_deinterleave16(mut in_0: &[u8], out: &mut [i32], out_samples: usize) {
    let left: usize = 0;
    let right: usize = out_samples;
    for i in 0..out_samples {
        out[left + i] = read_i32_bits(&mut in_0, 2);
        out[right + i] = read_i32_bits(&mut in_0, 2);
    }
}

impl Parameters {
    pub fn init(
        &mut self,
        sampling_freq: u32,
        bits_per_sample: u32,
        bitrate_inx: u32,
        frame_duration: u32,
        mtu: u32,
        interval: u32,
    ) -> Result<()> {
        let ch_num: u32 = 2;
        let mut samples_per_frame: i32 = 0;
        if self.version != LHDC_ENC_IN_VERSION_1 {
            error!("Invalid version ({})!", self.version);
            return Err(Error::InvalidCodec);
        }
        if sampling_freq != LHDC_ENC_IN_SR_44100HZ
            && sampling_freq != LHDC_ENC_IN_SR_48000HZ
            && sampling_freq != LHDC_ENC_IN_SR_96000HZ
            && sampling_freq != LHDC_ENC_IN_SR_192000HZ
        {
            error!("Invalid sampling frequency ({sampling_freq})");
            return Err(Error::InvalidInputParam);
        }
        if bits_per_sample != LHDC_ENC_IN_SMPL_FMT_S16
            && bits_per_sample != LHDC_ENC_IN_SMPL_FMT_S24
        {
            error!("Invalid bits per sample ({bits_per_sample})!");
            return Err(Error::InvalidInputParam);
        }
        if bitrate_inx > LHDC_ENC_IN_QUALITY_MAX_BITRATE && bitrate_inx != LHDC_ENC_IN_QUALITY_AUTO {
            error!("Invalid bit rate (index) ({bitrate_inx})");
            return Err(Error::InvalidInputParam);
        }
        if frame_duration != LHDC_ENC_IN_FRAME_5MS {
            error!("Invalid frame duration ({frame_duration})!");
            return Err(Error::InvalidInputParam);
        }
        if mtu < LHDC_ENC_IN_MTU_MIN || mtu > LHDC_ENC_IN_MTU_MAX {
            error!("Invalid MTU ({mtu})");
            return Err(Error::InvalidInputParam);
        }
        if interval != LHDC_ENC_IN_INTERVAL_10MS && interval != LHDC_ENC_IN_INTERVAL_20MS {
            error!("Invalid encode interval ({interval})!");
            return Err(Error::InvalidInputParam);
        }
        if self.min_bitrate_inx < LHDC_ENC_IN_QUALITY_LOW0
            || self.min_bitrate_inx > LHDC_ENC_IN_QUALITY_LOW
        {
            error!("Error, min bit rate (index) ({})", self.min_bitrate_inx);
            return Err(Error::CodecNotReady);
        }
        if self.max_bitrate_inx < LHDC_ENC_IN_QUALITY_LOW
            || self.max_bitrate_inx > LHDC_ENC_IN_QUALITY_MAX_BITRATE
        {
            error!("Error, max bit rate (index) ({})", self.max_bitrate_inx);
            return Err(Error::CodecNotReady);
        }
        if self.min_bitrate_inx > self.max_bitrate_inx {
            error!(
                "Error, min and max bit rate (index) ({}) ({})",
                self.min_bitrate_inx, self.max_bitrate_inx,
            );
            return Err(Error::CodecNotReady);
        }
        let table = match sampling_freq {
            44100 => &g_bitrate_table_44k,
            96000 => &g_bitrate_table_96k,
            192000 => &g_bitrate_table_192k,
            _ => &g_bitrate_table_48k,
        };
        let automatic = bitrate_inx == LHDC_ENC_IN_QUALITY_AUTO;
        let requested = if automatic { LHDC_ENC_IN_QUALITY_LOW } else { bitrate_inx };
        let target = requested.clamp(self.min_bitrate_inx, self.max_bitrate_inx);
        let bitrate = lhdcv5_encoder_get_bitrate(target, table)?;
        if stereo_frame_bytes(sampling_freq, bitrate) > mtu {
            return Err(Error::BufTooSmall);
        }
        self.bitrate_table = table;
        self.quality_status = if automatic { bitrate_inx } else { target };
        self.last_bitrate = bitrate;
        self.sample_rate = sampling_freq;
        self.bits_per_sample_ui = bits_per_sample;
        self.bits_per_sample = bits_per_sample;
        self.frame_duration = frame_duration;
        self.host_mtu_size = mtu;
        self.encode_interval = interval;
        self.max_frame_per_interval = interval.wrapping_mul(10).wrapping_div(frame_duration);
        self.input_cbuf.reset();
        lhdc_enc_init(
            ch_num as i32,
            self.bits_per_sample as i32,
            sampling_freq as i32,
            frame_duration as i32,
            self.last_bitrate.wrapping_mul(1000) as std::ffi::c_int,
            &mut self.lhdc_enc,
        )?;
        lhdc_enc_get_samples_per_frame(&mut samples_per_frame, &mut self.lhdc_enc);
        self.samples_per_frame = samples_per_frame as _;
        self.refresh_frame_info()?;
        info!(
            "Init Encoder: [sampleRate={} bit_per_sample={} bitrate={} samples_per_frame={} mtu={} encoded_frame_size={} encode_interval={} frame_duration={} frame_per_packet={} max_frame_per_interval={}",
            self.sample_rate,
            self.bits_per_sample,
            self.last_bitrate,
            self.samples_per_frame,
            self.host_mtu_size,
            self.encoded_frame_size,
            self.encode_interval,
            self.frame_duration,
            self.frame_per_packet,
            self.max_frame_per_interval,
        );
        Ok(())
    }

    fn refresh_frame_info(&mut self) -> Result<()> {
        let mut bytes = 0;
        lhdc_enc_get_encoded_frame_size(&mut bytes, &mut self.lhdc_enc);
        self.encoded_frame_size = u32::try_from(bytes).map_err(|_| Error::CodecNotReady)?;
        lhdcv5_encoder_cal_frame_size_and_frames_in_packet(self)?;
        if self.frame_per_packet == 0 {
            return Err(Error::CodecNotReady);
        }
        self.actual_bitrate = self.encoded_frame_size * 8 * LHDC_ENC_IN_FRAME_1S / self.frame_duration;
        if self.sample_rate == LHDC_ENC_IN_SR_44100HZ {
            self.actual_bitrate = (self.actual_bitrate as f32 * 0.91875) as u32;
        }
        self.update_frame_info = false;
        Ok(())
    }
}
pub fn lhdcv5_encoder_get_bitrate(bitrate_inx: u32, bitrate_table: &[u32]) -> Result<u32> {
    if bitrate_inx > LHDC_ENC_IN_QUALITY_MAX_BITRATE || bitrate_inx >= bitrate_table.len() as _ {
        error!("Input bit rate (index) is out of range ({})!", bitrate_inx);
        return Err(Error::InvalidInputParam);
    }
    Ok(bitrate_table[bitrate_inx as usize])
}

pub fn lhdcv5_encoder_get_bitrate_inx(bitrate: u32, bitrate_table: &[u32]) -> Result<u32> {
    bitrate_table.iter()
        .take(LHDC_ENC_IN_QUALITY_MAX_BITRATE as usize + 1)
        .position(|&value| value >= bitrate)
        .map(|index| index as u32)
        .ok_or(Error::InvalidInputParam)
}

pub fn lhdcv5_encoder_set_target_bitrate_inx(
    lhdc: &mut Parameters,
    bitrate_inx: u32,
) -> Result<()> {
    if bitrate_inx < LHDC_ENC_IN_QUALITY_LOW0 || bitrate_inx > LHDC_ENC_IN_QUALITY_MAX_BITRATE {
        error!("Input parameter is invalid ({bitrate_inx})!");
        return Err(Error::InvalidInputParam);
    }
    if lhdc.samples_per_frame == 0 {
        return Err(Error::CodecNotReady);
    }
    let bitrate = lhdcv5_encoder_get_bitrate(bitrate_inx, lhdc.bitrate_table)?;
    if stereo_frame_bytes(lhdc.sample_rate, bitrate) > lhdc.host_mtu_size {
        return Err(Error::BufTooSmall);
    }
    if bitrate != lhdc.last_bitrate {
        lhdc.last_bitrate = bitrate;
        lhdc.update_frame_info = true;
    }
    info!("set target bitrate succeed (index:{}, bitrate:{})!", bitrate_inx, lhdc.last_bitrate);
    Ok(())
}

pub fn lhdcv5_encoder_set_max_bitrate_inx(
    lhdc: &mut Parameters,
    max_bitrate_inx: u32,
) -> Result<()> {
    if max_bitrate_inx < LHDC_ENC_IN_QUALITY_LOW
        || max_bitrate_inx > LHDC_ENC_IN_QUALITY_MAX_BITRATE
    {
        error!("Input MAX. bit rate (index) is invalid ({max_bitrate_inx})");
        return Err(Error::InvalidInputParam);
    }
    if max_bitrate_inx != lhdc.max_bitrate_inx {
        lhdc.max_bitrate_inx = max_bitrate_inx;
        if lhdc.quality_status < LHDC_ENC_IN_QUALITY_AUTO
            && lhdc.quality_status > lhdc.max_bitrate_inx
        {
            // 上限を下げた場合は、現在のビットレートも上限内に収める。
            lhdc.quality_status = lhdc.max_bitrate_inx;
        }
        let upd_max_bitrate = lhdcv5_encoder_get_bitrate(lhdc.max_bitrate_inx, lhdc.bitrate_table)?;
        info!(
            "set_max_bitrate: current bitrate ({}) vs. upd_max_bitrate ({})",
            lhdc.last_bitrate, upd_max_bitrate,
        );
        if lhdc.last_bitrate > upd_max_bitrate {
            // 上限を下げた場合は、現在のビットレートも上限内に収める。
            let max_bitrate_inx = lhdc.max_bitrate_inx;
            lhdcv5_encoder_set_target_bitrate_inx(lhdc, max_bitrate_inx)?;
        }
    }
    Ok(())
}

pub fn lhdcv5_encoder_set_min_bitrate_inx(
    lhdc: &mut Parameters,
    min_bitrate_inx: u32,
) -> Result<()> {
    if min_bitrate_inx < LHDC_ENC_IN_QUALITY_LOW0 || min_bitrate_inx > LHDC_ENC_IN_QUALITY_LOW {
        error!("Error, min bit rate(index) ({min_bitrate_inx})");
        return Err(Error::InvalidInputParam);
    }
    if min_bitrate_inx != lhdc.min_bitrate_inx {
        lhdc.min_bitrate_inx = min_bitrate_inx;
        if lhdc.quality_status < LHDC_ENC_IN_QUALITY_AUTO
            && lhdc.quality_status < lhdc.min_bitrate_inx
        {
            lhdc.quality_status = lhdc.min_bitrate_inx;
        }
        let upd_min_bitrate = lhdcv5_encoder_get_bitrate(lhdc.min_bitrate_inx, lhdc.bitrate_table)?;
        info!(
            "set_min_bitrate: current bitrate ({}) vs. upd_min_bitrate ({})",
            lhdc.last_bitrate, upd_min_bitrate,
        );
        if lhdc.last_bitrate < upd_min_bitrate {
            let min_bitrate_inx = lhdc.min_bitrate_inx;
            lhdcv5_encoder_set_target_bitrate_inx(lhdc, min_bitrate_inx)?;
        }
    }
    Ok(())
}

pub fn lhdcv5_encoder_get_frame_len(lhdc: &Parameters) -> Result<u32> {
    if lhdc.frame_duration == LHDC_ENC_IN_FRAME_5MS {
        match lhdc.sample_rate {
            44100 => {
                if lhdc.samples_per_frame != LHDC_ENC_IN_SAMPLE_FRAME_5MS_44100KHZ {
                    error!("Invalid samples per frame ({})!", lhdc.samples_per_frame);
                    return Err(Error::CodecNotReady);
                }
            }
            48000 => {
                if lhdc.samples_per_frame != LHDC_ENC_IN_SAMPLE_FRAME_5MS_48000KHZ {
                    error!("Invalid samples per frame ({})!", lhdc.samples_per_frame);
                    return Err(Error::CodecNotReady);
                }
            }
            96000 => {
                if lhdc.samples_per_frame != LHDC_ENC_IN_SAMPLE_FRAME_5MS_96000KHZ {
                    error!("Invalid samples per frame ({})!", lhdc.samples_per_frame);
                    return Err(Error::CodecNotReady);
                }
            }
            192000 => {
                if lhdc.samples_per_frame != LHDC_ENC_IN_SAMPLE_FRAME_5MS_192000KHZ {
                    error!("Invalid samples per frame ({})!", lhdc.samples_per_frame);
                    return Err(Error::CodecNotReady);
                }
            }
            _ => {
                error!("Invalid sample rate ({})!", lhdc.sample_rate);
                return Err(Error::CodecNotReady);
            }
        }
    } else {
        error!("Invalid frame duration ({})!", lhdc.frame_duration);
        return Err(Error::CodecNotReady);
    }
    Ok(lhdc.samples_per_frame)
}

pub fn lhdcv5_encoder_encode(
    lhdc: &mut Parameters,
    in_0: &[u8],
    out: &mut [u8],
    written_bytes: &mut u32,
    out_frames: &mut u32,
) -> Result<()> {
    *out_frames = 0;
    *written_bytes = 0;
    if lhdc.version != LHDC_ENC_IN_VERSION_1 {
        return Err(Error::InvalidCodec);
    }
    let samples = lhdcv5_encoder_get_frame_len(lhdc)? as usize;
    // パケットの途中では旧ビットレートを維持する。
    if lhdc.update_frame_info && lhdc.input_cbuf.is_empty() {
        lhdc_enc_set_bitrate((lhdc.last_bitrate * 1000) as i32, &mut lhdc.lhdc_enc)?;
        lhdc.refresh_frame_info()?;
    }
    if lhdc.frame_per_packet == 0
        || lhdc.frame_per_packet > lhdc.max_frame_per_packet
        || lhdc.max_frame_per_packet > lhdc.max_frame_per_interval
        || !(1..LHDC_ENC_IN_MTU_3MBPS).contains(&lhdc.encoded_frame_size)
    {
        lhdc.input_cbuf.reset();
        return Err(Error::CodecNotReady);
    }
    let frame_bytes = lhdc.encoded_frame_size as usize;
    let packet_bytes = frame_bytes * lhdc.frame_per_packet as usize;
    let cbuf = &mut lhdc.input_cbuf;
    let in_tmp = &mut lhdc.enc_in_buf;
    let out_tmp = &mut lhdc.enc_out_buf;
    // 取り込み前にパケット全体の出力先を確認し、失敗時は未完成のパケットを破棄する。
    if packet_bytes > out.len() || packet_bytes > lhdc.host_mtu_size as usize
        || frame_bytes > out_tmp.len() || frame_bytes > cbuf.empty_len()
        || in_0.len() < samples * 2 * (lhdc.bits_per_sample_ui / 8) as usize
        || in_tmp.len() < samples * 2
    {
        cbuf.reset();
        return Err(Error::BufTooSmall);
    }
    match lhdc.bits_per_sample_ui {
        LHDC_ENC_IN_SMPL_FMT_S24 => lhdcv5_encoder_deinterleave24(in_0, in_tmp, samples),
        LHDC_ENC_IN_SMPL_FMT_S16 => lhdcv5_encoder_deinterleave16(in_0, in_tmp, samples),
        _ => return Err(Error::CodecNotReady),
    }
    let mut encoded_bytes = 0;
    if let Err(err) = lhdc_enc_encode(in_tmp, out_tmp, &mut encoded_bytes, &mut lhdc.lhdc_enc) {
        cbuf.reset();
        return Err(err.into());
    }
    if encoded_bytes < 0 || encoded_bytes as usize > out_tmp.len()
        || encoded_bytes as usize != frame_bytes
    {
        warn!("expected={} encoded={}", frame_bytes, encoded_bytes);
        cbuf.reset();
        return Err(Error::CodecNotReady);
    }
    let count = cbuf.put(&out_tmp[..encoded_bytes as usize]);
    if count == 0 || count > lhdc.frame_per_packet as usize || cbuf.len() != count * frame_bytes {
        cbuf.reset();
        return Err(Error::BufTooSmall);
    }
    if count == lhdc.frame_per_packet as usize {
        cbuf.get(&mut out[..packet_bytes]);
        *written_bytes = packet_bytes as u32;
        *out_frames = count as u32;
    }
    Ok(())
}
