use super::*;
use crate::ffi::*;
use std::ptr::{null, null_mut};

#[test]
fn ffi_rejects_null_invalid_version_and_impossible_lengths() {
    unsafe {
        let mut handle = null();
        assert_eq!(
            lhdcv5_enc_ffi_get_handle(1, null_mut()),
            LHDC_FRET_INVALID_INPUT_PARAM
        );
        assert_eq!(
            lhdcv5_enc_ffi_get_handle(0, &mut handle),
            LHDC_FRET_INVALID_INPUT_PARAM
        );
        assert!(handle.is_null());
        let mut value = 0;
        for result in [
            lhdcv5_enc_ffi_free_handle(null()),
            lhdcv5_enc_ffi_init_encoder(null(), 48000, 16, 5, 660, 10),
            lhdcv5_enc_ffi_get_quality_mode(null(), &mut value),
            lhdcv5_enc_ffi_get_last_bitrate(null(), &mut value),
            lhdcv5_enc_ffi_get_bitrate_index(null(), 400, &mut value),
            lhdcv5_enc_ffi_set_bitrate_index(null(), 5, true),
            lhdcv5_enc_ffi_reset_abr(null()),
            lhdcv5_enc_ffi_adjust_bitrate(null(), 0),
            lhdcv5_enc_ffi_set_max_bitrate(null(), 8),
            lhdcv5_enc_ffi_set_min_bitrate(null(), 0),
            lhdcv5_enc_ffi_get_block_size(null(), &mut value),
            lhdcv5_enc_ffi_encode(null(), null(), 0, null_mut(), 0, null_mut(), null_mut()),
        ] {
            assert_eq!(result, LHDC_FRET_INVALID_HANDLE_CB);
        }
        assert_eq!(lhdcv5_enc_ffi_get_handle(1, &mut handle), 0);
        assert_ne!(lhdcv5_enc_ffi_reset_abr(handle), 0);
        assert_ne!(
            lhdcv5_enc_ffi_set_bitrate_index(handle, LHDC_QUALITY_AUTO, true),
            0
        );
        assert_eq!(
            lhdcv5_enc_ffi_init_encoder(handle, 48000, 16, 5, 660, 10),
            0
        );
        let input = [0; 960];
        let mut output = [0; 660];
        let (mut bytes, mut frames) = (0, 0);
        let pcm = input.as_ptr();
        let out = output.as_mut_ptr();
        for result in [
            lhdcv5_enc_ffi_get_quality_mode(handle, null_mut()),
            lhdcv5_enc_ffi_get_last_bitrate(handle, null_mut()),
            lhdcv5_enc_ffi_get_bitrate_index(handle, 400, null_mut()),
            lhdcv5_enc_ffi_get_block_size(handle, null_mut()),
            lhdcv5_enc_ffi_encode(handle, null(), 960, out, 660, &mut bytes, &mut frames),
            lhdcv5_enc_ffi_encode(handle, pcm, 960, null_mut(), 660, &mut bytes, &mut frames),
            lhdcv5_enc_ffi_encode(handle, pcm, 960, out, 660, null_mut(), &mut frames),
            lhdcv5_enc_ffi_encode(handle, pcm, 960, out, 660, &mut bytes, null_mut()),
            lhdcv5_enc_ffi_encode(handle, pcm, usize::MAX, out, 660, &mut bytes, &mut frames),
            lhdcv5_enc_ffi_encode(handle, pcm, 960, out, usize::MAX, &mut bytes, &mut frames),
            lhdcv5_enc_ffi_encode(handle, out, 660, out, 660, &mut bytes, &mut frames),
        ] {
            assert_eq!(result, LHDC_FRET_INVALID_INPUT_PARAM);
        }
        assert_eq!(lhdcv5_enc_ffi_get_block_size(handle, &mut value), 0);
        assert_eq!(value, 240);
        assert_eq!(lhdcv5_enc_ffi_free_handle(handle), 0);
    }
}

