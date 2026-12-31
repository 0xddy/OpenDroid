// Exercise the same system-as-root, vendor and packaged APEX readers as the app.
// Only use trusted local build outputs in an empty temporary directory.
#include "ext4_extract.h"
#include "rootless_apex.h"
#include <filesystem>
#include <iostream>

namespace fs = std::filesystem;

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    const fs::path work(argv[3]), root = work / "rootfs", store = work / "store";
    if (!fs::create_directory(root) || !fs::create_directory(store)) return 2;
    const std::string owners = (store / "owners").string();
    char error[512] = {};
    for (int i : {1, 2}) {
        const auto dest = i == 1 ? root : root / "vendor";
        if (fs::is_symlink(fs::symlink_status(dest))) {
            std::cerr << "Expected a real vendor mount point\n";
            return 1;
        }
        if (vine_ext4_extract(argv[i], dest.c_str(), owners.c_str(), error, sizeof error)) {
            std::cerr << argv[i] << " " << error << '\n';
            return 1;
        }
    }
    std::string detail;
    if (!vine::rootless::prepare_apex(root.string(), store.string(), &detail)) {
        std::cerr << detail << '\n';
        return 1;
    }
    return 0;
}
