#include <cstdio>
#include <string_view>

int run_patch_bt_audio_hal(int argc, char **argv);
int run_patch_bt_nvm(int argc, char **argv);
int run_patch_audio_policy(int argc, char **argv);

namespace {
struct Command {
  std::string_view name;
  std::string_view legacyName;
  int (*run)(int, char **);
};

constexpr Command commands[]{
    {"audio-hal", "patch_bt_audio_hal", run_patch_bt_audio_hal},
    {"bt-nvm", "patch_bt_nvm", run_patch_bt_nvm},
    {"audio-policy", "patch_audio_policy", run_patch_audio_policy},
};
}

int main(int argc, char **argv) {
  // 旧名のリンクから呼ばれた場合も、各処理には従来と同じ引数を渡す。
  if (argc > 0) {
    const std::string_view path(argv[0]);
    const auto base = path.substr(path.rfind('/') + 1);
    for (const auto &command : commands)
      if (base == command.legacyName || base == command.name)
        return command.run(argc, argv);
  }
  if (argc > 1) {
    for (const auto &command : commands)
      if (argv[1] == command.name)
        return command.run(argc - 1, argv + 1);
  }
  std::fprintf(stderr, "使い方：codec_patcher (audio-hal | bt-nvm | audio-policy) <引数...>\n");
  return 2;
}
