#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace {
using Bytes = std::vector<uint8_t>;
constexpr size_t headerSize = 4;
constexpr size_t recordSize = 12;

void require(bool ok, const char *reason) {
  if (!ok) throw std::runtime_error(reason);
}

uint16_t little16(const Bytes &data, size_t offset) {
  return data[offset] | (data[offset + 1] << 8);
}

struct QhsTags {
  size_t tag161{}, tag162{};
};

// レコードのポインタとフラグは解釈せず、宣言された長さだけで次の境界を決める。
QhsTags inspect(const Bytes &data) {
  require(data.size() >= headerSize && data[0] == 0x02, "NVM のヘッダーが不正です");
  const size_t length = little16(data, 1) | (size_t{data[3]} << 16);
  require(headerSize + length == data.size(), "NVM の長さが一致しません。署名や末尾データを許可しません");
  QhsTags tags;
  for (size_t offset = headerSize; offset < data.size();) {
    require(data.size() - offset >= recordSize, "タグのヘッダーが途切れています");
    const auto id = little16(data, offset);
    const auto size = little16(data, offset + 2);
    offset += recordSize;
    require(size <= data.size() - offset, "タグが NVM の範囲を超えています");
    if (id == 161 || id == 162) {
      auto &position = id == 161 ? tags.tag161 : tags.tag162;
      require(!position, "QHS タグが重複しています");
      require(size >= 2, "QHS タグの長さが不足しています");
      // Tag 161 の先頭バイトの純正値は WCN7881 で 0x00、WCN7850 で 0x02。
      const auto value = data[offset];
      require(id == 161 ? (value == 0x00 || value == 0x02 || value == 0x03)
                        : (value == 0x00 || value == 0x01),
              "QHS タグの値が未知です");
      position = offset;
    }
    offset += size;
  }
  require(tags.tag161 && tags.tag162, "QHS タグが不足しています");
  return tags;
}

enum class Check { Compatible, Either, Both };

void verify(const Bytes &data, Check check) {
  const auto tags = inspect(data);
  const bool first = data[tags.tag161] == 3, second = data[tags.tag162] == 1;
  if (check == Check::Either) require(first || second, "QHS は未適用です");
  if (check == Check::Both) require(first && second, "QHS の適用が完了していません");
}

Bytes readFile(const char *path) {
  const std::unique_ptr<std::FILE, decltype(&std::fclose)> file(std::fopen(path, "rb"), std::fclose);
  auto *fp = file.get();
  const long length = fp && std::fseek(fp, 0, SEEK_END) == 0 ? std::ftell(fp) : -1L;
  require(length >= 4 && length <= 4 + 0xffffff, "NVM を読み込めないか、長さが不正です");
  Bytes data(static_cast<size_t>(length));
  require(std::fseek(fp, 0, SEEK_SET) == 0 && std::fread(data.data(), 1, data.size(), fp) == data.size() &&
          std::fgetc(fp) == EOF && !std::ferror(fp), "NVM の読み込みに失敗しました");
  return data;
}

bool writeAll(int fd, const Bytes &data) {
  size_t offset = 0;
  while (offset < data.size()) {
    const auto written = ::write(fd, data.data() + offset, data.size() - offset);
    if (written < 0 && errno == EINTR) continue;
    if (written <= 0) return false;
    offset += static_cast<size_t>(written);
  }
  while (::fsync(fd) != 0) {
    if (errno != EINTR) return false;
  }
  return true;
}

void patchFile(const char *input, const char *output) {
  struct stat source{}, target{};
  require(!stat(input, &source) && S_ISREG(source.st_mode), "入力が通常ファイルではありません");
  require(stat(output, &target) != 0 || source.st_dev != target.st_dev || source.st_ino != target.st_ino,
          "入力ファイル自体は置換できません");
  auto data = readFile(input);
  const auto tags = inspect(data);
  data[tags.tag161] = 3;
  data[tags.tag162] = 1;

  std::string temp = std::string(output) + ".XXXXXX";
  const int fd = mkstemp(temp.data());
  require(fd >= 0, "一時ファイルを作成できません");
  const bool written = writeAll(fd, data);
  const int closed = close(fd);
  try {
    require(written && !closed, "NVM の書き込みまたは同期に失敗しました");
    const auto saved = readFile(temp.c_str());
    require(saved == data, "書き込んだ NVM が一致しません");
    verify(saved, Check::Both);
    require(!std::rename(temp.c_str(), output), "NVM の置換に失敗しました");
  } catch (...) {
    std::remove(temp.c_str());
    throw;
  }
}
}

#ifndef PATCHER_TEST
int run_patch_bt_nvm(int argc, char **argv) {
  if (argc != 3) {
    std::fprintf(stderr, "使い方：codec_patcher bt-nvm <入力> <出力> または codec_patcher bt-nvm (--verify-only | --is-patched | --check-compatible) <入力>\n");
    return 2;
  }
  try {
    const std::string_view option(argv[1]);
    if (option == "--verify-only") verify(readFile(argv[2]), Check::Both);
    else if (option == "--is-patched") verify(readFile(argv[2]), Check::Either);
    else if (option == "--check-compatible") verify(readFile(argv[2]), Check::Compatible);
    else {
      require(!option.starts_with("--"), "指定したオプションは使えません");
      patchFile(argv[1], argv[2]);
    }
    return 0;
  } catch (const std::exception &error) {
    std::fprintf(stderr, "%s\n", error.what());
    return 1;
  }
}
#endif
