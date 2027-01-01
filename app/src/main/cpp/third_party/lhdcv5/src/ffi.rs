// Galaxy Codec Tools 向けにコメントを日本語化。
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

use crate::lhdc_api::*;
use std::slice::{from_raw_parts, from_raw_parts_mut};

#[allow(non_camel_case_types)]
pub type HANDLE_LHDC_BT = *const Context;

#[allow(non_camel_case_types)]
pub type STATUS_LHDC_BT = i32;

#[no_mangle]
pub extern "C" fn lhdcv5_enc_ffi_init() {
    crate::init_logging();
}

fn to_lhdc_fret<T>(res: Result<T>) -> STATUS_LHDC_BT {
    match res {
        Ok(_) => LHDC_FRET_SUCCESS,
        Err(Error::InvalidInputParam) => LHDC_FRET_INVALID_INPUT_PARAM,
        Err(Error::InvalidCodec) => LHDC_FRET_INVALID_CODEC,
        Err(Error::Internal(lhdc_api_internal::Error::BufTooSmall)) => LHDC_FRET_BUF_NOT_ENOUGH,
        Err(Error::Internal(lhdc_api_internal::Error::CodecNotReady)) => LHDC_FRET_CODEC_NOT_READY,
        Err(Error::Internal(lhdc_api_internal::Error::InvalidInputParam)) => {
            LHDC_FRET_INVALID_INPUT_PARAM
        }
        Err(Error::Internal(_)) => LHDC_FRET_ERROR,
    }
}

/// # 安全性
///
/// ハンドルを書き込める有効なポインタを渡すこと。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_get_handle(
    version: u32,
    handle: *mut HANDLE_LHDC_BT,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    }
    let cb = match Context::new(version) {
        Ok(context) => Box::new(context),
        Err(_) => {
            unsafe { *handle = std::ptr::null() };
            return LHDC_FRET_INVALID_INPUT_PARAM;
        }
    };
    // `handle` は非 null であることを確認済み。
    unsafe {
        *handle = Box::into_raw(cb);
    }
    0
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_free_handle(handle: HANDLE_LHDC_BT) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    // `handle` は非 null で、呼び出し元が有効な領域を保証する。
    let _ = unsafe { Box::from_raw(handle.cast_mut()) };
    0
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_init_encoder(
    handle: HANDLE_LHDC_BT,
    sampling_freq: u32,
    bits_per_sample: u32,
    bitrate_inx: u32,
    mtu: u32,
    interval: u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    let cb = unsafe { &mut *handle.cast_mut() };
    to_lhdc_fret(cb.init_encoder(
        sampling_freq,
        bits_per_sample,
        bitrate_inx,
        LHDC_FRAME_5MS,
        mtu,
        interval,
    ))
}

/// 現在の音質設定を返す。
///
/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
/// `quality_status` は書き込み可能なポインタであること。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_get_quality_mode(
    handle: HANDLE_LHDC_BT,
    quality_status: *mut u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    if quality_status.is_null() || !quality_status.is_aligned() {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    }
    let cb = unsafe { &*handle };
    // `quality_status` は非 null であることを確認済み。
    unsafe {
        *quality_status = cb.quality_status();
    }
    0
}

/// 直近のビットレートを返す。
///
/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
/// `bitrate` は書き込み可能なポインタであること。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_get_last_bitrate(
    handle: HANDLE_LHDC_BT,
    bitrate: *mut u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    if bitrate.is_null() || !bitrate.is_aligned() {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    }
    let cb = unsafe { &*handle };
    // `bitrate` は非 null であることを確認済み。
    unsafe {
        *bitrate = cb.last_bitrate();
    }
    0
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
/// `bitrate_inx` は書き込み可能なポインタであること。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_get_bitrate_index(
    handle: HANDLE_LHDC_BT,
    bitrate: u32,
    bitrate_inx: *mut u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    if bitrate_inx.is_null() || !bitrate_inx.is_aligned() {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    }
    let cb = unsafe { &*handle };
    let ret = cb.get_target_bitrate_inx(bitrate);
    if let Ok(inx) = ret {
        // `bitrate_inx` は非 null であることを確認済み。
        unsafe {
            *bitrate_inx = inx;
        }
    }
    to_lhdc_fret(ret)
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_set_bitrate_index(
    handle: HANDLE_LHDC_BT,
    bitrate_inx: u32,
    upd_qual_status: bool,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    let cb = unsafe { &mut *handle.cast_mut() };
    to_lhdc_fret(cb.set_target_bitrate_inx(bitrate_inx, upd_qual_status))
}

