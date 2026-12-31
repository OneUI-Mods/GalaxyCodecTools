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


pub struct BitOutputter<'a> {
    out: &'a mut [u32],
    write_head: usize,
    // 出力待ちのビット列
    enc_r_d32_l: u32,
    // 有効なビット数
    enc_r_num: u32,
}

#[derive(Debug)]
pub enum Error {
    TooManyBits,
    OutBufOverflow,
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::TooManyBits => f.write_str("Tried to write more bits than fit in the argument (>32)"),
            Self::OutBufOverflow => f.write_str("Not enough space in output buffer"),
        }
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

impl<'a> BitOutputter<'a> {
    pub fn zero_pad(&mut self) -> Result<()> {
        if self.enc_r_num & 7 != 0 {
            self.write_bits(0, 8)?;
        }
        Ok(())
    }
    fn push(&mut self, val: u32) {
        self.out[self.write_head] = val;
        self.write_head += 1;
    }
    fn full(&self) -> bool {
        self.write_head >= self.out.len()
    }
    pub fn new(out: &'a mut [u32]) -> Self {
        Self { out, write_head: 0, enc_r_d32_l: 0, enc_r_num: 0 }
    }
    pub fn write_bits(&mut self, mut data: u32, bit_len: u32) -> Result<()> {
        if bit_len > 32 {
            return Err(Error::TooManyBits);
        }
        if bit_len == 0 {
            return Ok(());
        }
        // 符号変換とラップアラウンドは元の演算に合わせる。
        let bit_len_l = 32u32.wrapping_sub(self.enc_r_num);
        let offset = bit_len.wrapping_sub(bit_len_l) as i32;
        if offset >= 0 && self.full() {
            return Err(Error::OutBufOverflow);
        }
        data &= 0xffffffffu32 >> (32 - bit_len);
        if offset >= 0 && self.enc_r_num != 0 {
            let mut mem_data = self.enc_r_d32_l << bit_len_l;
            mem_data |= data >> offset;
            self.push(
                ((mem_data & 0xff000000) >> 24)
                    | ((mem_data & 0xff0000) >> 8)
                    | ((mem_data & 0xff00) << 8)
                    | ((mem_data & 0xff) << 24),
            );
            self.enc_r_num = offset as u32;
            self.enc_r_d32_l = data;
        } else if offset >= 0 && self.enc_r_num == 0 {
            self.push(
                ((data & 0xff000000) >> 24)
                    | ((data & 0xff0000) >> 8)
                    | ((data & 0xff00) << 8)
                    | ((data & 0xff) << 24),
            );
        } else {
            self.enc_r_d32_l <<= bit_len;
            self.enc_r_d32_l |= data;
            self.enc_r_num = self.enc_r_num.wrapping_add(bit_len);
        }
        Ok(())
    }

    pub fn write_bytes(&mut self, data: &[u8]) -> Result<()> {
        let mut i: usize = 0;
        // 未確定のビットがある間は 1 バイトずつ書き込む。
        while self.enc_r_num != 0 && i < data.len() {
            self.write_bits(data[i] as u32, 8)?;
            i += 1;
        }
        // 続いて 4 バイト単位で転送する。
        while i + 4 <= data.len() {
            if self.full() {
                return Err(Error::OutBufOverflow);
            }
            let dw = u32::from_le_bytes(data[i..i + 4].try_into().unwrap());
            self.push(dw);
            i += 4;
        }
        // 余ったバイトを書き込む。
        while i < data.len() {
            self.write_bits(data[i] as u32, 8)?;
            i += 1;
        }
        Ok(())
    }
    pub fn clear(&mut self) -> Result<usize> {
        let mut tmp_bits = 0;
        if self.enc_r_num != 0 {
            tmp_bits = self.enc_r_num.div_ceil(8);
            if self.full() {
                return Err(Error::OutBufOverflow);
            }
            let n = self.enc_r_d32_l << (32 - self.enc_r_num);
            let word = &mut self.out[self.write_head];
            let mut bytes = word.to_le_bytes();
            bytes[..tmp_bits as usize].copy_from_slice(&n.to_be_bytes()[..tmp_bits as usize]);
            *word = u32::from_le_bytes(bytes);
        };
        Ok(self.write_head * std::mem::size_of::<u32>() + (tmp_bits as usize))
    }
}
