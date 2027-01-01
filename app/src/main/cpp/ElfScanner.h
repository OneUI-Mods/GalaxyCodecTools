#pragma once

#include "AptxAdaptiveCodec.h"
#include <array>
#include <cstddef>
#include <cstdint>
#include <string_view>

namespace codec {
using Address = uintptr_t;
inline constexpr char aptxVoiceKey[] = "bluetooth.hfp.codec_aptx_voice.enabled";
inline constexpr char leCodecExtKey[] = "bluetooth.core.le_audio.codec_extension_aidl.enabled";

struct Range {
  Address start{}, end{};
  bool contains(Address p, size_t size) const { return p >= start && p < end && size <= end - p; }
};

struct Image {
  std::array<Range, 16> readable{}, executable{}, constants{}, writable{};
  char buildId[129]{};
  bool found{};
  Address baseAddress{};
  Address rva(Address target) const {
    return baseAddress && target >= baseAddress ? target - baseAddress : 0;
  }
  bool canRead(Address p, size_t size) const;
  bool isCode(Address p) const;
};

enum ScanBit : uint32_t {
  SupportBit = 1, CreateBit = 2, HalBit = 4, SinkBit = 8, DecoderBit = 16, CtorBit = 32,
};

struct Targets {
  Address supported{}, create{}, update{}, getInterface{}, halInfo{}, sinkSupported{}, getDecoder{};
  // AVDTP の任意フック。未検出でも本体の判定には影響させない。
  Address avdtMsgPrsCfg{}, avdtMsgBldCfg{}, avdtSetconfigRej{}, avdtSetconfigRsp{};
  // 拒否時の相手 SEP 解放用。フックせず直接呼び出す。
  Address avdtScbSndAbortReq{};
  // Samsung のフォールバック直前に同じ構成で再試行するための任意フック。
  Address btaAvCoDisableCurrentCodec{};
  // SBC XQ の任意フック。送信側の構造体を特定できた場合だけ設定を書き換える。
  Address sbcSetCodecConfig{};
  uint32_t sbcOtaCodecConfigOff{}, sbcIsSourceOff{};
  Address sbcEncoderInit{};
  std::array<Address, 3> isCodecOffloadingEnabled{};
  size_t isCodecOffloadingEnabledCount{};
  bool isCodecOffloadingEnabledConflict{};
  // HAL 変換と一体化した入口は単独の判定関数として登録しない。
  bool offloadCheckInHalConfig{};
  bool hasSbcOffloadGate() const {
    return !isCodecOffloadingEnabledConflict && !offloadCheckInHalConfig && isCodecOffloadingEnabledCount > 0;
  }
  bool hasSbcSetCodecConfig() const {
    return sbcSetCodecConfig && sbcOtaCodecConfigOff >= 0x100 && sbcOtaCodecConfigOff <= 0x400 &&
        sbcIsSourceOff > sbcOtaCodecConfigOff && sbcIsSourceOff <= 0x400;
  }
  // プロパティ参照の解決結果は必須マスクから独立させる。
  Address sysPropOptionalBool{}, osiPropGetBool{};
  // LE Audio の照合は任意。両方の要素サイズを確認できた場合だけ使用する。
  Address leAudioPreferredMatch{};
  size_t leAudioAseStride{};
  size_t leAudioReqStride{};
  bool hasLeAudioPreferredMatch() const {
    return leAudioPreferredMatch && leAudioAseStride >= 0x80 && leAudioAseStride <= 0x1000 &&
        leAudioReqStride >= 0x80 && leAudioReqStride <= 0x1000 &&
        leAudioAseStride % 8 == 0 && leAudioReqStride % 8 == 0;
  }
  // 実通話と仮想通話の両フィールドを確認できた場合だけ使う任意の入口。
  Address leAudioContextOverride{};
  Address leAudioEncodingMetadata{};
  Address inlineAptxHdPatch{}, inlineLc3Patch{};
  uint32_t inlineAptxHdReplacement{}, inlineLc3Replacement{}, inlineAptxHdOriginal{}, inlineLc3Original{};
  Address inlineSourceLoopPatch{};
  uint32_t inlineSourceLoopOriginal{}, inlineSourceLoopReplacement{};
  // 送受信を同じループで初期化する世代だけ、リストの振り分けも変更する。
  Address inlineSourceListSplitPatch{};
  uint32_t inlineSourceListSplitOriginal{}, inlineSourceListSplitReplacement{};
  Address sourceSepLoopPatch{};
  uint32_t sourceSepLoopOriginal{}, sourceSepLoopReplacement{};
  // 純正の送信 SEP 登録上限と配列の最小境界値。未検出は 0。
  uint32_t sourceSepStockLimit{}, sourceSepCapacity{};
  // 登録済みの SEP からハンドルを検索する上限は、登録上限とは独立している。
  Address sourceSepAdjustPatch{};
  uint32_t sourceSepAdjustOriginal{}, sourceSepAdjustReplacement{}, sourceSepAdjustStockLimit{};
  bool sourceSepAdjustReady{};
  // 登録ログのある版では、既存の上限か安全に拡張できることの確認を必須とする。
  bool sourceSepRequired{}, sourceSepReady{}, sourceLoopConflict{};
  unsigned sourceLoopLimit() const { return hasLhdcv5Gate ? 11u : (sinkSbcIndex >= 12 ? 12u : 11u); }
  bool hasSourceLoopPatch() const {
    // 必要な命令が一つでも欠けていれば、生成・登録・検索のどれも変更しない。
    if (sourceLoopConflict || !sourceSepAdjustReady) return false;
    if (sourceSepAdjustPatch) {
      if (!sourceSepAdjustOriginal || !sourceSepAdjustReplacement) return false;
    } else if (sourceSepAdjustStockLimit < sourceLoopLimit()) return false;
    if (sourceSepRequired || sourceSepLoopPatch || sourceSepAdjustPatch) {
      if (!sourceSepReady || (!sourceSepLoopPatch && sourceSepStockLimit < sourceLoopLimit())) return false;
    }
    return sinkSbcIndex > 10 && inlineSourceLoopPatch && inlineSourceLoopOriginal && inlineSourceLoopReplacement &&
        (!inlineSourceListSplitPatch || (inlineSourceListSplitOriginal && inlineSourceListSplitReplacement)) &&
        (!sourceSepLoopPatch || (sourceSepLoopOriginal && sourceSepLoopReplacement));
  }
  bool inlineGates() const {
    return !supported && create && inlineAptxHdPatch && inlineLc3Patch &&
        inlineAptxHdReplacement && inlineLc3Replacement;
  }
  size_t aacSinkSize{}, initSlot{};
  Address aacSinkAlloc{};
  Address aacSinkCtor{};
  uint32_t foundMask{}, conflictMask{};
  int32_t sinkSbcIndex{-1}, sinkAacIndex{-1}, sinkOpusIndex{-1};
  uint32_t gateMask{};
  bool hasAptxHdGate{}, hasLhdcv5Gate{}, hasOpusGate{}, hasLc3Gate{};
};

bool isBluetooth(std::string_view name);
// 分岐を含まない短い命令列で、指定した汎用レジスタの値を追跡する。
bool preservesRegister(uint32_t op, unsigned reg);
Image findImage();
Address findLeAudioContextOverride(const Image &image);
Address findLeAudioEncodingMetadata(const Image &image);
Targets resolve(const Image &image);

struct AptxAdaptiveTargets {
  AdaptiveLayout layout{};
  size_t aptxCodecSize{};
  Address aptxAlloc{}, aptxHdCtor{}, a2dpCodecConfigCtor{}, aptxHdVtable{};
  Address vendorSourceCodecIndex{}, vendorIsSourceCodecValid{}, vendorIsPeerSinkCodecValid{};
  Address vendorUsesRtpHeader{}, vendorCodecEquals{}, vendorBuildCodecHeader{};
  Address vendorGetEncoderInterface{}, vendorAdjustCodec{}, vendorGetCodecBitForBigdata{};
  Address codecName{}, getTrackSampleRate{}, getTrackBitsPerSample{}, getTrackChannelCount{};
  Address a2dpCodecToHalConfig{}, btaAvVendorOffloadStart{};
  Address vendorInitCodecConfig{}, a2dpCodecEquals{};
  Address a2dpGetPacketTimestamp{};
  Address avdtMsgPrsCfg{}, avdtMsgBldCfg{};
  Address avdtSetconfigRej{}, avdtSetconfigRsp{};
  Address btmVendorSpecificCommand{};
  // 再生経路の診断と LDAC の再試行用。必須フックの件数とマスクには含めない。
  Address btaAvOffloadRsp{}, btifA2dpOnStarted{}, a2dpTransportStartRequest{};
  Address btaAvStartRejected{}, avdtStartReq{};
  Address halClientUpdateAudioConfig{}, halClientStartSession{};
  bool halSehAidl{};
  uint32_t halTransportOff{}, halAudioTagOff{}, halTransportAudioTagOff{};
  uint32_t halTransportAudioOff() const {
    return halTransportAudioTagOff > halAudioTagOff ? halTransportAudioTagOff - halAudioTagOff : 0;
  }
  // SEH の共用体は先頭から、通常の AIDL は 8 バイト後からコーデック構成を格納する。
  uint32_t halAudioCodecOff() const { return halSehAidl ? 0 : 8; }
  bool hasLdacLayout() const {
    return halTransportOff && halAudioTagOff >= 0x68 && halAudioTagOff <= 0x90 &&
        (halTransportAudioOff() == 8 || halTransportAudioOff() == 16);
  }
  uint32_t aptxAdFoundMask{}, aptxAdConflictMask{};
  static constexpr uint32_t halConfigBit = 1u << 13;
  bool hasHalConfig() const { return a2dpCodecToHalConfig && !(aptxAdConflictMask & halConfigBit); }
  static constexpr size_t hookCount = 19;
  static constexpr uint32_t required = (1u << (hookCount + 1)) - 1;
  // ソフトウェア再生では HAL 変換、オフロード開始、AVDTP の展開を必要としない。
  static constexpr uint32_t llRequired = ((1u << 13) - 1) | (7u << 15);
  bool llComplete() const {
    return (aptxAdFoundMask & llRequired) == llRequired && !(aptxAdConflictMask & llRequired) && layout.valid();
  }
  bool canInjectLhdcv5(const Targets &core) const {
    return !core.hasLhdcv5Gate && llComplete() && core.sinkSbcIndex >= 12 && core.hasSourceLoopPatch();
  }
  bool complete() const { return aptxAdFoundMask == required && !aptxAdConflictMask && layout.valid(); }
};

AptxAdaptiveTargets resolveAptxAdaptive(const Image &image, const Targets &core,
                                        bool useCoreAvdt = false);
}