#[test]
fn automatic_bitrate_is_local_to_each_handle() {
    let mut first = Context::new(1).unwrap();
    let mut second = Context::new(1).unwrap();
    first.init_encoder(44100, 16, 7, 50, 660, 10).unwrap();
    first.reset_abr().unwrap();
    assert_eq!((first.last_bitrate(), first.quality_status()), (900, 7));
    assert!(first.adjust_bitrate(1).is_err());
    first
        .set_target_bitrate_inx(LHDC_QUALITY_AUTO, true)
        .unwrap();
    second
        .init_encoder(96000, 24, LHDC_QUALITY_AUTO, 50, 660, 10)
        .unwrap();
    for _ in 0..4 {
        first.adjust_bitrate(2).unwrap();
        second.adjust_bitrate(0).unwrap();
    }
    first.adjust_bitrate(2).unwrap();
    second.adjust_bitrate(0).unwrap();
    assert_eq!((first.last_bitrate(), second.last_bitrate()), (160, 400));
    for _ in 0..5 {
        second.adjust_bitrate(8).unwrap();
    }
    assert_eq!(second.last_bitrate(), 256);
    first.reset_abr().unwrap();
    assert_eq!(first.quality_status(), LHDC_QUALITY_AUTO);
    assert_eq!((first.last_bitrate(), second.last_bitrate()), (400, 256));
}

#[test]
fn bitrate_ceiling_and_low_mtu_reject_changes_atomically() {
    let mut ctx = Context::new(1).unwrap();
    ctx.init_encoder(48000, 16, 8, 50, 626, 10).unwrap();
    assert_eq!(ctx.get_target_bitrate_inx(1000).unwrap(), 8);
    assert!(ctx.get_target_bitrate_inx(1001).is_err());
    for index in LHDC_QUALITY_HIGH2..=LHDC_QUALITY_HIGH5 {
        assert!(ctx.init_encoder(44100, 24, index, 50, 1023, 20).is_err());
        assert!(ctx.set_max_bitrate_inx(index).is_err());
        assert!(ctx.set_target_bitrate_inx(index, true).is_err());
        assert_eq!((ctx.last_bitrate(), ctx.quality_status()), (1000, 8));
    }
    assert!(ctx.init_encoder(48000, 16, 8, 50, 625, 10).is_err());
    ctx.init_encoder(48000, 16, 5, 50, 300, 10).unwrap();
    assert!(ctx.set_target_bitrate_inx(8, true).is_err());
    assert_eq!((ctx.last_bitrate(), ctx.quality_status()), (400, 5));
    assert_eq!(
        (ctx.enc.frame_per_packet, ctx.enc.max_frame_per_packet),
        (1, 1)
    );
    ctx.init_encoder(48000, 16, 5, 50, 626, 10).unwrap();
    ctx.set_target_bitrate_inx(8, true).unwrap();
    let (mut bytes, mut frames) = (0, 0);
    ctx.enc_process(&[0; 960], &mut [0; 626], &mut bytes, &mut frames)
        .unwrap();
    assert_eq!((bytes, frames), (626, 1));
}

#[test]
fn zero_frames_and_short_output_do_not_poison_next_packet() {
    let mut ctx = Context::new(1).unwrap();
    ctx.init_encoder(48000, 16, 5, 50, 660, 10).unwrap();
    let (mut bytes, mut frames) = (1, 1);
    let mut out = [0; 504];
    ctx.enc.frame_per_packet = 0;
    assert!(ctx
        .enc_process(&[0; 960], &mut out, &mut bytes, &mut frames)
        .is_err());
    assert_eq!((bytes, frames), (0, 0));
    ctx.enc.frame_per_packet = 2;
    ctx.enc_process(&[0; 960], &mut out, &mut bytes, &mut frames)
        .unwrap();
    assert!(!ctx.enc.input_cbuf.is_empty());
    let result = ctx.enc_process(&[0; 960], &mut out[..503], &mut bytes, &mut frames);
    assert!(matches!(
        result,
        Err(Error::Internal(lhdc_api_internal::Error::BufTooSmall))
    ));
    assert!(ctx.enc.input_cbuf.is_empty());
    assert_eq!((bytes, frames), (0, 0));
    for expected in [(0, 0), (504, 2)] {
        ctx.enc_process(&[0; 960], &mut out, &mut bytes, &mut frames)
            .unwrap();
        assert_eq!((bytes, frames), expected);
    }
}

