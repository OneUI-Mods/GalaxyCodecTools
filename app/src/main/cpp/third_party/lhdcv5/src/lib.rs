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

macro_rules! debug { ($($arg:tt)*) => {{ let _ = format_args!($($arg)*); }} }
macro_rules! info { ($($arg:tt)*) => {{ let _ = format_args!($($arg)*); }} }
macro_rules! warn { ($($arg:tt)*) => {{ let _ = format_args!($($arg)*); }} }
macro_rules! error { ($($arg:tt)*) => {{ let _ = format_args!($($arg)*); }} }

pub mod common {
    pub mod lhdc_level;
}

mod kiss_fft;
pub mod lhdc_enc {
    pub mod lhdc_enc_freq_process;
    pub mod lhdc_enc_header;
    pub mod lhdc_enc_workspace;
}

pub mod lhdc_api;

mod arith;
mod bits;
pub mod enc;
mod ffi;
mod math;

pub fn init_logging() {}
