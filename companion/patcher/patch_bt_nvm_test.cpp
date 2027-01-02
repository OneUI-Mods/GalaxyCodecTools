#define PATCHER_TEST
#include "patch_bt_nvm.cpp"
#include <cassert>
#include <fstream>

namespace {
void appendRecord(Bytes &data, uint16_t id, uint16_t length, uint8_t value = 0) {
  data.insert(data.end(), {uint8_t(id), uint8_t(id >> 8), uint8_t(length), uint8_t(length >> 8),
                           1, 2, 3, 4, 5, 6, 7, 8});
  if (length) {
    data.push_back(value);
    data.insert(data.end(), length - 1, 0xee);
  }
  const size_t total = data.size() - 4;
  for (int i = 0; i < 3; ++i) data[i + 1] = uint8_t(total >> (8 * i));
}

template<class F> void expectError(F operation) {
  try {
    operation();
    assert(false);
  } catch (const std::runtime_error &) {}
}

void reject(const Bytes &data) {
  for (auto mode : {Check::Compatible, Check::Either, Check::Both})
    expectError([&] { verify(data, mode); });
}

void rejectValue(Bytes data, size_t position, uint8_t value) {
  data[position] = value;
  reject(data);
}

void save(const std::string &path, const Bytes &data) {
  std::ofstream file(path, std::ios::binary);
  assert(file.write(reinterpret_cast<const char *>(data.data()), data.size()));
}

void testNvm(uint8_t stock161) {
  Bytes stock{2, 0, 0, 0};
  appendRecord(stock, 0x1a1, 65535, 0x80);
  appendRecord(stock, 162, 2);
  appendRecord(stock, 0, 0);
  appendRecord(stock, 161, 3, stock161);
  const auto tags = inspect(stock);
  verify(stock, Check::Compatible);
  expectError([&] { verify(stock, Check::Either); });
  expectError([&] { verify(stock, Check::Both); });

  char directory[] = "/tmp/patch_bt_nvm.XXXXXX";
  assert(mkdtemp(directory));
  const std::string input = std::string(directory) + "/input", output = std::string(directory) + "/output";
  save(input, stock);
  expectError([&] { patchFile(input.c_str(), input.c_str()); });
  assert(!link(input.c_str(), output.c_str()));
  expectError([&] { patchFile(input.c_str(), output.c_str()); });
  assert(readFile(input.c_str()) == stock && !unlink(output.c_str()));
  // ディレクトリへの置換が失敗しても、一時ファイルは残さない。
  const auto folder = std::string(directory) + "/folder";
  assert(!mkdir(folder.c_str(), 0700));
  expectError([&] { patchFile(input.c_str(), folder.c_str()); });
  assert(!rmdir(folder.c_str()));
  patchFile(input.c_str(), output.c_str());
  const auto patched = readFile(output.c_str());
  assert(readFile(input.c_str()) == stock && stock.size() == patched.size());
  for (size_t i = 0; i < stock.size(); ++i)
    assert(patched[i] == (i == tags.tag161 ? 3 : i == tags.tag162 ? 1 : stock[i]));
  verify(patched, Check::Both);
  verify(patched, Check::Either);
  verify(patched, Check::Compatible);
  save(input, patched);
  patchFile(input.c_str(), output.c_str());
  assert(readFile(output.c_str()) == patched);

  rejectValue(patched, tags.tag161, 0x01);
  rejectValue(patched, tags.tag161, 0x04);
  rejectValue(patched, tags.tag162, 0x02);
  rejectValue(patched, tags.tag162, 0x03);

  for (auto id : {161, 162}) {
    auto partial = patched;
    const auto position = id == 161 ? tags.tag161 : tags.tag162;
    partial[position] = stock[position];
    verify(partial, Check::Either);
    verify(partial, Check::Compatible);
    expectError([&] { verify(partial, Check::Both); });
    save(input, partial);
    patchFile(input.c_str(), output.c_str());
    assert(readFile(output.c_str()) == patched);
    auto duplicate = stock;
    appendRecord(duplicate, id, 2);
    reject(duplicate);
    Bytes missing{2, 0, 0, 0};
    appendRecord(missing, 323 - id, 2);
    reject(missing);
    for (int size : {0, 1}) {
      auto shortTag = missing;
      appendRecord(shortTag, id, size);
      reject(shortTag);
    }
  }
  reject({});
  reject({2, 0, 0});
  reject({2, 0, 0, 0});
  for (int i = 0; i < 4; ++i) {
    auto bad = stock;
    bad[i] ^= 1;
    reject(bad);
  }
  auto broken = patched;
  broken[tags.tag161 - 10] = 4;
  reject(broken);
  broken = patched;
  broken.push_back(0);
  reject(broken);
  ++broken[1];
  reject(broken);
  broken = patched;
  broken.insert(broken.end(), 256, 0xff);
  reject(broken);
  save(input, broken);
  expectError([&] { patchFile(input.c_str(), output.c_str()); });
  assert(readFile(output.c_str()) == patched);
  assert(!std::remove(input.c_str()) && !std::remove(output.c_str()) && !rmdir(directory));
}
}

int main() {
  testNvm(0x00);  // WCN7881 の純正値
  testNvm(0x02);  // WCN7850 の純正値（Galaxy S25 / S25 Ultra）
}