#[test]
fn reinitialization_matches_fresh_silence_after_loud_frame() {
    let mut ctx = Context::new(1).unwrap();
    let mut fresh = Context::new(1).unwrap();
    let (mut bytes, mut frames) = (0, 0);
    ctx.init_encoder(192000, 24, 5, 50, 660, 10).unwrap();
    ctx.enc_process(&[0x7f; 5760], &mut [0; 660], &mut bytes, &mut frames)
        .unwrap();
    assert!(!ctx.enc.input_cbuf.is_empty());
    let mut outputs = [[0; 660]; 2];
    for (encoder, out) in [&mut ctx, &mut fresh].into_iter().zip(&mut outputs) {
        encoder.init_encoder(48000, 16, 5, 50, 660, 10).unwrap();
        let workspace = &mut encoder.enc.lhdc_enc.ebuffer;
        assert!(workspace
            .fdata_enc_buffer
            .lossy_fdata_buf
            .iter()
            .all(|&v| v == 0));
        let overlap = workspace
            .frequency_mem
            .frequency_process_ch_num
            .repeat_size_top();
        assert_eq!(overlap.len(), 768);
        assert!(overlap.iter().all(|&v| v == 0));
        for expected in [(0, 0), (504, 2)] {
            encoder
                .enc_process(&[0; 960], out, &mut bytes, &mut frames)
                .unwrap();
            assert_eq!((bytes, frames), expected);
        }
    }
    assert_eq!(outputs[0], outputs[1]);
}

#[test]
fn change_at_packet_boundary_and_recover_from_invalid_mtu() {
    let mut ctx = Context::new(1).unwrap();
    let (mut bytes, mut frames) = (0, 0);
    let mut out = [0; 682];
    ctx.init_encoder(44100, 16, 5, 50, 682, 10).unwrap();
    ctx.enc_process(&[0; 960], &mut out, &mut bytes, &mut frames)
        .unwrap();
    assert_eq!((bytes, frames), (0, 0));
    ctx.set_target_bitrate_inx(8, true).unwrap();
    ctx.enc_process(&[0; 960], &mut out, &mut bytes, &mut frames)
        .unwrap();
    assert_eq!((bytes, frames), (548, 2));

    // 変更を予約した後に MTU が縮小しても、両方のフレーム数を無効にする。
    ctx.enc.host_mtu_size = 681;
    let result = ctx.enc_process(&[0; 960], &mut out, &mut bytes, &mut frames);
    assert!(matches!(
        result,
        Err(Error::Internal(lhdc_api_internal::Error::BufTooSmall))
    ));
    assert_eq!((bytes, frames), (0, 0));
    assert_eq!(
        (ctx.enc.frame_per_packet, ctx.enc.max_frame_per_packet),
        (0, 0)
    );
    assert!(ctx.enc.input_cbuf.is_empty());
    ctx.enc.host_mtu_size = 682;
    ctx.enc_process(&[0; 960], &mut out, &mut bytes, &mut frames)
        .unwrap();
    assert_eq!((bytes, frames), (682, 1));
}

#[test]
fn full_scale_pcm_fits_exact_packet_at_all_supported_rates() {
    let mut ctx = Context::new(1).unwrap();
    for rate in [44100, 48000, 96000, 192000] {
        for depth in [16, 24] {
            let mut pcm = [0; 5760];
            for (index, sample) in pcm.chunks_exact_mut(depth / 8).enumerate() {
                if index % 4 < 2 {
                    sample[sample.len() - 1] = 0x80;
                } else {
                    sample.fill(0xff);
                    sample[sample.len() - 1] = 0x7f;
                }
            }
            ctx.init_encoder(rate, depth as u32, 0, 50, 2820, 20)
                .unwrap();
            for quality in 0..=LHDC_QUALITY_HIGH1 {
                ctx.set_target_bitrate_inx(quality, true).unwrap();
                let mut output = [0; 2820];
                let (mut bytes, mut frames) = (0, 0);
                for _ in 0..4 {
                    ctx.enc_process(&pcm, &mut output, &mut bytes, &mut frames)
                        .unwrap();
                }
                let divisor = if rate == 44100 { 147000 } else { 160000 };
                let channel_bytes = ctx.last_bitrate() * 50000 / divisor;
                assert_eq!((bytes, frames), (4 * (2 + channel_bytes * 2), 4));
            }
        }
    }
}
