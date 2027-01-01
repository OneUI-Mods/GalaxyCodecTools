/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#define LOG_TAG "lhdcv5BT_enc"

// Galaxy Codec Tools では NDK の公開ログ API を使い、ホストではログを省く。
#ifdef __ANDROID__
#include <android/log.h>
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#else
#define ALOGE(...) ((void)0)
#define ALOGI(...) ((void)0)
#define ALOGD(...) ((void)0)
#endif
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>

#include "lhdcv5BT.h"

// LHDC エンコーダーの公開 API。

// ハンドルと内部バッファを解放する。
int32_t lhdcv5BT_free_handle(HANDLE_LHDC_BT handle) {
  int32_t func_ret = LHDC_FRET_ERROR;

  if (handle == NULL) {
    ALOGE("%s: Handle is NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  func_ret = lhdcv5_enc_ffi_free_handle(handle);
  if (func_ret != LHDC_FRET_SUCCESS) {
    ALOGE("Failed to free handle");
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  return LHDC_FRET_SUCCESS;
}

// 指定したバージョンのエンコーダーを確保する。
int32_t lhdcv5BT_get_handle(uint32_t version, HANDLE_LHDC_BT* handle) {
  int32_t func_ret = LHDC_FRET_SUCCESS;
  HANDLE_LHDC_BT hLhdcBT = NULL;

  if (version != LHDC_VERSION_1) {
    ALOGE("%s: Invalid version (%u)!", __func__, version);
    return LHDC_FRET_ERROR;
  }

  if (handle == NULL) {
    ALOGE("%s: Input parameter is NULL!", __func__);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  lhdcv5_enc_ffi_init();

  func_ret = lhdcv5_enc_ffi_get_handle(version, &hLhdcBT);
  if (func_ret != LHDC_FRET_SUCCESS) {
    ALOGE("%s: Fail to get handle (%d)!", __func__, func_ret);
    return LHDC_FRET_ERROR;
  }

  *handle = hLhdcBT;

  if ((*handle) == NULL) {
    ALOGE("%s: Get handle NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  return LHDC_FRET_SUCCESS;
}

// 直近のビットレートを取得する。
int32_t lhdcv5BT_get_bitrate(HANDLE_LHDC_BT handle, uint32_t* bitrate) {
  int32_t func_ret = LHDC_FRET_SUCCESS;

  if (handle == NULL) {
    ALOGE("%s: Handle is NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  if (bitrate == NULL) {
    ALOGE("%s: Input parameter is NULL!", __func__);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  func_ret = lhdcv5_enc_ffi_get_last_bitrate(handle, bitrate);

  if (func_ret != LHDC_FRET_SUCCESS) {
    ALOGE("%s: Failed to get bit rate (%d)!", __func__, func_ret);
    return LHDC_FRET_ERROR;
  }

  ALOGI("%s: get current bitrate (%u)!", __func__, *bitrate);

  return LHDC_FRET_SUCCESS;
}

// ビットレートの指定または自動制御のリセットを行う。
int32_t lhdcv5BT_set_bitrate(HANDLE_LHDC_BT handle, uint32_t bitrate_inx) {
  if (handle == NULL) return LHDC_FRET_INVALID_HANDLE_CB;

  // 自動制御の段階と送信キューの履歴は Rust 側の各ハンドルに保持する。
  if (bitrate_inx == LHDC_QUALITY_CTRL_RESET_ABR) {
    return lhdcv5_enc_ffi_reset_abr(handle);
  }
  if (bitrate_inx == LHDC_QUALITY_AUTO) {
    return lhdcv5_enc_ffi_set_bitrate_index(handle, LHDC_QUALITY_AUTO, true);
  }
  if (bitrate_inx > LHDC_QUALITY_MAX_BITRATE) return LHDC_FRET_INVALID_INPUT_PARAM;
  return lhdcv5_enc_ffi_set_bitrate_index(handle, bitrate_inx, true);
}

// ビットレートの上限を設定する。
int32_t lhdcv5BT_set_max_bitrate(HANDLE_LHDC_BT handle, uint32_t max_bitrate_inx) {
  int32_t func_ret = LHDC_FRET_SUCCESS;

  if (handle == NULL) {
    ALOGE("%s: Handle is NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  if ((max_bitrate_inx < LHDC_QUALITY_LOW) || (max_bitrate_inx > LHDC_QUALITY_MAX_BITRATE)) {
    ALOGE("%s: Invalid max bit rate index (%u)!", __func__, max_bitrate_inx);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  func_ret = lhdcv5_enc_ffi_set_max_bitrate(handle, max_bitrate_inx);
  if (func_ret != LHDC_FRET_SUCCESS) {
    ALOGE("%s: failed to set max. bit rate index (%u), (%d)!", __func__, max_bitrate_inx, func_ret);
    return LHDC_FRET_ERROR;
  }

  ALOGI("%s: Update Max target bitrate(%u)", __func__, max_bitrate_inx);

  return LHDC_FRET_SUCCESS;
}

// ビットレートの下限を設定する。

int32_t lhdcv5BT_set_min_bitrate(HANDLE_LHDC_BT handle, uint32_t min_bitrate_inx) {
  int32_t func_ret = LHDC_FRET_SUCCESS;

  if (handle == NULL) {
    ALOGE("%s: Handle is NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  if ((min_bitrate_inx < LHDC_QUALITY_LOW0) || (min_bitrate_inx > LHDC_QUALITY_LOW)) {
    ALOGE("%s: Invalid min bit rate index (%u)!", __func__, min_bitrate_inx);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  func_ret = lhdcv5_enc_ffi_set_min_bitrate(handle, min_bitrate_inx);

  if (func_ret != LHDC_FRET_SUCCESS) {
    ALOGE("%s: failed to set min. bit rate (%d)!", __func__, func_ret);
    return LHDC_FRET_ERROR;
  }

  ALOGI("%s: Update Min target bitrate(%u)", __func__, min_bitrate_inx);

  return LHDC_FRET_SUCCESS;
}

// 自動モードのときだけ送信キューの長さを反映する。

int32_t lhdcv5BT_adjust_bitrate(HANDLE_LHDC_BT handle, uint32_t queueLen) {
  if (handle == NULL) return LHDC_FRET_INVALID_HANDLE_CB;
  return lhdcv5_enc_ffi_adjust_bitrate(handle, queueLen);
}

// PCM の形式、ビットレート、MTU、送信間隔を設定する。
int32_t lhdcv5BT_init_encoder(HANDLE_LHDC_BT handle, uint32_t sampling_freq,
                              uint32_t bits_per_sample, uint32_t bitrate_inx, uint32_t mtu,
                              uint32_t interval, [[maybe_unused]] uint32_t reserved) {
  int32_t func_ret = LHDC_FRET_SUCCESS;

  if (handle == NULL) {
    ALOGE("%s: Handle is NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  if ((sampling_freq != LHDC_SR_44100HZ) && (sampling_freq != LHDC_SR_48000HZ) &&
      (sampling_freq != LHDC_SR_96000HZ) && (sampling_freq != LHDC_SR_192000HZ)) {
    ALOGE("%s: Invalid sampling frequency (%u)!", __func__, sampling_freq);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  if ((bits_per_sample != LHDCBT_SMPL_FMT_S16) && (bits_per_sample != LHDCBT_SMPL_FMT_S24)) {
    ALOGE("%s: Invalid bits per sample (%u)!", __func__, bits_per_sample);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  if (bitrate_inx > LHDC_QUALITY_MAX_BITRATE && bitrate_inx != LHDC_QUALITY_AUTO) {
    ALOGE("%s: Invalid bit rate (index) (%d)!", __func__, bitrate_inx);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  func_ret = lhdcv5_enc_ffi_init_encoder(handle, sampling_freq, bits_per_sample, bitrate_inx, mtu,
                                         interval);
  if (func_ret != LHDC_FRET_SUCCESS) {
    ALOGE("%s: Failed to init LHDC 5.0 encoder (%d)!", __func__, func_ret);
    return LHDC_FRET_ERROR;
  }

  ALOGI("%s: success!", __func__);

  return LHDC_FRET_SUCCESS;
}

// 入力 1 フレームのチャンネルあたりのサンプル数を取得する。
int32_t lhdcv5BT_get_block_Size(HANDLE_LHDC_BT handle, uint32_t* samples_per_frame) {
  int32_t func_ret = LHDC_FRET_SUCCESS;

  if (handle == NULL) {
    ALOGE("%s: Handle is NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  if (samples_per_frame == NULL) {
    ALOGE("%s: Input parameter is NULL!", __func__);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  func_ret = lhdcv5_enc_ffi_get_block_size(handle, samples_per_frame);

  if ((func_ret != LHDC_FRET_SUCCESS) || ((*samples_per_frame) <= 0)) {
    ALOGE("%s: Failed to get block size (%d) (%d)!", __func__, func_ret, *samples_per_frame);
    return LHDC_FRET_ERROR;
  }

  return LHDC_FRET_SUCCESS;
}

// PCM を 1 フレーム取り込み、パケットが完成したときだけ出力する。
int32_t lhdcv5BT_encode(HANDLE_LHDC_BT handle, void* p_in_pcm, uint32_t pcm_bytes,
                        uint8_t* p_out_buf, uint32_t out_buf_bytes, uint32_t* p_out_bytes,
                        uint32_t* p_out_frames) {
  int32_t func_ret = LHDC_FRET_SUCCESS;

  if (handle == NULL) {
    ALOGE("%s: Handle is NULL!", __func__);
    return LHDC_FRET_INVALID_HANDLE_CB;
  }

  if ((p_in_pcm == NULL) || (p_out_buf == NULL) || (p_out_bytes == NULL) ||
      (p_out_frames == NULL)) {
    ALOGE("%s: input parameter is NULL!", __func__);
    return LHDC_FRET_INVALID_INPUT_PARAM;
  }

  func_ret = lhdcv5_enc_ffi_encode(handle, (uint8_t*)p_in_pcm, (uintptr_t)pcm_bytes, p_out_buf,
                                   (uintptr_t)out_buf_bytes, p_out_bytes, p_out_frames);

  if (func_ret != LHDC_FRET_SUCCESS) {
    ALOGE("%s: Failed to encode pcm samples (%d)!", __func__, func_ret);
    return LHDC_FRET_ERROR;
  }

  return LHDC_FRET_SUCCESS;
}
