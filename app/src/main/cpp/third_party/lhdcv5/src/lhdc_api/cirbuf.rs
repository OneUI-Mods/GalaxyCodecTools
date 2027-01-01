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

pub struct CircularBuffer {
    idx: usize,
    odx: usize,
    s_len: usize,
    r_len: usize,
    max_len: usize,
    // put のたびにフレーム数を数え、パケットを取り出す get でリセットする。
    //
    item_cnt: usize,
    cbuf: Box<[u8]>,
}

impl CircularBuffer {
    pub fn new(len: usize) -> Self {
        Self {
            idx: 0,
            odx: 0,
            s_len: 0,
            max_len: len,
            r_len: len,
            cbuf: std::iter::repeat_n(0, len).collect(),
            item_cnt: 0,
        }
    }
    pub fn reset(&mut self) {
        self.item_cnt = 0;
        self.idx = 0;
        self.odx = 0;
        self.s_len = 0;
        self.r_len = self.max_len;
    }
    pub fn len(&self) -> usize {
        self.s_len
    }
    pub fn is_empty(&self) -> bool {
        self.s_len == 0
    }
    pub fn empty_len(&self) -> usize {
        self.r_len
    }
    pub fn get(&mut self, mut buf: &mut [u8]) {
        self.item_cnt = 0;
        if buf.is_empty() || self.is_empty() {
            return;
        }
        if buf.len() > self.len() {
            buf = &mut buf[0..self.len()];
        }
        let mut t_len = buf.len();
        let read_len = t_len;
        let n = self.max_len - self.odx;
        if n <= t_len {
            buf[0..n].copy_from_slice(&self.cbuf[self.odx..]);
            buf = &mut buf[n..];
            t_len -= n;
            self.odx = 0;
        }
        if t_len != 0 {
            buf[0..t_len].copy_from_slice(&self.cbuf[self.odx..self.odx + t_len]);
            self.odx += t_len;
        }
        self.s_len -= read_len;
        self.r_len += read_len;
    }
    pub fn put(&mut self, mut buf: &[u8]) -> usize {
        // 途中まで書くとフレーム境界が失われるため、全体が入る場合だけ追加する。
        if buf.is_empty() || buf.len() > self.empty_len() {
            return 0;
        }
        self.item_cnt += 1;
        let mut t_len = buf.len();
        let write_len = t_len;
        let n = self.max_len - self.idx;
        if n <= t_len {
            self.cbuf[self.idx..].copy_from_slice(&buf[..n]);
            buf = &buf[n..];
            t_len -= n;
            self.idx = 0;
        }
        if t_len != 0 {
            self.cbuf[self.idx..self.idx + t_len].copy_from_slice(&buf[..t_len]);
            self.idx += t_len;
        }
        self.s_len += write_len;
        self.r_len -= write_len;
        self.item_cnt
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reset_discards_frame_count_and_put_is_atomic() {
        let mut buffer = CircularBuffer::new(4);
        assert_eq!(buffer.put(&[1, 2]), 1);
        assert_eq!(buffer.put(&[3, 4, 5]), 0);
        assert_eq!(buffer.len(), 2);
        assert_eq!(buffer.put(&[3]), 2);
        buffer.reset();
        assert_eq!(buffer.put(&[4, 5, 6, 7]), 1);
        let mut output = [0; 4];
        buffer.get(&mut output);
        assert_eq!(output, [4, 5, 6, 7]);
    }
}