/// # 安全性
///
/// 初期化したハンドルを排他的に使用すること。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_reset_abr(handle: HANDLE_LHDC_BT) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    let cb = unsafe { &mut *handle.cast_mut() };
    to_lhdc_fret(cb.reset_abr())
}

/// # 安全性
///
/// 初期化したハンドルを排他的に使用すること。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_adjust_bitrate(
    handle: HANDLE_LHDC_BT,
    queue_len: u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    let cb = unsafe { &mut *handle.cast_mut() };
    to_lhdc_fret(cb.adjust_bitrate(queue_len))
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_set_max_bitrate(
    handle: HANDLE_LHDC_BT,
    max_bitrate_inx: u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    let cb = unsafe { &mut *handle.cast_mut() };
    to_lhdc_fret(cb.set_max_bitrate_inx(max_bitrate_inx))
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_set_min_bitrate(
    handle: HANDLE_LHDC_BT,
    min_bitrate_inx: u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    let cb = unsafe { &mut *handle.cast_mut() };
    to_lhdc_fret(cb.set_min_bitrate_inx(min_bitrate_inx))
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
/// `samples_per_frame` は書き込み可能なポインタであること。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_get_block_size(
    handle: HANDLE_LHDC_BT,
    samples_per_frame: *mut u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    if samples_per_frame.is_null() || !samples_per_frame.is_aligned() {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    }
    let cb = unsafe { &*handle };
    let ret = cb.get_block_size();
    if let Ok(block_size) = ret {
        // `samples_per_frame` は非 null であることを確認済み。
        unsafe {
            *samples_per_frame = block_size;
        }
    }
    to_lhdc_fret(ret)
}

/// # 安全性
///
/// `lhdcv5_enc_ffi_get_handle` で取得した未解放のハンドルを渡すこと。
/// `written_bytes` と `written_frames` は書き込み可能なポインタであること。
/// `in_pcm` は `in_pcm_len` バイト以上読み取れること。
/// `out_buf` は `out_buf_len` バイト以上書き込めること。
#[no_mangle]
pub unsafe extern "C" fn lhdcv5_enc_ffi_encode(
    handle: HANDLE_LHDC_BT,
    in_pcm: *const u8,
    in_pcm_len: usize,
    out_buf: *mut u8,
    out_buf_len: usize,
    written_bytes: *mut u32,
    written_frames: *mut u32,
) -> STATUS_LHDC_BT {
    if handle.is_null() || !handle.is_aligned() {
        return LHDC_FRET_INVALID_HANDLE_CB;
    }
    if in_pcm.is_null()
        || out_buf.is_null()
        || written_bytes.is_null()
        || !written_bytes.is_aligned()
        || written_frames.is_null()
        || !written_frames.is_aligned()
        || written_bytes == written_frames
        || in_pcm_len > isize::MAX as usize
        || out_buf_len > isize::MAX as usize
    {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    }
    // 入出力が重なる領域から共有参照と可変参照を同時に作らない。
    let input = in_pcm as usize;
    let output = out_buf as usize;
    let Some(input_end) = input.checked_add(in_pcm_len) else {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    };
    let Some(output_end) = output.checked_add(out_buf_len) else {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    };
    if input < output_end && output < input_end {
        return LHDC_FRET_INVALID_INPUT_PARAM;
    }
    let cb = unsafe { &mut *handle.cast_mut() };
    let (mut bytes, mut frames) = (0, 0);
    let result = cb.enc_process(
        unsafe { from_raw_parts(in_pcm, in_pcm_len) },
        unsafe { from_raw_parts_mut(out_buf, out_buf_len) },
        &mut bytes,
        &mut frames,
    );
    unsafe {
        *written_bytes = bytes;
        *written_frames = frames;
    }
    to_lhdc_fret(result)
}
